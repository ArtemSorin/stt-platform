"""Тесты сервера без модели: подменяем Judge фиктивным. Запуск:  python -m unittest judge/test_frida_server.py"""
import json
import os
import sys
import threading
import time
import unittest
import urllib.error
import urllib.request
from argparse import Namespace
from http.server import ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(__file__))
import frida_server as fs  # noqa: E402

try:
    from frida_decisions import RequestError, parse_request
except ImportError:  # пакет не установлен — проверки формата пропускаются
    RequestError = parse_request = None


class FakeJudge:
    backend = "fake"
    state_max = 512

    def __init__(self, delay=0.0):
        self.delay, self.calls = delay, []

    def __call__(self, request):
        if parse_request:
            parse_request(request)  # настоящая проверка формата запроса, как у модели
        self.calls.append(request)
        time.sleep(self.delay)
        return {"model": "FRIDA-Decisions", "answers": {}, "usage": {"milliseconds": 1.0}}

    def judge_batch(self, requests):
        return [self(r) for r in requests]


def serve(judge):
    service = fs.Service(judge, "fake", "fake")
    server = ThreadingHTTPServer(("127.0.0.1", 0), fs.make_handler(service))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, service, f"http://127.0.0.1:{server.server_address[1]}"


def close_server(server):
    """Останавливает HTTP-поток и освобождает сокет тестового сервера."""
    server.shutdown()
    server.server_close()


def post(url, body, headers=None):
    req = urllib.request.Request(url, json.dumps(body).encode("utf-8"), {"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            payload = r.read()
            return r.status, json.loads(payload) if payload else None
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read())


REQUEST = {"state": "текст", "questions": {"q": {"type": "noul", "instructions": "Это тест?"}}}


class ServerTest(unittest.TestCase):
    def test_fake_backend_works_without_optional_model_package(self):
        judge = fs.load_judge(Namespace(backend="fake"))
        response = judge(REQUEST)
        self.assertEqual(judge.backend, "fake")
        self.assertEqual(response["answers"]["q"], {"type": "noul", "noul": 0.5})

    def test_judge_status_and_health(self):
        server, service, url = serve(FakeJudge())
        try:
            self.assertEqual(post(url + "/judge", REQUEST)[0], 200)
            with urllib.request.urlopen(url + "/") as r:
                self.assertEqual(r.read(), b"ok")
            with urllib.request.urlopen(url + "/status") as r:
                status = json.loads(r.read())
            self.assertEqual(status["requests"], 1)
            self.assertEqual(status["backend"], "fake")
        finally:
            close_server(server)

    def test_bad_json_is_400_and_unknown_path_404(self):
        server, _, url = serve(FakeJudge())
        try:
            req = urllib.request.Request(url + "/judge", "{не json".encode("utf-8"), {"Content-Type": "application/json"})
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(req)
            self.assertEqual(ctx.exception.code, 400)
            self.assertEqual(post(url + "/nowhere", REQUEST)[0], 404)
        finally:
            close_server(server)

    @unittest.skipUnless(parse_request, "frida_decisions не установлен")
    def test_invalid_request_is_reported_as_400_with_field(self):
        server, _, url = serve(FakeJudge())
        try:
            status, body = post(url + "/judge", {"state": "x", "questions": {"q": {"type": "score", "instructions": "?"}}})
            self.assertEqual(status, 400)
            self.assertEqual(body["error"]["field"], "questions.q.criteria")
        finally:
            close_server(server)

    def test_high_priority_overtakes_queued_low_priority(self):
        judge = FakeJudge(delay=0.15)
        server, _, url = serve(judge)
        order = []

        def call(name, priority):
            req = dict(REQUEST, state=name)
            post(url + "/judge", req, {"X-Priority": priority})
            order.append(name)

        try:
            first = threading.Thread(target=call, args=("busy", "low"))
            first.start()
            time.sleep(0.05)                       # модель занята первым запросом
            low = threading.Thread(target=call, args=("low", "low"))
            low.start()
            time.sleep(0.03)
            high = threading.Thread(target=call, args=("high", "high"))
            high.start()
            for t in (first, low, high):
                t.join()
            self.assertEqual(order, ["busy", "high", "low"])
        finally:
            close_server(server)

    def test_decision_cancels_waiting_preview_and_runs_before_background_score(self):
        judge = FakeJudge(delay=0.01)
        server, service, url = serve(judge)
        results = {}

        def call(name, priority):
            req = dict(REQUEST, state=name)
            results[name] = post(url + "/judge", req, {"X-Priority": priority})[0]

        def queued(count):
            deadline = time.monotonic() + 2
            while time.monotonic() < deadline:
                with service.gate._cond:
                    if sum(ticket.priority == "preview" for ticket in service.gate._queue) >= count:
                        return True
                time.sleep(0.005)
            return False

        try:
            # Занимаем модель контролируемым длинным первым расчётом.
            judge.delay = 0.18
            score = threading.Thread(target=call, args=("busy", "score"))
            score.start()
            deadline = time.monotonic() + 2
            while not judge.calls and time.monotonic() < deadline:
                time.sleep(0.005)

            preview = threading.Thread(target=call, args=("stale-preview", "preview"))
            preview.start()
            self.assertTrue(queued(1), "подсказка должна ждать занятый слот")
            decision = threading.Thread(target=call, args=("next-question", "decision"))
            decision.start()
            for worker in (score, preview, decision):
                worker.join(3)
                self.assertFalse(worker.is_alive(), "HTTP-запрос не завершился")

            self.assertEqual(results["stale-preview"], 204)
            self.assertEqual(results["next-question"], 200)
            self.assertEqual([request["state"] for request in judge.calls], ["busy", "next-question"])
            status = service.status()
            self.assertEqual(status["cancelled_previews"], 1)
            self.assertEqual(status["errors"], 0, "снятая подсказка не считается сбоем модели")
            self.assertIsNotNone(status["queue_wait_avg_ms"])
        finally:
            close_server(server)

    def test_final_score_cancels_waiting_preview_instead_of_waiting_for_it(self):
        judge = FakeJudge(delay=0.18)
        server, service, url = serve(judge)
        results = {}

        def call(name, priority):
            req = dict(REQUEST, state=name)
            results[name] = post(url + "/judge", req, {"X-Priority": priority})[0]

        try:
            busy = threading.Thread(target=call, args=("busy", "decision"))
            busy.start()
            deadline = time.monotonic() + 2
            while not judge.calls and time.monotonic() < deadline:
                time.sleep(0.005)

            preview = threading.Thread(target=call, args=("stale-preview", "preview"))
            preview.start()
            deadline = time.monotonic() + 2
            while time.monotonic() < deadline:
                with service.gate._cond:
                    if any(ticket.priority == "preview" for ticket in service.gate._queue):
                        break
                time.sleep(0.005)

            report = threading.Thread(target=call, args=("final-report", "score"))
            report.start()
            for worker in (busy, preview, report):
                worker.join(3)
                self.assertFalse(worker.is_alive(), "HTTP-запрос не завершился")

            self.assertEqual(results["stale-preview"], 204)
            self.assertEqual(results["final-report"], 200)
            self.assertEqual([request["state"] for request in judge.calls], ["busy", "final-report"])
            self.assertEqual(service.status()["errors"], 0)
        finally:
            close_server(server)

    def test_new_preview_cancels_an_older_waiting_preview(self):
        gate = fs.PriorityGate()
        gate.acquire("score", "busy")
        results = {}

        def acquire(name):
            results[name] = gate.acquire("preview", name)
            if results[name]:
                gate.release()

        old = threading.Thread(target=acquire, args=("old",))
        old.start()
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            with gate._cond:
                if gate._queue:
                    break
            time.sleep(0.005)
        new = threading.Thread(target=acquire, args=("new",))
        new.start()
        old.join(2)
        self.assertFalse(old.is_alive())
        self.assertFalse(results["old"])
        gate.release()
        new.join(2)
        self.assertFalse(new.is_alive())
        self.assertTrue(results["new"])


class GateTest(unittest.TestCase):
    def test_low_waits_for_waiting_high(self):
        gate = fs.PriorityGate()
        gate.acquire(True)
        events = []

        def worker(name, high):
            gate.acquire(high)
            events.append(name)
            gate.release()

        low = threading.Thread(target=worker, args=("low", False))
        low.start()
        time.sleep(0.05)
        high = threading.Thread(target=worker, args=("high", True))
        high.start()
        time.sleep(0.05)
        gate.release()
        low.join()
        high.join()
        self.assertEqual(events, ["high", "low"])

    def test_matching_preview_can_be_promoted_ahead_of_a_waiting_final_score(self):
        gate = fs.PriorityGate()
        gate.acquire("score", "busy")
        order = []

        def worker(name, priority):
            acquired = gate.acquire(priority, name)
            order.append((name, acquired))
            if acquired:
                gate.release()

        report = threading.Thread(target=worker, args=("report", "score"))
        report.start()
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            with gate._cond:
                if gate._queue:
                    break
            time.sleep(0.005)
        preview = threading.Thread(target=worker, args=("same", "preview"))
        preview.start()
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            with gate._cond:
                if len(gate._queue) == 2:
                    break
            time.sleep(0.005)
        try:
            self.assertEqual(len(gate._queue), 2)
            self.assertEqual(gate.promote("same"), "queued")
        finally:
            gate.release()
        preview.join(2)
        report.join(2)
        self.assertFalse(preview.is_alive())
        self.assertFalse(report.is_alive())
        self.assertEqual(order, [("same", True), ("report", True)])


if __name__ == "__main__":
    unittest.main()
