"""Проверяет фоновый отчёт по тестовому интервью без открытого браузера."""

import argparse
import io
import json
import os
import re
import subprocess
import time
import urllib.error
import urllib.request
import wave
import xml.etree.ElementTree as ET
import zipfile

BASE = os.environ.get("STT_SMOKE_BASE_URL", "http://127.0.0.1:8080").rstrip("/")
XLSX_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"


def request(path, body=None, headers=None):
    req = urllib.request.Request(BASE + path, data=body, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=45) as response:
            data = response.read()
            return json.loads(data) if "json" in response.headers.get("Content-Type", "") else data
    except urllib.error.HTTPError as error:
        raise RuntimeError(f"{path}: HTTP {error.code}: {error.read().decode('utf-8', 'replace')}") from error


def cell_text(document, address):
    cell = document.find(f".//{{{XLSX_NS}}}c[@r='{address}']")
    if cell is None:
        return ""
    inline = cell.find(f"{{{XLSX_NS}}}is")
    if inline is not None:
        return "".join(node.text or "" for node in inline.iter(f"{{{XLSX_NS}}}t"))
    value = cell.find(f"{{{XLSX_NS}}}v")
    return value.text or "" if value is not None else ""


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("reference", help="неперсональный WAV PCM16 mono 16 кГц с речью")
    parser.add_argument("--restart-worker", metavar="CONTAINER",
                        help="остановить и перезапустить указанный тестовый контейнер во время обработки")
    args = parser.parse_args()
    with wave.open(args.reference, "rb") as audio:
        if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate()) != (1, 2, 16000):
            raise ValueError("Требуется WAV PCM16 mono 16 кГц")
        speech = audio.readframes(16000 * 8)
    start = request("/api/test/start", json.dumps({"candidate": "Тест", "nemotronAsrEnabled": True}).encode(),
                    {"Content-Type": "application/json"})
    session = start["session_id"]
    headers = {"X-Session-Id": session}
    print("session=" + session, flush=True)
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        state = request("/api/status", headers=headers)
        if state.get("integration", {}).get("question"):
            break
        time.sleep(0.5)
    else:
        raise RuntimeError("Не получен вопрос")
    confirmed_question = state["integration"]["question"]["text"]
    request("/api/question/asked", b"", headers)
    audio = speech + bytes(32000 * 3)
    for sequence, offset in enumerate(range(0, len(audio), 20480)):
        request("/api/audio", audio[offset:offset + 20480],
                {**headers, "Content-Type": "application/octet-stream", "X-Sequence": str(sequence)})
        time.sleep(0.64)
    request("/api/finish", b"", headers)
    deadline = time.monotonic() + 600
    restarted = False
    while time.monotonic() < deadline:
        state = request("/api/interviews/" + session)
        print(json.dumps(state, ensure_ascii=False), flush=True)
        if args.restart_worker and not restarted and state.get("finalizationStatus") == "running":
            subprocess.run(["docker", "kill", args.restart_worker], check=True, stdout=subprocess.DEVNULL)
            subprocess.run(["docker", "start", args.restart_worker], check=True, stdout=subprocess.DEVNULL)
            restarted = True
            print("Обработчик принудительно перезапущен во время обработки", flush=True)
        if state.get("reportStatus") == "error":
            raise RuntimeError("Ошибка фоновой обработки")
        if state.get("audioStatus") == "saved" and state.get("reportStatus") == "ready":
            if args.restart_worker and not restarted:
                raise RuntimeError("Обработка завершилась до проверки перезапуска")
            report = request("/api/interviews/" + session + "/artifacts/report_xlsx")
            summary = request("/api/interviews/" + session + "/artifacts/report_json")
            if not isinstance(summary, dict) or not isinstance(summary.get("report"), dict):
                raise RuntimeError("Нет структурированного отчёта для интерфейса")
            transcript = request("/api/interviews/" + session + "/artifacts/transcript_md").decode("utf-8")
            with zipfile.ZipFile(io.BytesIO(report)) as document:
                names = document.namelist()
                if "xl/workbook.xml" not in names or "xl/worksheets/sheet2.xml" not in names:
                    raise RuntimeError("В XLSX отсутствует структура анкеты IT One")
                workbook = ET.fromstring(document.read("xl/workbook.xml"))
                sheets = workbook.findall(f".//{{{XLSX_NS}}}sheet")
                sheet_names = [sheet.get("name") for sheet in sheets]
                if sheet_names != ["Summary", "Вопросы", "Задачи", "Легенда", "Config", "Changelog"]:
                    raise RuntimeError("В XLSX изменился состав или порядок исходных листов: " + str(sheet_names))
                config = sheets[4]
                if config.get("state") != "hidden":
                    raise RuntimeError("Служебный лист Config должен оставаться скрытым")
                summary = ET.fromstring(document.read("xl/worksheets/sheet1.xml"))
                questions = ET.fromstring(document.read("xl/worksheets/sheet2.xml"))
                if "Ответов получено:" not in cell_text(summary, "D5"):
                    raise RuntimeError("В сводке XLSX отсутствует состояние итогового интервью")
                question_cells = [
                    cell_text(questions, cell.get("r"))
                    for cell in questions.findall(f".//{{{XLSX_NS}}}c")
                    if cell.get("t") == "inlineStr" and re.fullmatch(r"E[1-9]\d*", cell.get("r", ""))
                ]
                labels = [value for value in question_cells if value]
                if len(labels) < 50:
                    raise RuntimeError("В анкете меньше 50 вопросов Java-банка")
                if labels[0] != confirmed_question:
                    raise RuntimeError(
                        f"Первый вопрос XLSX {labels[0]!r} не совпадает с заданным {confirmed_question!r}"
                    )
            words = [word.lower() for word in re.findall(r"[А-Яа-яЁё]{5,}", transcript)
                     if word.lower() not in {"кандидат", "интервьюер"}]
            if not words:
                raise RuntimeError("В архивной транскрипции нет текста контрольного интервью")
            print("OK: анкета IT One, JSON и транскрипция доступны по прежнему ID", flush=True)
            return
        time.sleep(3)
    raise RuntimeError("Отчёт не готов за 10 минут: " + session)


if __name__ == "__main__":
    main()
