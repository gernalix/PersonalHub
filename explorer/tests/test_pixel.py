import unittest
from unittest.mock import AsyncMock

import httpx
from starlette.responses import PlainTextResponse
from starlette.testclient import TestClient

from explorer.pixel import PixelGate


class PixelTests(unittest.TestCase):
    def setUp(self):
        self.lookup = AsyncMock(return_value="pinned")
        self.client = TestClient(PixelGate(PlainTextResponse("ok"),"pinned","host.ts.net:8443",self.lookup))
        self.headers = {"x-forwarded-for":"100.64.1.2","x-forwarded-host":"host.ts.net:8443","x-forwarded-proto":"https"}

    def test_device_identity(self):
        self.assertEqual(self.client.get("/",headers=self.headers).status_code,200)
        self.lookup.return_value="other"
        self.assertEqual(self.client.get("/",headers=self.headers).status_code,403)
        self.lookup.side_effect=httpx.ConnectError("unavailable")
        self.assertEqual(self.client.get("/",headers=self.headers).status_code,403)

    def test_proxy_boundary(self):
        for change in ({"x-forwarded-for":"192.168.1.1"}, {"x-forwarded-for":"100.64.1.2, 100.64.1.3"},
                       {"x-forwarded-proto":"http"}, {"x-forwarded-host":"wrong"}, {"tailscale-funnel-request":"?1"}):
            self.assertEqual(self.client.get("/",headers=self.headers | change).status_code,403)
        self.lookup.assert_not_called()
