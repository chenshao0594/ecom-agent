import json
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "infra"))
from desktops import generate


class DesktopsTest(unittest.TestCase):
    def test_keys_are_private_independent_and_stable_after_reordering(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            path = generate(root, ["voyage", "forest"])
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            first = path.read_bytes()
            generate(root, ["FOREST", "voyage"])
            self.assertEqual(first, path.read_bytes())
            services = json.loads(first)["services"]
            a, b = [s for k, s in services.items() if k.startswith("seller-private-")]
            self.assertNotEqual(a["environment"]["SELLER_DESKTOP_KEY"], b["environment"]["SELLER_DESKTOP_KEY"])
            self.assertFalse(set(a["networks"]) & set(b["networks"]))
            self.assertEqual(set(services["server"]["networks"]), {a["networks"][0], b["networks"][0]})
            for names in ([], ["same", "Same"], ["a:b"], ["a/../b"], ["a" * 65]):
                with self.assertRaises(ValueError):
                    generate(root, names)
            self.assertEqual(first, path.read_bytes())
