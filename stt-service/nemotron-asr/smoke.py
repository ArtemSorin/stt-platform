"""Real model smoke: Python smoke.py <16 kHz mono PCM WAV> [--expect substring]."""
import argparse
import asyncio
import json
import time
import wave

from aiohttp import ClientSession, ClientTimeout, WSMsgType

from server import STREAM, normalize


async def run(args):
    with wave.open(args.wav, "rb") as wav:
        if (wav.getnchannels(), wav.getsampwidth(), wav.getframerate()) != (1, 2, 16000):
            raise ValueError("Expected 16 kHz mono PCM16 WAV")
        pcm = wav.readframes(wav.getnframes())
    async with ClientSession(timeout=ClientTimeout(total=600)) as session:
        health = await session.get(args.url + "/health")
        assert health.status == 200 and await health.text() == "ok", "Model is not ready"
        started = time.monotonic()
        async with session.post(args.url + "/transcribe-json", data=pcm) as reply:
            reply.raise_for_status()
            batch = normalize(await reply.json())
        full_time = time.monotonic() - started
        assert batch["text"].strip() and batch["words"], batch
        assert batch["words"][-1]["end"] <= len(pcm) / 32000 + 0.5, batch
        if args.expect:
            assert args.expect.casefold() in batch["text"].casefold(), batch
        async with session.ws_connect(args.url + STREAM) as ws:
            assert (await ws.receive_json())["type"] == "session.created"
            await ws.send_json({"type": "session.update", "session": {
                "language": args.language, "word_timestamps": True, "endpointing_ms": 600,
            }})
            assert (await ws.receive_json())["type"] == "session.updated"
            started = time.monotonic()

            async def send():
                for offset in range(0, len(pcm), 5120):
                    await ws.send_bytes(pcm[offset:offset+5120])
                    await asyncio.sleep(0.16)
                await asyncio.sleep(0.2)
                await ws.send_json({"type": "input_audio_buffer.commit"})

            task = asyncio.create_task(send())
            events = []
            try:
                async with asyncio.timeout(max(30, 5*len(pcm)/32000)):
                    async for message in ws:
                        assert message.type == WSMsgType.TEXT, message
                        event = json.loads(message.data)
                        assert event["type"] != "error", event
                        if event["type"] == "input_audio_buffer.committed":
                            break
                        if event["type"].endswith((".delta", ".completed")):
                            events.append((round(time.monotonic() - started, 3), event))
            finally:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
            partial = [event for _, event in events if event["type"].endswith(".delta")]
            final = [event for _, event in events if event["type"].endswith(".completed") and event.get("transcript")]
            assert any(event.get("transcript") for event in partial), events
            assert any(event.get("words") for event in partial), events
            assert final and all(event.get("words") for event in final), events
            if args.expect:
                assert args.expect.casefold() in " ".join(event["transcript"] for event in final).casefold(), events
            print(json.dumps({"batch_seconds": round(full_time,3), "batch": batch,
                              "realtime_events": events}, ensure_ascii=False))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("wav")
    parser.add_argument("--url", default="http://127.0.0.1:9000")
    parser.add_argument("--language", default="ru-RU")
    parser.add_argument("--expect")
    asyncio.run(run(parser.parse_args()))
