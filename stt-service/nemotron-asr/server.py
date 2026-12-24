"""Adapt mono PCM16 to NeMo Speech's REST and relay its cache-aware WebSocket."""
import asyncio
import hashlib
import io
import math
import os
from pathlib import Path
import re
import signal
import tempfile
import unicodedata
import urllib.request
import wave

from aiohttp import ClientError, ClientSession, ClientTimeout, FormData, WSMsgType, web

MODEL = "nemotron-3.5-asr-streaming-0.6b.q8_0.gguf"
REV = "ea30d66debe3740a08b573244286791d423d6b3e"
MODEL_SHA256 = "3fc991d3badad7277c11030a7519832cddaf2057aafed6d4b25147e953a070b1"
URL = f"https://huggingface.co/nvidia/nemotron-3.5-asr-streaming-0.6b/resolve/{REV}/{MODEL}"
UPSTREAM = "http://127.0.0.1:9001"
STREAM = "/v1/audio/transcriptions/realtime"
MAX_PCM = 120 * 60 * 32000
CLIENT = web.AppKey("client", ClientSession)
NATIVE = web.AppKey("native", asyncio.Task)


def wav_bytes(pcm):
    output = io.BytesIO()
    with wave.open(output, "wb") as wav:
        wav.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
        wav.writeframes(pcm)
    return output.getvalue()


def _lexical_key(text):
    return "".join(char for char in unicodedata.normalize("NFKC", text).casefold() if char.isalnum())


def _surface_words(text):
    """Preserve native punctuation without assigning times to punctuation-only tokens."""
    words = []
    leading = ""
    for chunk in text.split():
        if _lexical_key(chunk):
            words.append(leading + chunk)
            leading = ""
        elif all(char in "\u00ab\u201c\u201e([{" for char in chunk):
            leading += chunk
        elif words and not leading:
            separator = "" if all(char in ".,!?;:\u2026\u00bb\u201d)]}" for char in chunk) else " "
            words[-1] += separator + chunk
        else:
            leading += chunk + " "
    if leading and words:
        words[-1] += " " + leading.rstrip()
    return words


def _align_surface(text, words):
    # The display string can join adjacent timed fragments (e.g. split
    # syllables). Require the exact ordered lexical content and contiguous
    # timing, without splitting any original time range or inventing words.
    result = []
    pos = 0
    for rendered in _surface_words(text):
        start = pos
        key = _lexical_key(rendered)
        joined = ""
        while pos < len(words) and joined != key:
            row = words[pos]
            fragment = _lexical_key(row["word"])
            if not fragment or not key.startswith(joined + fragment):
                return words
            if pos > start:
                previous = words[pos - 1]
                if (row["start"] < previous["start"] or row["end"] < previous["end"]
                        or row["start"] - previous["end"] > 0.12):
                    return words
            joined += fragment
            pos += 1
        if start == pos or joined != key:
            return words
        result.append(dict(word=rendered, start=words[start]["start"], end=words[pos - 1]["end"],
                           confidence=min(row["confidence"] for row in words[start:pos])))
    return result if pos == len(words) else words


def normalize(result):
    # Use the model's real word alignment; never spread words proportionally.
    if not isinstance(result["text"], str) or not isinstance(result["words"], list):
        raise ValueError("Invalid ASR response")
    words = []
    for item in result["words"]:
        word = item["word"]
        start, end, confidence = (float(item[key]) for key in ("start", "end", "confidence"))
        if not isinstance(word, str) or not all(map(math.isfinite, (start, end, confidence))):
            raise ValueError("Invalid ASR word")
        if not 0 <= start <= end or not 0 <= confidence <= 1:
            raise ValueError("Invalid ASR timestamps or confidence")
        words.append(dict(word=word, start=start, end=end, confidence=confidence))
    if result["text"].strip() and not words:
        raise ValueError("ASR returned text without required word timestamps")
    return dict(text=result["text"], words=_align_surface(result["text"], words))


def validated_model(path):
    with path.open("rb") as model:
        if hashlib.file_digest(model, "sha256").hexdigest() != MODEL_SHA256:
            raise ValueError(f"Nemotron checkpoint checksum mismatch: {path}")
    return path


def acquire_model():
    configured = os.environ.get("NEMOTRON_ASR_MODEL_PATH")
    if configured:
        path = Path(configured)
        if not path.is_file():
            raise FileNotFoundError(path)
        return validated_model(path)
    path = Path("/models") / MODEL
    if path.is_file():
        return validated_model(path)
    # A failed download never leaves a half-written checkpoint at its final path.
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        temp_path = Path(tmp.name)
        try:
            digest = hashlib.sha256()
            with urllib.request.urlopen(URL, timeout=60) as response:
                while data := response.read(1024 * 1024):
                    tmp.write(data)
                    digest.update(data)
            if digest.hexdigest() != MODEL_SHA256:
                raise ValueError("Downloaded Nemotron checkpoint SHA-256 mismatch")
            tmp.close()
            temp_path.replace(path)
        finally:
            temp_path.unlink(missing_ok=True)
    return path


def check_amd_budget():
    node = os.environ.get("NEMOTRON_AMD_RENDER_NODE", "/dev/dri/renderD128")
    if not re.fullmatch(r"/dev/dri/renderD[0-9]+", node) or not Path(node).is_char_device():
        raise ValueError("A valid AMD render device must be passed to the container")
    device = Path("/sys/class/drm") / Path(node).name / "device"
    if (device / "vendor").read_text().strip() != "0x1002" or (device / "driver").resolve().name != "amdgpu":
        raise ValueError("Render device must use the AMDGPU driver")
    cap = int((device / "mem_info_vram_total").read_text())
    if cap <= 0:
        raise ValueError("AMDGPU reports no usable VRAM")
    if os.environ.get("NEMOTRON_AMD_ALLOW_UNCAPPED") != "1" and cap > 4 * 1024**3:
        raise ValueError("Configure amdgpu.vramlimit=4096 before starting GPU ASR")


async def native_runtime(app):
    async def launch():
        device = os.environ.get("NEMOTRON_ASR_DEVICE", "cpu")
        if device not in {"cpu", "vulkan"}:
            raise ValueError("NEMOTRON_ASR_DEVICE must be cpu or vulkan")
        threads = int(os.environ.get("NEMOTRON_ASR_THREADS", "8"))
        if not 1 <= threads <= 128:
            raise ValueError("NEMOTRON_ASR_THREADS must be between 1 and 128")
        if device == "vulkan":
            check_amd_budget()
        path = await asyncio.to_thread(acquire_model)
        # LAN Radeon profile opts out of batching while the Vulkan crash is investigated.
        batching = ["--asr.batching.enabled=false"] if os.environ.get("NEMOTRON_ASR_DISABLE_BATCHING") == "1" else []
        process = await asyncio.create_subprocess_exec(
            "nemo-speech", "serve", "--asr-model", str(path),
            "--host", "127.0.0.1", "--port", "9001", "--no-ui", "--threads", "8",
            "--read-timeout", "300", "--write-timeout", "300", "--max-upload-mb", "256",
            "--asr.backend.threads", str(threads),
            "--asr.backend.gpu", "-1" if device == "cpu" else "0",
            "--endpointing",
            *batching,
            "--asr.streaming.chunk_size", "0.16",
            "--asr.streaming.rnnt_right_context", "1",
            env={**os.environ, "OMP_NUM_THREADS": str(threads)},
        )
        try:
            raise RuntimeError(f"Native ASR stopped ({await process.wait()})")
        finally:
            if process.returncode is None:
                process.terminate()
                try:
                    await asyncio.wait_for(process.wait(), 5)
                except TimeoutError:
                    process.kill()
                    await process.wait()

    task = asyncio.create_task(launch())
    app[NATIVE] = task
    try:
        yield
    finally:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)


async def http_client(app):
    async with ClientSession(timeout=ClientTimeout(total=900, connect=5)) as client:
        app[CLIENT] = client
        yield


async def health(request):
    try:
        async with request.app[CLIENT].get(UPSTREAM + "/ready", timeout=3) as reply:
            if reply.status == 200:
                return web.Response(text="ok")
    except (ClientError, TimeoutError):
        pass
    return web.Response(status=503, text="ASR not ready")


async def transcribe(request):
    pcm = await request.read()
    if len(pcm) % 2:
        raise web.HTTPBadRequest(text="Expected even-length PCM16")
    if not pcm or pcm.count(0) == len(pcm):
        result = dict(text="", words=[])
    else:
        form = FormData()
        form.add_field("file", wav_bytes(pcm), filename="channel.wav", content_type="audio/wav")
        form.add_field("response_format", "verbose_json")
        form.add_field("timestamp_granularities[]", "word")
        form.add_field("automatic_punctuation", "true")
        form.add_field("language", os.environ.get("NEMOTRON_ASR_LANGUAGE", "ru-RU"))
        try:
            async with request.app[CLIENT].post(UPSTREAM + "/v1/audio/transcriptions", data=form) as reply:
                if reply.status != 200:
                    return web.Response(status=503 if reply.status == 429 else 502, text="Native ASR request failed")
                result = normalize(await reply.json())
        except (ClientError, TimeoutError, ValueError, KeyError, TypeError):
            return web.Response(status=502, text="Native ASR returned no usable transcript")
    if request.path == "/transcribe":
        return web.Response(text=result["text"])
    return web.json_response(result)


async def relay(source, target):
    async for msg in source:
        if msg.type == WSMsgType.TEXT:
            await target.send_str(msg.data)
        elif msg.type == WSMsgType.BINARY:
            await target.send_bytes(msg.data)
        else:
            break


async def stream(request):
    try:
        async with request.app[CLIENT].ws_connect(UPSTREAM + STREAM, max_msg_size=1024**2) as native:
            peer = web.WebSocketResponse(max_msg_size=1024**2)
            await peer.prepare(request)
            tasks = [asyncio.create_task(relay(peer, native)), asyncio.create_task(relay(native, peer))]
            try:
                await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            finally:
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)
                await peer.close()
            return peer
    except (ClientError, TimeoutError):
        raise web.HTTPServiceUnavailable(text="ASR not ready")


def create_app(run_native=True):
    app = web.Application(client_max_size=MAX_PCM)
    app.cleanup_ctx.append(http_client)
    if run_native:
        app.cleanup_ctx.append(native_runtime)
    app.router.add_get("/", health)
    app.router.add_get("/health", health)
    app.router.add_get(STREAM, stream)
    for endpoint in ("/transcribe", "/transcribe-json", "/transcribe-json-vad"):
        app.router.add_post(endpoint, transcribe)
    return app


async def main():
    app = create_app()
    runner = web.AppRunner(app)
    await runner.setup()
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, stop.set)
    stop_task = asyncio.create_task(stop.wait())
    try:
        await web.TCPSite(runner, "0.0.0.0", 9000).start()
        done, _ = await asyncio.wait({app[NATIVE], stop_task}, return_when=asyncio.FIRST_COMPLETED)
        if app[NATIVE] in done:
            await app[NATIVE]  # Propagate model/download/native failure to Docker.
    finally:
        stop_task.cancel()
        await runner.cleanup()


if __name__ == "__main__":
    asyncio.run(main())
