"""Exercise both live and final recognition against the same real speech fixture."""

import argparse
import json
from pathlib import Path
from time import perf_counter, sleep
from urllib.request import Request, urlopen

from websocket import create_connection


def assert_words(words, pcm):
    # The fixture has speech in Russian, but TTS pronunciation may differ
    # enough that exact spelling is unsuitable for a platform smoke test.
    if not words:
        raise AssertionError("Nemotron returned no timestamped speech")
    duration = len(pcm) / 32000
    for word in words:
        if not word["word"].strip() or not (0 <= word["start"] <= word["end"] <= duration + 0.3):
            raise AssertionError(f"Invalid word timestamps: {word!r}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--audio", type=Path, required=True, help="16 kHz mono PCM16 LE")
    parser.add_argument("--ws-url", default="ws://127.0.0.1:8080/ws/stt")
    parser.add_argument("--asr-url", default="http://127.0.0.1:19000")
    parser.add_argument("--pace", action="store_true", help="send WebSocket audio at real-time speed")
    args = parser.parse_args()
    pcm = args.audio.read_bytes()
    if not pcm or len(pcm) % 2:
        raise ValueError("Expected a non-empty PCM16 fixture")

    started = perf_counter()
    with urlopen(Request(args.asr_url + "/transcribe-json", data=pcm,
                         headers={"Content-Type": "application/octet-stream"}), timeout=120) as response:
        assert_words(json.load(response)["words"], pcm)
    elapsed = perf_counter() - started
    print(f"Final HTTP: {elapsed:.3f}s for {len(pcm) / 32000:.3f}s audio; RTF={elapsed / (len(pcm) / 32000):.3f}")

    ws = create_connection(args.ws_url, timeout=120)
    try:
        # Keep individual WebSocket messages below the Java gateway frame limit.
        live_started = perf_counter()
        for start in range(0, len(pcm), 3200):
            if args.pace:
                sleep(max(0, live_started + start / 32000 - perf_counter()))
            ws.send_binary(pcm[start:start + 3200])
        last_audio = perf_counter()
        ws.send("eof")
        while True:
            frame = ws.recv()
            if not frame:
                raise AssertionError("WebSocket closed before emitting final text")
            event = json.loads(frame)
            if event["type"] == "error":
                raise AssertionError(event)
            if event["type"] == "final" and event.get("text", "").strip():
                assert_words(event["words"], pcm)
                print(f"Live WebSocket: {perf_counter() - last_audio:.3f}s from last audio to final text")
                break
    finally:
        ws.close()
    print("OK: Nemotron live WebSocket and final HTTP returned real timestamped speech.")


if __name__ == "__main__":
    main()
