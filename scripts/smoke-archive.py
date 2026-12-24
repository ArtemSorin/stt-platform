"""Проверяет двухканальное интервью на локальном стенде с контрольным WAV."""

import argparse
import json
import io
import struct
import subprocess
import time
import urllib.error
import urllib.request
import wave
import zipfile

BASE = "http://127.0.0.1:8080"


def request(path, body=None, headers=None):
    req = urllib.request.Request(BASE + path, data=body, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=180) as response:
            content = response.read()
            return json.loads(content) if content and "json" in response.headers.get("Content-Type", "") else content
    except urllib.error.HTTPError as error:
        raise RuntimeError(f"{path}: HTTP {error.code}: {error.read().decode('utf-8', 'replace')}") from error


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("reference", help="неперсональный моно WAV PCM16 16 кГц с голосом кандидата")
    parser.add_argument("--container", help="имя контейнера STT для проверки распознавания и диаризации")
    parser.add_argument("--duration-seconds", type=int, default=8,
                        help="длительность повторяемого участка для реального нагрузочного прогона")
    parser.add_argument("--load-only", action="store_true",
                        help="после потока вывести метрики очереди, не запускать тяжёлую архивную финализацию")
    args = parser.parse_args()
    if args.duration_seconds < 1:
        raise ValueError("Длительность интервью должна быть положительной")
    with wave.open(args.reference, "rb") as audio:
        if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate()) != (1, 2, 16000):
            raise ValueError("Требуется моно PCM16 16 кГц")
        reference = audio.readframes(16000 * 10)
        audio.rewind()
        source_speech = audio.readframes(16000 * 8)
    if len(reference) < 16000 * 2 * 5:
        raise ValueError("Эталон должен содержать не менее 5 секунд")
    target_bytes = args.duration_seconds * 16000 * 2
    speech = (source_speech * ((target_bytes + len(source_speech) - 1) // len(source_speech)))[:target_bytes]
    state = request("/api/enrollment/start", b"")
    session = state["session_id"]
    headers = {"X-Session-Id": session, "Content-Type": "application/octet-stream"}
    print("session=" + session + ", duration_seconds=" + str(args.duration_seconds), flush=True)
    for sequence, position in enumerate(range(0, len(reference), 20480)):
        request("/api/enrollment/audio", reference[position:position + 20480], {**headers, "X-Sequence": str(sequence)})
    state = request("/api/enrollment/finish", b"", {**headers, "X-Audio-Mode": "channels"})
    if state.get("phase") != "live":
        raise RuntimeError("Эталон не принят: " + json.dumps(state, ensure_ascii=False))
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        state = request("/api/status", headers=headers)
        if state.get("integration", {}).get("question"):
            break
        time.sleep(0.5)
    else:
        raise RuntimeError("После регистрации не получен первый вопрос")
    request("/api/question/asked", b"", headers)
    queue_metrics = {"max_depth_frames": 0, "max_oldest_age_ms": 0, "overflow_count": 0,
                     "dropped_frames": 0, "captured_audio_seconds": 0.0, "fallback_reason": None,
                     "fallback_start_sample": None, "samples": 0}
    last_progress = time.monotonic()
    for sequence, position in enumerate(range(0, len(speech), 20480)):
        chunk = speech[position:position + 20480]
        samples = struct.unpack("<" + "h" * (len(chunk) // 2), chunk)
        stereo = bytearray()
        for sample in samples:
            stereo.extend(struct.pack("<hh", sample, ~sample))
        request("/api/audio/channels", bytes(stereo), {**headers, "X-Sequence": str(sequence)})
        if sequence % 8 == 7 or position + len(chunk) == len(speech):
            state = request("/api/status", headers=headers)
            capture = state.get("capture", {})
            queue_metrics["max_depth_frames"] = max(queue_metrics["max_depth_frames"],
                                                       int(capture.get("max_depth_frames", 0)))
            queue_metrics["max_oldest_age_ms"] = max(queue_metrics["max_oldest_age_ms"],
                                                        int(capture.get("oldest_age_ms", 0)))
            queue_metrics["overflow_count"] = int(capture.get("overflow_count", 0))
            queue_metrics["dropped_frames"] = int(capture.get("dropped_frames", 0))
            queue_metrics["captured_audio_seconds"] = float(capture.get(
                "captured_audio_seconds", state.get("integration", {}).get("audio_seconds", 0.0)))
            queue_metrics["fallback_reason"] = state.get("fallback_reason")
            queue_metrics["fallback_start_sample"] = state.get("fallback_start_sample")
            queue_metrics["samples"] += 1
            if time.monotonic() - last_progress >= 60:
                print("queue_progress=" + json.dumps(queue_metrics, ensure_ascii=False), flush=True)
                last_progress = time.monotonic()
        time.sleep(0.64)
    state = request("/api/status", headers=headers)
    capture = state.get("capture", {})
    queue_metrics["max_depth_frames"] = max(queue_metrics["max_depth_frames"],
                                               int(capture.get("max_depth_frames", 0)))
    queue_metrics["max_oldest_age_ms"] = max(queue_metrics["max_oldest_age_ms"],
                                                int(capture.get("oldest_age_ms", 0)))
    queue_metrics["overflow_count"] = int(capture.get("overflow_count", 0))
    queue_metrics["dropped_frames"] = int(capture.get("dropped_frames", 0))
    queue_metrics["captured_audio_seconds"] = float(capture.get(
        "captured_audio_seconds", state.get("integration", {}).get("audio_seconds", 0.0)))
    queue_metrics["fallback_reason"] = state.get("fallback_reason")
    queue_metrics["fallback_start_sample"] = state.get("fallback_start_sample")
    if abs(queue_metrics["captured_audio_seconds"] - args.duration_seconds) > 0.16:
        raise RuntimeError("Передана не вся запись: запрошено " + str(args.duration_seconds)
                           + " с, принято " + str(queue_metrics["captured_audio_seconds"]) + " с")
    if queue_metrics["overflow_count"] and queue_metrics["fallback_reason"] != "queue_overflow":
        raise RuntimeError("Переполнение очереди не включило разрешённый резерв: "
                           + json.dumps(queue_metrics, ensure_ascii=False))
    if args.load_only:
        print("queue_metrics=" + json.dumps(queue_metrics, ensure_ascii=False), flush=True)
        return
    request("/api/finish", b"", headers)
    deadline = time.monotonic() + max(240, args.duration_seconds * 2)
    while time.monotonic() < deadline:
        time.sleep(2)
        try:
            state = request("/api/interviews/" + session)
        except (RuntimeError, urllib.error.URLError) as error:
            print(f"Ожидание сервиса: {error}", flush=True)
            continue
        print(json.dumps(state, ensure_ascii=False), flush=True)
        if state["audioStatus"] == "saved" and state["reportStatus"] == "ready":
            recording = request("/api/interviews/" + session + "/artifacts/audio_wav")
            if recording[:4] != b"RIFF" or recording[8:12] != b"WAVE":
                raise RuntimeError("Архив не вернул WAV")
            with wave.open(io.BytesIO(recording), "rb") as archived:
                if (archived.getnchannels(), archived.getsampwidth(), archived.getframerate()) != (2, 2, 16000):
                    raise RuntimeError("Неверный формат архивной записи")
                frames = archived.readframes(archived.getnframes())
                if len(frames) != len(speech) * 2:
                    raise RuntimeError("Архив содержит неверную длительность записи")
                actual_system = bytearray(len(speech))
                actual_microphone = bytearray(len(speech))
                actual_system[0::2], actual_system[1::2] = frames[0::4], frames[1::4]
                actual_microphone[0::2], actual_microphone[1::2] = frames[2::4], frames[3::4]
                expected_microphone = bytes(value ^ 0xFF for value in speech)
                if actual_system != speech or actual_microphone != expected_microphone:
                    raise RuntimeError("Каналы WAV отличаются от отправленных")
            report = request("/api/interviews/" + session + "/artifacts/report_xlsx")
            if not report.startswith(b"PK"):
                raise RuntimeError("Архив не вернул XLSX")
            summary = request("/api/interviews/" + session + "/artifacts/report_json")
            if not isinstance(summary, dict) or not isinstance(summary.get("report"), dict):
                raise RuntimeError("Архив не вернул структурированный JSON отчёта")
            transcript = request("/api/interviews/" + session + "/artifacts/transcript_md").decode("utf-8")
            if not transcript.strip():
                raise RuntimeError("Архив не вернул итоговую транскрипцию")
            transcripts = request("/api/interviews/" + session + "/artifacts/transcripts_zip")
            with zipfile.ZipFile(io.BytesIO(transcripts)) as bundle:
                if not {"transcript.md", "transcript-timed.md"}.issubset(bundle.namelist()):
                    raise RuntimeError("ZIP транскрипций неполный")
            if args.container:
                command = "cat /data/runs/*" + session[:8] + "*/stt-events.jsonl"
                output = subprocess.check_output(["docker", "exec", args.container, "sh", "-c", command], text=True, encoding="utf-8")
                events = [json.loads(line) for line in output.splitlines()]
                if not any(event.get("text", "").strip() for event in events):
                    raise RuntimeError("Nemotron ASR не распознал речь")
                command = "cat /data/diarization/*" + session[:8] + "*/segments.json"
                segments = json.loads(subprocess.check_output(
                    ["docker", "exec", args.container, "sh", "-c", command], text=True, encoding="utf-8"))
                if not any(segment.get("label") == "Кандидат" for segment in segments):
                    raise RuntimeError("Нет подтверждённого сегмента кандидата")
            if queue_metrics["overflow_count"] or queue_metrics["dropped_frames"]:
                raise RuntimeError("Очередь диаризации переполнилась в контрольном потоке: "
                                   + json.dumps(queue_metrics, ensure_ascii=False))
            if queue_metrics["max_depth_frames"] > 256:
                raise RuntimeError("Пиковая глубина выше 80% ёмкости: "
                                   + json.dumps(queue_metrics, ensure_ascii=False))
            print("queue_metrics=" + json.dumps(queue_metrics, ensure_ascii=False), flush=True)
            print("OK: session=" + session + ", WAV, транскрипция, JSON и XLSX доступны", flush=True)
            return
    raise RuntimeError("Истекло ожидание архива: " + session)


if __name__ == "__main__":
    main()
