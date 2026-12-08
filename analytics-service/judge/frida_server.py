#!/usr/bin/env python3
"""HTTP-сервер модели FRIDA-Decisions для analytics-service.

Модель грузится один раз. Запросы к ней идут строго по одному, но с приоритетами: «высокий» (решение
«уточнить или дальше», X-Priority: high) обгоняет «низкий» (фоновая оценка для отчёта, X-Priority: low).

  GET  /          -> ok
  GET  /status    -> бэкенд, модель, счётчики, задержки
  POST /judge     -> тело: запрос FRIDA-Decisions {"state", "questions"}; ответ: ответ модели {"answers", "margins", "usage"}
  POST /judge-batch -> список запросов -> список ответов
  POST /check     -> без запуска модели: размер запроса в токенах и инструкции, не влезающие в лимит

Бэкенды (--backend):
  torch  PyTorch, GPU (bf16) если есть, иначе CPU (fp32); точный, с кэшем текста между вопросами
  onnx   int8 ONNX на CPU без torch; в ~2,5 раза быстрее torch на CPU, но не побитово точный
  fake   детерминированная заглушка формата API, без сторонних зависимостей и весов
  heuristic  НЕ модель: подсчёт общих слов вместо логитов. Только чтобы проверить порты и протокол без весов.

Установка:  pip install -r requirements.txt   (в файле выбран бэкенд)
Запуск:     python judge/frida_server.py --backend torch --device cuda
"""
import argparse
import json
import logging
import sys
import threading
import time
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

log = logging.getLogger("frida_server")

WARMUP = {
    "state": "Вопрос: что такое JVM? Ответ кандидата: виртуальная машина, исполняет байткод.",
    "questions": {
        "full": {"type": "noul", "instructions": "Кандидат сообщает: «JVM исполняет байткод»?"},
        "level": {"type": "score", "instructions": "Оцени полноту ответа кандидата.",
                  "criteria": ["Нет ответа.", "Минимальный.", "Частичный.", "Хороший.", "Полный."]},
    },
}


@dataclass
class _Ticket:
    priority: str
    sequence: int
    request_key: str | None = None
    cancelled: bool = False


class PriorityGate:
    """Сериализует модель: решение, финальная оценка, предварительная подсказка."""

    # Финальное решение и отчёт не должны ждать предварительную подсказку.
    ORDER = {"decision": 0, "score": 1, "preview": 2}

    def __init__(self):
        self._cond = threading.Condition()
        self._busy = False
        self._active_key = None
        self._queue = []
        self._sequence = 0

    @classmethod
    def normalize_priority(cls, priority):
        """Сохраняет старые high/low-заголовки и трактует неизвестное значение как решение."""
        if isinstance(priority, bool):
            return "decision" if priority else "score"
        value = str(priority or "high").lower()
        if value == "high":
            return "decision"
        if value == "low":
            return "score"
        return value if value in cls.ORDER else "decision"

    def _cancel_previews(self):
        cancelled = 0
        for ticket in self._queue:
            if ticket.priority == "preview" and not ticket.cancelled:
                ticket.cancelled = True
                cancelled += 1
        if cancelled:
            self._queue = [ticket for ticket in self._queue if not ticket.cancelled]
            self._cond.notify_all()
        return cancelled

    def acquire(self, priority: str | bool, request_key: str | None = None):
        """Ждёт слот; любое новое действие снимает ожидающие подсказки, которые устарели."""
        priority = self.normalize_priority(priority)
        with self._cond:
            # Новая версия ответа, решение или финальный отчёт делают ожидавшие подсказки устаревшими.
            self._cancel_previews()
            self._sequence += 1
            ticket = _Ticket(priority, self._sequence, request_key)
            self._queue.append(ticket)
            while True:
                if ticket.cancelled:
                    return False
                next_ticket = min(self._queue, key=lambda item: (self.ORDER[item.priority], item.sequence))
                if not self._busy and next_ticket is ticket:
                    self._queue.remove(ticket)
                    self._busy = True
                    self._active_key = request_key
                    return True
                self._cond.wait()

    def promote(self, request_key: str):
        """Поднимает ещё не запущенную идентичную подсказку до решения."""
        with self._cond:
            for ticket in self._queue:
                if ticket.request_key == request_key and ticket.priority == "preview":
                    ticket.priority = "decision"
                    self._cond.notify_all()
                    return "queued"
            if self._busy and self._active_key == request_key:
                return "running"
            return "missing"

    def release(self):
        """Освобождает слот модели и будит ожидающие запросы."""
        with self._cond:
            self._busy = False
            self._active_key = None
            self._cond.notify_all()


class Service:
    """Сериализует вызовы модели, учитывает приоритеты и собирает метрики HTTP-сервера."""

    def __init__(self, judge, backend: str, model: str):
        self.judge, self.backend, self.model = judge, backend, model
        self.gate = PriorityGate()
        self.requests = 0
        self.errors = 0
        self.total_ms = 0.0
        self.recent = []
        self.queue_wait = []
        self.cancelled_previews = 0
        self._lock = threading.Lock()
        self._warned = set()

    def run(self, request: dict, priority: str, request_key: str | None = None) -> dict | None:
        """Оценивает один запрос и возвращает ответ backend без изменения его формата."""
        priority = self.gate.normalize_priority(priority)
        waiting = time.perf_counter()
        acquired = self.gate.acquire(priority, request_key)
        queue_wait_ms = (time.perf_counter() - waiting) * 1000
        if not acquired:
            with self._lock:
                self.cancelled_previews += 1
            log.info("FRIDA операция отменена до расчёта: priority=%s queue_wait_ms=%.1f", priority, queue_wait_ms)
            return None
        started = time.perf_counter()
        with self._lock:
            self.queue_wait = (self.queue_wait + [queue_wait_ms])[-200:]
        try:
            self._warn_long_instructions(request)
            response = self.judge(request)
        except Exception:
            with self._lock:
                self.errors += 1
            raise
        finally:
            self.gate.release()
        elapsed = (time.perf_counter() - started) * 1000
        with self._lock:
            self.requests += 1
            self.total_ms += elapsed
            self.recent = (self.recent + [elapsed])[-200:]
        log.info("FRIDA timing: priority=%s queue_wait_ms=%.1f compute_ms=%.1f", priority, queue_wait_ms, elapsed)
        return response

    def promote(self, request_key: str) -> dict:
        """Повышает приоритет расчёта с тем же ключом без дублирующего вызова модели."""
        return {"state": self.gate.promote(request_key)}

    def run_batch(self, requests: list, priority: str) -> list | None:
        """Оценивает список запросов и сохраняет порядок результатов."""
        if not self.gate.acquire(priority):
            return None
        try:
            return self.judge.judge_batch(requests)
        finally:
            self.gate.release()

    def status(self) -> dict:
        """Возвращает backend, модель, счётчики и задержки обработки."""
        with self._lock:
            recent = sorted(self.recent)
            queue_wait = sorted(self.queue_wait)
            p95 = recent[int(len(recent) * 0.95) - 1] if recent else None
            queue_p95 = queue_wait[int(len(queue_wait) * 0.95) - 1] if queue_wait else None
            return {
                "backend": getattr(self.judge, "backend", self.backend), "model": self.model,
                "requests": self.requests, "errors": self.errors,
                "avg_ms": round(self.total_ms / self.requests, 1) if self.requests else None,
                "p95_ms": round(p95, 1) if p95 is not None else None,
                "queue_wait_avg_ms": round(sum(queue_wait) / len(queue_wait), 1) if queue_wait else None,
                "queue_wait_p95_ms": round(queue_p95, 1) if queue_p95 is not None else None,
                "cancelled_previews": self.cancelled_previews,
                "state_max_tokens": getattr(self.judge, "state_max", None),
            }

    def check(self, request: dict) -> dict:
        """Размеры в токенах без запуска модели; инструкции длиннее лимита обрезаются справа вместе с суффиксом."""
        check = getattr(self.judge, "check", None)
        if check is not None:
            return check(request)
        parsed, candidates, tok = self.judge.compile(request)
        cap = self.judge.config.instruction_max_tokens
        over = sorted({c.question_id for c in candidates if self.judge.text.count(c.instruction) > cap})
        return {"tokens": self.judge.token_counts(request), "state_max_tokens": self.judge.state_max,
                "instruction_cap": cap, "instructions_over_cap": over}

    def _warn_long_instructions(self, request: dict):
        """Один раз на инструкцию предупреждаем, что она не помещается в лимит токенов модели."""
        compile_fn = getattr(self.judge, "compile", None)
        text = getattr(self.judge, "text", None)
        if compile_fn is None or text is None:
            return
        try:
            _, candidates, _ = compile_fn(request)
            cap = self.judge.config.instruction_max_tokens
            for c in candidates:
                key = c.instruction
                if key in self._warned or len(self._warned) > 500:
                    continue
                self._warned.add(key)
                if text.count(key) > cap:
                    log.warning("Инструкция вопроса %s длиннее %d токенов и будет обрезана: %.80s…", c.question_id, cap, key)
        except Exception:  # проверка вспомогательная и не должна ломать запрос
            pass


def make_handler(service: Service):
    """Создаёт HTTP-обработчик, связанный с экземпляром сервиса оценки."""
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        # заголовки и тело — одним пакетом, без Nagle: иначе каждый ответ стоит лишние ~40 мс (delayed ACK клиента)
        wbufsize = -1
        disable_nagle_algorithm = True

        def _send(self, code: int, payload, content_type="application/json; charset=utf-8"):
            body = payload if isinstance(payload, bytes) else json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.path == "/":
                self._send(200, b"ok", "text/plain; charset=utf-8")
            elif self.path == "/status":
                self._send(200, service.status())
            else:
                self._send(404, {"error": {"type": "not_found", "message": self.path}})

        def do_POST(self):
            try:
                length = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                priority = self.headers.get("X-Priority", "high").lower()
                if self.path == "/judge":
                    response = service.run(body, priority, self.headers.get("X-Request-Key"))
                    self._send(204, b"", "text/plain; charset=utf-8") if response is None else self._send(200, response)
                elif self.path == "/judge-batch":
                    response = service.run_batch(body, priority)
                    self._send(204, b"", "text/plain; charset=utf-8") if response is None else self._send(200, response)
                elif self.path == "/promote":
                    request_key = body.get("request_key") if isinstance(body, dict) else None
                    if not isinstance(request_key, str) or not request_key:
                        self._send(400, {"error": {"type": "invalid_request", "message": "request_key обязателен"}})
                    else:
                        self._send(200, service.promote(request_key))
                elif self.path == "/check":
                    self._send(200, service.check(body))
                else:
                    self._send(404, {"error": {"type": "not_found", "message": self.path}})
            except json.JSONDecodeError as error:
                self._send(400, {"error": {"type": "invalid_json", "message": str(error)}})
            except Exception as error:  # noqa: BLE001
                payload = getattr(error, "payload", None)
                if callable(payload):                       # frida_decisions.RequestError
                    self._send(getattr(error, "status", 400), payload())
                else:
                    log.exception("Ошибка модели")
                    self._send(500, {"error": {"type": "internal", "message": str(error)}})

        def log_message(self, fmt, *args):
            log.debug("%s - %s", self.address_string(), fmt % args)

    return Handler


class FakeJudge:
    """Возвращает фиксированные нейтральные оценки для проверки HTTP-связи."""

    backend = "fake"
    state_max = 512

    def __call__(self, request):
        answers = {}
        for question_id, question in request.get("questions", {}).items():
            question_type = question.get("type")
            if question_type == "noul":
                answers[question_id] = {"type": "noul", "noul": 0.5}
            elif question_type == "score":
                answers[question_id] = {"type": "score", "score": 2.0}
            elif question_type == "ranking":
                criteria = question.get("criteria", {})
                ids = list(criteria)
                probability = 1.0 / len(ids) if ids else 0.0
                answers[question_id] = {
                    "type": "ranking",
                    "probabilities": {key: probability for key in ids},
                }
        return {
            "model": "FRIDA-Decisions (fake)",
            "answers": answers,
            "margins": {},
            "usage": {"backend": self.backend, "milliseconds": 0.0, "state_truncated": False},
        }

    def judge_batch(self, requests):
        return [self(request) for request in requests]

    def check(self, request):
        return {"tokens": {}, "state_max_tokens": self.state_max,
                "instruction_cap": 0, "instructions_over_cap": []}


def load_judge(args):
    """Загружает выбранный backend FRIDA или тестовую заглушку."""
    if args.backend == "fake":
        return FakeJudge()
    if args.backend == "heuristic":
        log.warning("=" * 70)
        log.warning("ВНИМАНИЕ: режим heuristic — это НЕ FRIDA-Decisions, оценки не имеют отношения к модели.")
        log.warning("=" * 70)
        from heuristic_backend import HeuristicJudge
        return HeuristicJudge()
    if args.backend == "onnx":
        from frida_decisions import OnnxJudge
        return OnnxJudge.from_pretrained(args.model, state_max=args.state_max, threads=args.threads)
    from frida_decisions import Judge
    return Judge.from_pretrained(args.model, device=args.device, state_max=args.state_max)


def main(argv=None):
    """Разбирает параметры процесса, загружает backend и запускает HTTP-сервер."""
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=9100)
    parser.add_argument("--backend", choices=("torch", "onnx", "heuristic", "fake"), default="torch")
    parser.add_argument("--model", default="ai-forever/FRIDA-Decisions", help="репозиторий Hugging Face или локальная папка")
    parser.add_argument("--device", default=None, help="torch: cuda | cpu (по умолчанию cuda, если есть)")
    parser.add_argument("--threads", type=int, default=None, help="onnx: число потоков CPU")
    parser.add_argument("--state-max", type=int, default=512, help="токенов текста запроса (обучено до 512)")
    args = parser.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")

    log.info("Загрузка модели %s (%s)…", args.model, args.backend)
    judge = load_judge(args)
    started = time.perf_counter()
    judge(WARMUP)
    log.info("Прогрев: %.0f мс", (time.perf_counter() - started) * 1000)
    service = Service(judge, args.backend, args.model)
    server = ThreadingHTTPServer((args.host, args.port), make_handler(service))
    log.info("FRIDA-Decisions слушает http://%s:%d", args.host, args.port)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.exit(main())
