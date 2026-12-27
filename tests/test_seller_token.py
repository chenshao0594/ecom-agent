"""Verify host-side credential rotation with a synthetic authorization response."""
import json
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "infra"))
from tiktok_token import refresh


class SellerTokenTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name) / "us.json"
        self.path.write_text(json.dumps(dict(shopId="shop", appKey="test", appSecret="test",
                                             accessToken="old", refreshToken="refresh-old")))
        self.path.chmod(0o640)

    @patch("tiktok_token.fetch_token")
    def test_replaces_once_and_preserves_file_access(self, fetch):
        fetch.return_value = dict(access_token="updated", refresh_token="refresh-new",
                                  access_token_expire_in=int(time.time()) + 86400)
        self.assertTrue(refresh(self.path))
        self.assertFalse(refresh(self.path))
        fetch.assert_called_once()
        saved = json.loads(self.path.read_text())
        self.assertEqual(("shop", "updated", "refresh-new"), (saved["shopId"], saved["accessToken"], saved["refreshToken"]))
        self.assertEqual(0o640, self.path.stat().st_mode & 0o777)

    @patch("tiktok_token.fetch_token", return_value={"access_token": "partial"})
    def test_incomplete_response_keeps_previous_credentials(self, _):
        before = self.path.read_bytes()
        with self.assertRaises(ValueError):
            refresh(self.path)
        self.assertEqual(before, self.path.read_bytes())


if __name__ == "__main__":
    unittest.main()
