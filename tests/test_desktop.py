"""Protocol guards using synthetic frames and placeholder callbacks only."""
import asyncio
import httpx
import struct
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ecom-computer"))
from desktop import Desk, allowed, callback_result, protect, SELLER
from rfb import KioskInput
from isolation import environment, sandbox_enabled
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch


class DesktopTest(unittest.TestCase):
    @patch.dict("os.environ", {"COMPUTER_KEY": "private", "DISPLAY": ":99", "CHROMIUM_SANDBOX": "true"})
    def test_browser_environment(self):
        research = environment("/a")
        seller = environment("/b", ":81")
        for values in (research, seller):
            self.assertNotIn("COMPUTER_KEY", values)
        self.assertNotIn("DISPLAY", research)
        self.assertEqual("/b/.Xauthority", seller["XAUTHORITY"])
        self.assertNotEqual(research["XDG_CACHE_HOME"], seller["XDG_CACHE_HOME"])
        self.assertTrue(sandbox_enabled())
        with patch.dict("os.environ", {"CHROMIUM_SANDBOX": "tru"}), self.assertRaises(ValueError):
            sandbox_enabled()

    def test_mixed_browser_capacity(self):
        from isolation import saturated
        from types import SimpleNamespace
        research = {"a": SimpleNamespace(ref=SimpleNamespace(tenant="one"))}
        desks = {"b": SimpleNamespace(job={"tenant":"two"})}
        self.assertEqual([], saturated(research, desks))
        desks["c"] = SimpleNamespace(job={"tenant":"one"})
        self.assertEqual(["one"], saturated(research, desks))
        del research["a"]
        self.assertEqual([], saturated(research, desks))

    def gate(self, viewer=False):
        gate = KioskInput(viewer)
        self.assertEqual(b"", gate.feed(b"RFB 003."))
        self.assertEqual(b"RFB 003.008\n\x01\x00", gate.feed(b"008\n\x01\x00"))
        return gate

    def test_viewer_cannot_send_keyboard_or_pointer_even_in_mixed_frames(self):
        viewer = self.gate(True)
        key = struct.pack(">BBHI", 4, 1, 0, 97)
        mouse = struct.pack(">BBHH", 5, 1, 12, 43)
        draw = struct.pack(">BBHHHH", 3, 0, 0, 0, 1024, 720)
        self.assertEqual(b"", viewer.feed(key[:5]))
        self.assertEqual(draw, viewer.feed(key[5:] + mouse + draw))
        self.assertEqual(key + mouse, self.gate().feed(key + mouse))

    def test_clipboard_shortcuts_and_remote_extensions_unavailable(self):
        gate = self.gate()
        for keysym in (0xffe3, 0xffe9, 0xffc9, 0xffeb):
            self.assertEqual(b"", gate.feed(struct.pack(">BBHI", 4, 1, 0, keysym)))
        self.assertEqual(b"", gate.feed(struct.pack(">BBHH", 5, 4, 100, 10)))
        self.assertEqual(struct.pack(">BBHii", 2, 0, 2, 7, 0), gate.feed(struct.pack(">BBHiii", 2, 0, 3, 7, -258, -308)))
        for byte in (6, 255, 251):
            with self.assertRaises(ValueError):
                self.gate().feed(bytes([byte]))

    def test_registered_callback_is_exact_single_and_bound_to_state(self):
        url = "https://merchant.example/return"
        def read(query):
            return callback_result(url + "?" + query, url, "one")
        self.assertEqual(("ready", "fake-code"), read("code=fake-code&state=one"))
        for query in ("code=x", "state=two&code=x", "state=one&error=denied", "state=one&code=x&code=y",
                      "state=one&state=two&code=x", "code=x&state=one#other"):
            self.assertEqual(("invalid", None), read(query))
        self.assertEqual(("denied", None), read("state=one&error=access_denied&error_description=private"))
        for reason, event in (("temporarily_unavailable", "unavailable"), ("server_error", "unavailable"),
                              ("unauthorized_client", "configuration"), ("invalid_scope", "configuration"),
                              ("unsupported_response_type", "configuration")):
            self.assertEqual((event, None), read(f"state=one&error={reason}&error_description=private"))
            for invalid in (f"state=two&error={reason}", f"state=one&error={reason}&code=x",
                            f"state=one&error={reason}&error={reason}"):
                self.assertEqual(("invalid", None), read(invalid))
        self.assertEqual(("invalid", None), read("state=two&error=access_denied"))
        self.assertEqual(("invalid", None), read("state=one&error=access_denied&code=fake-code"))
        self.assertEqual(("invalid", None), callback_result(url + "?state=one&code=x", url, "one", "POST"))
        self.assertIsNone(callback_result(url + "/other?state=one&code=x", url, "one"))
        self.assertTrue(allowed("services.us.tiktokshop.com", SELLER))
        self.assertFalse(allowed("tiktokshop.com.example", SELLER))
        self.assertFalse(allowed("faketiktokshop.com", SELLER))


class SellerNavigationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.handlers = {}
        self.job = {"url": "https://services.tiktokshop.com/open/authorize",
                    "callback": "https://merchant.invalid/return", "nonce": "one", "demo": False}
        self.result = asyncio.get_running_loop().create_future()
        self.cdp = Mock()
        self.cdp.send = AsyncMock(return_value={"frameTree": {"frame": {"id": "top"}}})
        self.page = Mock()
        self.page.context.new_cdp_session = AsyncMock(return_value=self.cdp)
        self.page.goto = AsyncMock()
        self.page.on = self.cdp.on = self.handlers.__setitem__

    async def request(self, url, resource="Document", frame="top"):
        await self.handlers["Fetch.requestPaused"]({
            "request": {"url": url, "method": "GET"}, "requestId": "test",
            "frameId": frame, "resourceType": resource})
        return self.cdp.send.await_args.args[0]

    async def test_unapproved_top_level_redirect_is_terminal_without_leaking_url(self):
        await protect(self.page, self.job, self.result)
        self.assertEqual("Fetch.continueRequest", await self.request(self.job["url"]))
        url = "https://unapproved.invalid/login?code=private"
        self.assertEqual("Fetch.failRequest", await self.request(url, "Image"))
        self.assertEqual("Fetch.failRequest", await self.request(url, frame="child"))
        self.assertFalse(self.result.done())
        self.assertEqual("Fetch.failRequest", await self.request(url))
        self.assertEqual(("unsupported", None), self.result.result())
        self.assertEqual("Fetch.failRequest", await self.request(self.job["callback"] + "?state=one&code=late"))
        self.assertEqual(("unsupported", None), self.result.result())

    async def test_html_challenge_and_asset_errors_stay_manual(self):
        await protect(self.page, self.job, self.result)
        response = SimpleNamespace(status=403, request=SimpleNamespace(resource_type="document"),
                                   frame=self.page.main_frame, headers={"content-type": "text/html"})
        notify = self.handlers["response"]
        notify(response)
        response.headers = {"content-type": "application/json; charset=utf-8"}
        response.request.resource_type = "fetch"
        notify(response)
        response.request.resource_type = "document"
        response.frame = object()
        notify(response)
        self.assertFalse(self.result.done())
        response.frame = self.page.main_frame
        response.status = 503
        notify(response)
        self.assertEqual(("unavailable", None), self.result.result())

    async def test_access_restrictions_and_throttling_do_not_cancel_html_challenges(self):
        for status, reason in ((403, "restricted"), (451, "restricted"), (429, "throttled")):
            result = asyncio.get_running_loop().create_future()
            await protect(self.page, self.job, result)
            response = SimpleNamespace(status=status, request=SimpleNamespace(resource_type="document"),
                                       frame=self.page.main_frame, headers={"content-type": "text/html"})
            notify = self.handlers["response"]
            notify(response)
            self.assertFalse(result.done())
            response.headers = {"content-type": "application/problem+json; charset=utf-8"}
            notify(response)
            self.assertEqual((reason, None), result.result())

    async def test_navigation_failure_is_reported_once_and_not_retried(self):
        self.page.goto.side_effect = TimeoutError("private")
        await protect(self.page, self.job, self.result)
        self.page.goto.assert_awaited_once()
        self.assertEqual(("unavailable", None), self.result.result())


class DesktopRecoveryTest(unittest.IsolatedAsyncioTestCase):
    def error(self, status):
        req = httpx.Request("POST", "https://mock.invalid/")
        return httpx.HTTPStatusError("test", request=req, response=httpx.Response(status, request=req))

    @patch("desktop.asyncio.sleep", new_callable=AsyncMock)
    async def test_short_outage_closes_streams_and_requires_new_authorization(self, sleep):
        desk = Desk(None, {}, 81)
        desk.permission = "CONTROL"
        desk.manual.set()
        running = asyncio.create_task(asyncio.Event().wait())
        desk.streams.add(running)
        desk.send = AsyncMock(side_effect=[self.error(503), httpx.ReadTimeout("test"), {"state": "SUSPENDED"}])
        self.assertEqual("SUSPENDED", await desk.scope())
        self.assertTrue(running.cancelled())
        self.assertFalse(desk.manual.is_set())
        self.assertIsNone(desk.permission)
        self.assertEqual(["scope", "recover", "recover"], [entry.args[0] for entry in desk.send.await_args_list])

    @patch("desktop.asyncio.sleep", new_callable=AsyncMock)
    async def test_only_waiting_page_may_be_viewed_after_server_revalidation(self, sleep):
        desk = Desk(None, {}, 81)
        desk.send = AsyncMock(side_effect=[httpx.ConnectError("test"), {"state": "WAITING"}])
        self.assertEqual("WAITING", await desk.scope())
        self.assertEqual("VIEW", desk.permission)
        self.assertFalse(desk.manual.is_set())

    @patch("desktop.asyncio.sleep", new_callable=AsyncMock)
    async def test_revocation_and_persistent_outage_never_restore_control(self, sleep):
        desk = Desk(None, {}, 81)
        for status in (403, 404, 409):
            desk.permission = "CONTROL"
            desk.manual.set()
            desk.send = AsyncMock(side_effect=self.error(status))
            with self.assertRaises(httpx.HTTPStatusError):
                await desk.scope()
            desk.send.assert_awaited_once_with("scope")
            self.assertIsNone(desk.permission)
            self.assertFalse(desk.manual.is_set())
        desk.send = AsyncMock(side_effect=self.error(503))
        with self.assertRaises(RuntimeError):
            await desk.scope()
        self.assertEqual(5, desk.send.await_count)
        self.assertIsNone(desk.permission)


if __name__ == "__main__":
    unittest.main()
