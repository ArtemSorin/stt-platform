"""Smoke test a running diarization sidecar against a mono 16 kHz PCM16 WAV."""
import argparse
import asyncio
import json
import os
import wave

from aiohttp import ClientSession, ClientTimeout


async def run(base, fixture, token):
    with wave.open(fixture, "rb") as wav:
        if (wav.getnchannels(), wav.getsampwidth(), wav.getframerate()) != (1, 2, 16000):
            raise ValueError("Expected mono, PCM16, 16 kHz")
        speech = wav.readframes(wav.getnframes())
    auth = {"Authorization": f"Bearer {token}"}
    async with ClientSession(timeout=ClientTimeout(total=50)) as client:
        async def check(method, path, status, *, authenticated=True, **kwargs):
            headers = auth if authenticated else {}
            async with client.request(method, base + path, headers=headers, **kwargs) as result:
                if result.status != status:
                    raise RuntimeError(f"{path}: expected {status}, got {result.status}: {await result.text()}")
                return await result.json() if result.content_type == "application/json" else await result.text()
        await check("GET", "/health", 200, authenticated=False)
        await check("GET", "/ready", 401, authenticated=False)
        await check("GET", "/ready", 200)
        first = await check("POST", "/streams", 201, json={"preset":"v3-streaming"})
        second = await check("POST", "/streams", 201, json={"preset":"v3-streaming"})
        one, two = ("/streams/" + item["id"] for item in (first, second))
        try:
            last = 0
            for offset in range(0, len(speech), 10240):
                frame = speech[offset:offset+10240]
                result = await check("POST", one + "/feed", 200, data=frame)
                assert result["processedSeconds"] >= last
                last = result["processedSeconds"]
                await check("POST", two + "/feed", 200, data=bytes(len(frame)))
            spoken = await check("POST", one + "/flush", 200)
            silence = await check("POST", two + "/flush", 200)
            assert spoken["processedSeconds"] >= last > 0 and spoken["segments"], spoken
            assert silence["processedSeconds"] > 0 and not silence["segments"], silence
            assert await check("POST", one + "/flush", 200) == spoken
            await check("POST", one + "/feed", 409, data=b"\0\0")
        finally:
            await check("DELETE", one, 204)
            await check("DELETE", two, 204)
        await check("POST", one + "/flush", 404)
        print(json.dumps({"speech": spoken, "silence": silence, "status": "ok"}))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture")
    parser.add_argument("--url", default="http://127.0.0.1:9002")
    options = parser.parse_args()
    asyncio.run(run(options.url, options.fixture, os.environ["NEMOTRON_DIAR_TOKEN"]))
