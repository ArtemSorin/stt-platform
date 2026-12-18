"""Private raw PCM adapter for the pinned Whisper.cpp Vulkan server."""
import io
import json
import math
import os
from pathlib import Path
import re
import signal
import stat
import subprocess
import threading
import time
import unicodedata
import urllib.error
import urllib.request
import uuid
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

RATE = 16000
MAX_PCM = 4_194_304
UPSTREAM = "http://127.0.0.1:19004"
DIRECT = urllib.request.build_opener(urllib.request.ProxyHandler({}))
TRANSCRIBE_PATHS = ("/transcribe-json", "/transcribe-json-vad")


def _number(value):
    return isinstance(value, (float, int)) and not isinstance(value, bool) and math.isfinite(value)


def _lexical_key(text):
    return "".join(char for char in unicodedata.normalize("NFKC", text).casefold() if char.isalnum())


def _surface_words(text):
    """Attach recognized standalone marks so the Java word join can preserve them."""
    output = []
    leading = ""
    for group in text.split():
        if _lexical_key(group):
            output.append(leading + group)
            leading = ""
        elif all(char in "«“„([{" for char in group):
            leading += group
        elif output and not leading:
            # Closing punctuation belongs to the previous lexical word.
            # Keep spaces on both sides of a standalone dash or operator.
            separator = "" if all(char in ".,!?;:…»”)]}" for char in group) else " "
            output[-1] += separator + group
        else:
            leading += group + " "
    if leading and output:
        output[-1] += " " + leading.rstrip()
    return output


def group_words(payload, duration):
    """Pinned upstream puts BPE fragments (not words) in segments[].words."""
    output = []
    for segment in payload["segments"]:
        segment_words = []
        fragments = []
        text = ""
        times = []
        probabilities = []

        def finish():
            word = text.strip()
            if word and times and any(char.isalnum() for char in word):
                low, high = min(x[0] for x in times), max(x[1] for x in times)
                if high >= low:
                    row = {"word": word, "start": low, "end": high}
                    if probabilities:
                        row["confidence"] = min(probabilities)
                    segment_words.append(row)

        for fragment in segment.get("words", ()):
            piece = fragment["word"]
            if re.fullmatch(r"<\|[^|]*\|>", piece):
                continue
            fragments.append(piece)
            start, end = fragment.get("start"), fragment.get("end")
            timing = ((max(0.0, start), min(duration, end))
                      if _number(start) and _number(end) and 0 <= start <= end and start <= duration
                      else None)
            probability = fragment.get("probability")
            for part in re.findall(r"\s+|\S+", piece):
                if part.isspace():
                    finish()
                    text, times, probabilities = "", [], []
                    continue
                text += part
                if timing is not None:
                    times.append(timing)
                if _number(probability) and 0 <= probability <= 1:
                    probabilities.append(probability)
        finish()
        # The pinned native JSON separates display text from timed BPE pieces.
        # Overlay only surface differences, with an exact one-to-one lexical
        # match. A real missing/reordered word must keep its own ASR evidence.
        keys = [_lexical_key(row["word"]) for row in segment_words]
        for candidate in (segment.get("text"), "".join(fragments)):
            if not isinstance(candidate, str):
                continue
            surface = _surface_words(candidate)
            if [_lexical_key(word) for word in surface] == keys:
                for row, word in zip(segment_words, surface):
                    row["word"] = word
                break
        output.extend(segment_words)
    if not output and any(char.isalnum() for char in payload.get("text", "")):
        raise ValueError("Whisper emitted text but supplied no usable word timestamps")
    return output


def transcribe_raw(pcm, opener=DIRECT.open):
    buffer = io.BytesIO()
    with wave.open(buffer, "wb") as file:
        file.setnchannels(1)
        file.setsampwidth(2)
        file.setframerate(RATE)
        file.writeframes(pcm)
    boundary = "whisper-" + uuid.uuid4().hex
    marker = f"--{boundary}\r\n".encode()
    chunks = []
    for key, value in (("response_format", "verbose_json"), ("token_timestamps", "true")):
        chunks.extend((marker, f'Content-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'.encode()))
    chunks.extend((marker, b'Content-Disposition: form-data; name="file"; filename="audio.wav"\r\n',
                   b"Content-Type: audio/wav\r\n\r\n", buffer.getvalue(), b"\r\n",
                   f"--{boundary}--\r\n".encode()))
    request = urllib.request.Request(
        UPSTREAM + "/inference", b"".join(chunks),
        headers={"Content-Type": f"multipart/form-data; boundary={boundary}"},
    )
    # Both compatibility routes intentionally use unfiltered PCM. Upstream
    # VAD compacts the timeline and cannot provide this worker's absolute times.
    with opener(request, timeout=180) as response:
        payload = json.load(response)
    return group_words(payload, len(pcm) / (2 * RATE))


class Handler(BaseHTTPRequestHandler):
    native = None
    recognize = staticmethod(transcribe_raw)

    def json(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path != "/health":
            self.json(404, {"error": "unknown route"})
            return
        ready = self.native is not None and self.native.poll() is None
        self.json(200 if ready else 503, {"status": "ok" if ready else "unavailable"})

    def do_POST(self):
        if self.path not in TRANSCRIBE_PATHS:
            self.json(404, {"error": "unknown route"})
            return
        try:
            length = int(self.headers.get("Content-Length", ""))
        except ValueError:
            self.json(411, {"error": "Content-Length required"})
            return
        if length > MAX_PCM:
            self.json(413, {"error": "PCM exceeds 4 MiB"})
            return
        if length <= 0 or length % 2:
            self.json(400, {"error": "expected non-empty signed 16-bit mono PCM"})
            return
        self.connection.settimeout(180)
        try:
            pcm = self.rfile.read(length)
            if len(pcm) != length:
                self.json(400, {"error": "truncated PCM"})
                return
            # All-zero audio does not need the decoder and must not hallucinate text.
            self.json(200, {"words": self.recognize(pcm) if pcm.strip(b"\0") else []})
        except (ValueError, KeyError, TypeError, OSError) as exc:
            print(f"Whisper upstream failure: {exc}", flush=True)
            self.json(502, {"error": "Whisper inference failed"})


def check_render_device():
    raw = os.environ.get("WHISPER_AMD_RENDER_NODE", "/dev/dri/renderD128")
    if not re.fullmatch(r"/dev/dri/renderD[0-9]+", raw):
        raise RuntimeError("WHISPER_AMD_RENDER_NODE must identify one render device")
    node = Path(raw)
    if not stat.S_ISCHR(node.stat().st_mode):
        raise RuntimeError("Whisper AMD render node is not a character device")
    device = Path("/sys/class/drm") / node.name / "device"
    if (device / "vendor").read_text().strip() != "0x1002" or (device / "driver").resolve().name != "amdgpu":
        raise RuntimeError("Whisper render node is not using the AMDGPU driver")
    return node.stat().st_rdev


def _device_open(pid, expected_device):
    for entry in Path(f"/proc/{pid}/fd").iterdir():
        try:
            descriptor = entry.stat()
        except OSError:
            continue
        if stat.S_ISCHR(descriptor.st_mode) and descriptor.st_rdev == expected_device:
            return True
    return False


def main():
    device = check_render_device()
    command = ["/opt/whisper/bin/whisper-server", "--host", "127.0.0.1", "--port", "19004",
               "--model", "/opt/whisper/model.bin", "--language", os.environ.get("WHISPER_LANGUAGE", "ru"),
               "--threads", os.environ.get("WHISPER_THREADS", "4"), "--beam-size", "5"]
    proc = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, errors="replace", bufsize=1)
    vulkan = threading.Event()
    rejected = threading.Event()

    def logs():
        for line in proc.stdout:
            print(line.rstrip(), flush=True)
            if re.search(r"whisper_backend_init_gpu: using Vulkan\S* backend", line, re.I):
                vulkan.set()
            elif re.search(r"whisper_backend_init_gpu: failed to initialize Vulkan", line, re.I):
                rejected.set()

    threading.Thread(target=logs, daemon=True).start()

    def stopping(signum, frame):
        proc.terminate()
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, stopping)
    signal.signal(signal.SIGINT, stopping)
    try:
        until = time.monotonic() + 120
        while time.monotonic() < until and proc.poll() is None:
            try:
                with DIRECT.open(UPSTREAM + "/health", timeout=2):
                    if vulkan.is_set() and not rejected.is_set() and _device_open(proc.pid, device):
                        break
            except OSError:
                pass
            time.sleep(0.5)
        else:
            raise RuntimeError("Whisper never became ready on the selected Vulkan render device; refusing CPU fallback")
        Handler.native = proc
        with ThreadingHTTPServer(("0.0.0.0", 9004), Handler) as server:
            server.serve_forever()
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()


if __name__ == "__main__":
    main()
