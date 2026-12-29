"""Protocol guards using synthetic frames and placeholder callbacks only."""
import struct
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ecom-computer"))
from desktop import allowed, callback_code, SELLER
from rfb import KioskInput
from isolation import environment, sandbox_enabled
from unittest.mock import patch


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
            return callback_code(url + "?" + query, url, "one")
        self.assertEqual("fake-code", read("code=fake-code&state=one"))
        for query in ("code=x", "state=two&code=x", "state=one&error=denied", "state=one&code=x&code=y",
                      "state=one&state=two&code=x", "code=x&state=one#other"):
            self.assertEqual("", read(query))
        self.assertIsNone(callback_code(url + "/other?state=one&code=x", url, "one"))
        self.assertTrue(allowed("services.us.tiktokshop.com", SELLER))
        self.assertFalse(allowed("tiktokshop.com.example", SELLER))
        self.assertFalse(allowed("faketiktokshop.com", SELLER))


if __name__ == "__main__":
    unittest.main()
