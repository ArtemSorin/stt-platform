import unittest

from aiohttp.test_utils import TestClient, TestServer

from server import create_app


class Fake:
    def __init__(self):
        self.open_handles = {}
        self.count = 0
        self.shutdown_called = False

    def open(self):
        self.count += 1
        self.open_handles[self.count] = [0, False]
        return self.count

    def close(self, handle):
        del self.open_handles[handle]

    def push(self, handle, pcm):
        self.open_handles[handle][0] += len(pcm)

    def finish(self, handle):
        if self.open_handles[handle][1]:
            raise AssertionError("Native finish repeated")
        self.open_handles[handle][1] = True

    def snapshot(self, handle):
        return {"processedSeconds": self.open_handles[handle][0] / 32000, "segments": []}

    def shutdown(self):
        assert not self.open_handles
        self.shutdown_called = True


class ContractTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.native = Fake()
        self.client = TestClient(TestServer(create_app(lambda: self.native, "test-secret", limit=2)))
        self.auth = {"Authorization": "Bearer test-secret"}
        await self.client.start_server()

    async def asyncTearDown(self):
        await self.client.close()
        self.assertTrue(self.native.shutdown_called)

    async def create(self):
        res = await self.client.post("/streams", json={"preset":"v3-streaming"}, headers=self.auth)
        self.assertEqual(res.status, 201)
        return "/streams/" + (await res.json())["id"]

    async def test_presets_auth_and_capacity(self):
        self.assertEqual((await self.client.get("/health")).status, 200)
        self.assertEqual((await self.client.get("/ready")).status, 401)
        self.assertEqual((await self.client.get("/ready", headers=self.auth)).status, 200)
        self.assertEqual((await self.client.post("/streams")).status, 401)
        self.assertEqual((await self.client.post("/streams", json={"preset":"v3-offline"}, headers=self.auth)).status, 400)
        first = await self.create()
        await self.create()
        self.assertEqual((await self.client.post("/streams", headers=self.auth)).status, 429)
        self.assertEqual((await self.client.delete(first, headers=self.auth)).status, 204)
        await self.create()

    async def test_streams_are_isolated_and_flush_is_terminal(self):
        first, second = await self.create(), await self.create()
        resp = await self.client.post(first + "/feed", headers=self.auth, data=b"\x00\x01" * 160)
        self.assertEqual(await resp.json(), {"processedSeconds": .01, "segments": []})
        for _ in range(2):
            resp = await self.client.post(first + "/flush", headers=self.auth)
            self.assertEqual((await resp.json())["processedSeconds"], .01)
        self.assertEqual((await self.client.post(first + "/feed", headers=self.auth)).status, 409)
        resp = await self.client.post(second + "/flush", headers=self.auth)
        self.assertEqual((await resp.json())["processedSeconds"], 0)
        self.assertEqual((await self.client.post(second + "/feed", headers=self.auth, data=b"\1")).status, 400)
        await self.client.delete(first, headers=self.auth)
        self.assertEqual((await self.client.post(first + "/flush", headers=self.auth)).status, 404)

    async def test_abandoned_stream_is_reaped(self):
        from unittest.mock import patch
        with patch("server.time", wraps=__import__("time")) as clock:
            clock.monotonic.return_value = 10
            first = await self.create()
            clock.monotonic.return_value = 131
            self.assertEqual((await self.client.post(first + "/flush", headers=self.auth)).status, 404)
            self.assertEqual(self.native.open_handles, {})

    def test_auth_required_by_default(self):
        with self.assertRaises(ValueError):
            create_app(lambda: self.native, None)
