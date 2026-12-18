"""Adapter wire-contract tests; no model or network dependency."""
import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import wave
import io

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

import server


class ContractTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.forms = []
        self.ready = True
        native = web.Application()
        native.router.add_get("/ready", self.native_ready)
        native.router.add_post("/v1/audio/transcriptions", self.transcription)
        native.router.add_get(server.STREAM, self.websocket)
        self.native = TestServer(native)
        await self.native.start_server()
        patcher = patch.object(server, "UPSTREAM", str(self.native.make_url("/")).rstrip("/"))
        patcher.start()
        self.addCleanup(patcher.stop)
        self.client = TestClient(TestServer(server.create_app(run_native=False)))
        await self.client.start_server()

    async def asyncTearDown(self):
        await self.client.close()
        await self.native.close()

    async def native_ready(self, request):
        return web.Response(status=200 if self.ready else 503)

    async def transcription(self, request):
        body = await request.post()
        with wave.open(io.BytesIO(body["file"].file.read())) as wav:
            self.forms.append((wav.getparams()[:3], wav.readframes(20), body["timestamp_granularities[]"],
                               body["automatic_punctuation"]))
        return web.json_response({"text": "Привет", "words": [
            {"word": "Привет", "start": 0.125, "end": 0.5, "confidence": 0.8, "speaker": 1},
        ]})

    async def websocket(self, request):
        ws = web.WebSocketResponse()
        await ws.prepare(request)
        await ws.send_json({"type": "session.created"})
        async for message in ws:
            if isinstance(message.data, bytes):
                await ws.send_bytes(message.data)
            else:
                await ws.send_str(message.data)
        return ws

    async def test_health_tracks_model_readiness(self):
        response = await self.client.get("/health")
        self.assertEqual(await response.text(), "ok")
        self.ready = False
        self.assertEqual((await self.client.get("/")).status, 503)

    async def test_transcribe_wraps_pcm_and_preserves_word_offsets(self):
        pcm = b"\x05\x00" * 10
        result = await self.client.post("/transcribe-json", data=pcm)
        self.assertEqual(await result.json(), {"text": "Привет", "words": [
            {"word": "Привет", "start": 0.125, "end": 0.5, "confidence": 0.8},
        ]})
        self.assertEqual(self.forms, [((1, 2, 16000), pcm, "word", "true")])
        self.assertEqual(await (await self.client.post("/transcribe", data=pcm)).text(), "Привет")

    async def test_silence_and_incomplete_pcm(self):
        result = await self.client.post("/transcribe-json-vad", data=b"\0" * 100)
        self.assertEqual(await result.json(), {"text": "", "words": []})
        self.assertEqual((await self.client.post("/transcribe-json", data=b"\1")).status, 400)
        self.assertEqual(self.forms, [])

    async def test_streaming_relays_frames_and_events(self):
        async with self.client.ws_connect(server.STREAM) as ws:
            self.assertEqual(await ws.receive_json(), {"type": "session.created"})
            event = {"type": "session.update", "session": {"language": "ru-RU"}}
            await ws.send_json(event)
            self.assertEqual(json.loads((await ws.receive()).data), event)
            await ws.send_bytes(b"\1\0")
            self.assertEqual((await ws.receive()).data, b"\1\0")

    def test_reused_checkpoint_must_match_pinned_hash(self):
        with TemporaryDirectory() as temp:
            path = Path(temp) / "fixture.gguf"
            path.write_bytes(b"fixture")
            with patch.object(server, "MODEL_SHA256", hashlib.sha256(b"fixture").hexdigest()):
                self.assertEqual(server.validated_model(path), path)
                path.write_bytes(b"corrupt")
                with self.assertRaisesRegex(ValueError, "checksum mismatch"):
                    server.validated_model(path)

    async def test_native_misconfiguration_fails_the_supervision_task(self):
        app = web.Application()
        context = server.native_runtime(app)
        with patch.dict("os.environ", {"NEMOTRON_ASR_DEVICE": "invalid"}):
            await anext(context)
            with self.assertRaisesRegex(ValueError, "must be cpu or vulkan"):
                await app[server.NATIVE]
            await context.aclose()

    def test_native_word_can_join_contiguous_timed_fragments_but_not_across_pause(self):
        rows = [dict(word="лог", start=.1, end=.3, confidence=.9),
                dict(word="ическое", start=.31, end=.6, confidence=.6),
                dict(word="равенство", start=.61, end=.9, confidence=.8)]
        text = "Логическое равенство."
        joined = server.normalize({"text": text, "words": rows})["words"]
        self.assertEqual(joined, [dict(word="Логическое", start=.1, end=.6, confidence=.6),
                                  dict(word="равенство.", start=.61, end=.9, confidence=.8)])
        rows[0]["end"] = .15
        self.assertEqual(server.normalize({"text": text, "words": rows})["words"], rows)

    def test_native_surface_preserves_word_times_and_technical_punctuation(self):
        def row(word, start, end):
            return dict(word=word, start=start, end=end, confidence=.8)
        text = "\u041e\u043d \u0441\u043a\u0430\u0437\u0430\u043b : \u00ab Kafka ! \u00bb \u2014 PostgreSQL."
        rows = [row(word, i * .2, (i + 1) * .2)
                for i, word in enumerate(["\u043e\u043d", "\u0441\u043a\u0430\u0437\u0430\u043b", "kafka", "postgresql"])]
        normalized = server.normalize({"text": text, "words": rows})
        self.assertEqual(normalized["text"], text)
        self.assertEqual("\u00abKafka!\u00bb \u2014", normalized["words"][2]["word"])
        self.assertEqual("PostgreSQL.", normalized["words"][3]["word"])
        self.assertEqual([(r["start"], r["end"], r["confidence"]) for r in rows],
                         [(r["start"], r["end"], r["confidence"]) for r in normalized["words"]])

    def test_native_surface_does_not_replace_mismatched_words(self):
        row = dict(word="Kafka", start=.1, end=.5, confidence=.8)
        for text in ("Redis.", "Kafka Redis."):
            self.assertEqual(server.normalize({"text": text, "words": [row]})["words"], [row])

    def test_invalid_native_alignment_is_not_fabricated(self):
        for result in [
            {"text": "текст", "words": []},
            {"text": "текст", "words": [{"word": "x", "start": 1, "end": 0, "confidence": 1}]},
            {"text": "текст", "words": [{"word": "x", "start": float("nan"), "end": 0, "confidence": 1}]},
        ]:
            with self.assertRaises(ValueError):
                server.normalize(result)
