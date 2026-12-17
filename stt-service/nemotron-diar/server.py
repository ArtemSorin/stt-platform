"""Stateful HTTP adapter for Nemotron's standalone streaming diarization C ABI."""
import array
import asyncio
from concurrent.futures import ThreadPoolExecutor
import ctypes as C
from dataclasses import dataclass
from pathlib import Path
import hmac
import json
import logging
import os
import subprocess
import sys
import time
import uuid

from aiohttp import web

RATE = 16000
MAX_BODY = 256 * 1024
MAX_SAMPLES = 4 * 60 * 60 * RATE
PRESET = "v3-streaming"
NATIVE = web.AppKey("native", object)
LOG = logging.getLogger(__name__)


class Config(C.Structure):
    _fields_ = [
        ("size", C.c_size_t), ("model_path", C.c_char_p), ("gpu", C.c_int),
        ("preset", C.c_char_p), ("chunk", C.c_int), ("right", C.c_int),
        ("left", C.c_int), ("fifo", C.c_int), ("speaker_cache", C.c_int),
        ("update_period", C.c_int),
    ]


class Segment(C.Structure):
    _fields_ = [("start", C.c_double), ("end", C.c_double), ("speaker", C.c_int)]


class Native:
    def __init__(self, path, model_path, preset, gpu):
        self.lib = C.CDLL(path)
        abi = {
            "asr_last_error": (C.c_char_p, ()),
            "diar_create": (C.c_int, (C.POINTER(Config), C.POINTER(C.c_void_p))),
            "diar_destroy": (None, (C.c_void_p,)),
            "diar_stream_open": (C.c_int, (C.c_void_p, C.POINTER(C.c_void_p))),
            "diar_stream_close": (None, (C.c_void_p,)),
            "diar_stream_push_f32": (C.c_int, (C.c_void_p, C.POINTER(C.c_float), C.c_size_t, C.c_int)),
            "diar_stream_finish": (C.c_int, (C.c_void_p,)),
            "diar_frame_count": (C.c_int64, (C.c_void_p,)),
            "diar_seconds_per_frame": (C.c_double, (C.c_void_p,)),
            "diar_segments": (C.c_int, (C.c_void_p, C.c_void_p, C.POINTER(Segment), C.c_size_t, C.POINTER(C.c_size_t))),
        }
        for name, (result, args) in abi.items():
            fn = getattr(self.lib, "nemo_speech_" + name)
            fn.restype = result
            fn.argtypes = args
            setattr(self, name, fn)
        self.model = C.c_void_p()
        cfg = Config(C.sizeof(Config), os.fsencode(model_path), gpu, preset.encode())
        self.check(self.diar_create(C.byref(cfg), C.byref(self.model)))
        self.frame_seconds = self.diar_seconds_per_frame(self.model)

    def check(self, code):
        if code:
            detail = self.asr_last_error()
            raise RuntimeError(f"Native status {code}: {detail.decode(errors='replace') if detail else 'unknown'}")

    def open(self):
        handle = C.c_void_p()
        self.check(self.diar_stream_open(self.model, C.byref(handle)))
        return handle

    def close(self, handle):
        self.diar_stream_close(handle)

    def shutdown(self):
        self.diar_destroy(self.model)

    def push(self, handle, pcm):
        values = array.array("h")
        values.frombytes(pcm)
        if sys.byteorder != "little":
            values.byteswap()
        floats = array.array("f", (sample / 32768.0 for sample in values))
        view = (C.c_float * len(floats)).from_buffer(floats)
        self.check(self.diar_stream_push_f32(handle, view, len(floats), RATE))

    def finish(self, handle):
        self.check(self.diar_stream_finish(handle))

    def snapshot(self, handle):
        count = C.c_size_t()
        self.check(self.diar_segments(handle, None, None, 0, C.byref(count)))
        segments = (Segment * count.value)()
        if count.value:
            self.check(self.diar_segments(handle, None, segments, len(segments), C.byref(count)))
        return {"processedSeconds": self.diar_frame_count(handle) * self.frame_seconds,
                "segments": [{"speaker": s.speaker, "start": s.start, "end": s.end}
                             for s in segments[:count.value]]}


@dataclass
class Session:
    handle: object
    last: float
    samples: int = 0
    finished: bool = False


class Registry:
    """Diarizer shares weights, but each stream owns its native caches and counters.
    All C calls, including expiry and destruction, use the same executor thread.
    """
    def __init__(self, native, preset, limit=2, ttl=120):
        self.native = native
        self.preset = preset
        self.limit = limit
        self.ttl = ttl
        self.sessions = {}

    def reap(self):
        now = time.monotonic()
        for key, session in list(self.sessions.items()):
            if now - session.last >= self.ttl:
                self.drop(key)

    def drop(self, key):
        session = self.sessions.pop(key, None)
        if session is not None:
            self.native.close(session.handle)

    def close(self):
        for key in list(self.sessions):
            self.drop(key)
        self.native.shutdown()

    def create(self, preset):
        if preset != self.preset:
            raise web.HTTPBadRequest(text="Unsupported preset")
        self.reap()
        if len(self.sessions) >= self.limit:
            raise web.HTTPTooManyRequests(text="Diarization capacity exhausted")
        key = uuid.uuid4().hex
        self.sessions[key] = Session(self.native.open(), time.monotonic())
        return {"id": key}

    def apply(self, key, command, pcm):
        self.reap()
        session = self.sessions.get(key)
        if session is None:
            raise web.HTTPNotFound()
        if command == "feed" and session.finished:
            raise web.HTTPConflict(text="Diarization stream finished")
        if command == "feed" and session.samples + len(pcm) // 2 > MAX_SAMPLES:
            raise web.HTTPRequestEntityTooLarge(max_size=MAX_SAMPLES * 2, actual_size=session.samples * 2 + len(pcm))
        try:
            if command == "feed" and pcm:
                self.native.push(session.handle, pcm)
                session.samples += len(pcm) // 2
            elif command == "flush" and not session.finished:
                self.native.finish(session.handle)
                session.finished = True
            return self.native.snapshot(session.handle)
        except RuntimeError:
            self.drop(key)  # A failed native push cannot safely be retried on this stream.
            raise
        finally:
            session.last = time.monotonic()


def create_app(native_factory, token, preset=PRESET, limit=2, ttl=120, insecure=False):
    if not token and not insecure:
        raise ValueError("NEMOTRON_DIAR_TOKEN is required unless explicitly insecure")
    executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="nemotron-diar")
    pending = 0

    async def invoke(fn, *args):
        nonlocal pending
        if pending >= limit * 3:
            raise web.HTTPTooManyRequests(text="Diarization request queue full")
        pending += 1
        future = asyncio.get_running_loop().run_in_executor(executor, fn, *args)
        def done(task):
            nonlocal pending
            pending -= 1
            if not task.cancelled():
                task.exception()  # Retrieve exceptions even when the HTTP client disconnected.
        future.add_done_callback(done)
        return await asyncio.shield(future)

    @web.middleware
    async def guard(request, handler):
        if token and request.path != "/health" and not hmac.compare_digest(
            request.headers.get("Authorization", "").encode(), ("Bearer " + token).encode()
        ):
            raise web.HTTPUnauthorized(headers={"WWW-Authenticate": "Bearer"})
        try:
            return await handler(request)
        except RuntimeError:
            LOG.exception("Native diarization failure")
            raise web.HTTPBadGateway(text="Diarization backend failure")

    app = web.Application(client_max_size=MAX_BODY + 1, middlewares=[guard])

    async def lifespan(app):
        loop = asyncio.get_running_loop()
        registry = None
        task = None
        try:
            registry = await loop.run_in_executor(executor, lambda: Registry(native_factory(), preset, limit, ttl))
            app[NATIVE] = registry

            async def reap_loop():
                while True:
                    await asyncio.sleep(min(10, ttl))
                    await loop.run_in_executor(executor, registry.reap)
            task = asyncio.create_task(reap_loop())
            yield
        finally:
            if task is not None:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
            if registry is not None:
                await loop.run_in_executor(executor, registry.close)
            executor.shutdown(wait=True)

    async def health(_):
        return web.Response(text="ok")

    async def create(request):
        try:
            body = await request.json() if request.can_read_body else {}
        except (json.JSONDecodeError, UnicodeError):
            raise web.HTTPBadRequest(text="Expected a JSON object")
        if not isinstance(body, dict):
            raise web.HTTPBadRequest(text="Expected a JSON object")
        return web.json_response(await invoke(request.app[NATIVE].create, body.get("preset", preset)), status=201)

    async def apply(request):
        operation = request.match_info["operation"]
        pcm = await request.read() if operation == "feed" else b""
        if len(pcm) % 2:
            raise web.HTTPBadRequest(text="Expected even-length PCM16LE")
        return web.json_response(await invoke(request.app[NATIVE].apply, request.match_info["key"], operation, pcm))

    async def close(request):
        await invoke(request.app[NATIVE].drop, request.match_info["key"])
        return web.Response(status=204)

    app.cleanup_ctx.append(lifespan)
    app.router.add_get("/health", health)
    app.router.add_get("/ready", health)
    app.router.add_post("/streams", create)
    app.router.add_post("/streams/{key}/{operation:feed|flush}", apply)
    app.router.add_delete("/streams/{key}", close)
    return app


if __name__ == "__main__":
    device = os.environ.get("NEMOTRON_DIAR_DEVICE", "vulkan")
    compiled = os.environ.get("NEMO_DIAR_COMPILED_BACKEND", "vulkan")
    if device != compiled or device not in {"cpu", "vulkan"}:
        raise SystemExit("Nemotron diarization device must match the image backend")
    token = os.environ.get("NEMOTRON_DIAR_TOKEN")
    preset = os.environ.get("NEMOTRON_DIAR_PRESET", PRESET)
    def native():
        if device == "vulkan":
            subprocess.run(["sh", "/usr/local/bin/check-amd-vram"], check=True)
            selected = Path(os.environ.get("NEMOTRON_AMD_RENDER_NODE", "/dev/dri/renderD128"))
            mapped = {p for p in Path("/dev/dri").glob("renderD*") if p.is_char_device()}
            if mapped != {selected}:
                raise RuntimeError("Map exactly one AMD render node into the sidecar")
        return Native(os.environ.get("NEMOTRON_DIAR_LIB", "/opt/nemo/lib/libnemo_speech_asr_c.so"),
                      os.environ.get("NEMOTRON_DIAR_MODEL_PATH", "/opt/models/model.gguf"), preset,
                      -1 if device == "cpu" else 0)
    web.run_app(create_app(native, token, preset, insecure=os.environ.get("NEMOTRON_DIAR_ALLOW_INSECURE") == "1"),
                port=9002, handle_signals=True)
