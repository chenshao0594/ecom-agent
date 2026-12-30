"""Private operations fixture. Exercise its actual HTTP handler against a disposable directory."""
import importlib.util
import json
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
from http.server import ThreadingHTTPServer
from pathlib import Path
from uuid import uuid4

SOURCE = Path(__file__).resolve().parents[1] / "infra/ops-demo/receiver.py"


class OpsDemoTest(unittest.TestCase):
    def setUp(self):
        spec = importlib.util.spec_from_file_location("ops_demo", SOURCE)
        self.receiver = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.receiver)
        self.receiver.KEY = "local-test-key"
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.receiver.ROOT = Path(temp.name)
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), self.receiver.Receiver)
        self.addCleanup(self.server.server_close)
        worker = threading.Thread(target=self.server.serve_forever, args=(0.02,), daemon=True)
        worker.start()
        self.addCleanup(self.server.shutdown)

    def send(self, method, path, data=None, **extra):
        headers = {"Authorization": "Bearer local-test-key", **extra}
        client = HTTPConnection(*self.server.server_address, timeout=4)
        try:
            client.request(method, path, body=data, headers=headers)
            response = client.getresponse()
            return response.status, response.read()
        finally:
            client.close()

    def test_first_writer_wins_and_download_stays_authorized(self):
        path = "/originals/" + "3" * 64
        headers = {"If-None-Match": "*", "x-ms-blob-type": "BlockBlob"}
        self.assertEqual(self.send("PUT", path, b"bad")[0], 400)
        self.assertEqual(self.send("GET", path)[0], 404)
        bodies = [b"first", b"second"]
        with ThreadPoolExecutor(max_workers=2) as pool:
            codes = list(pool.map(lambda body: self.send("PUT", path, body, **headers)[0], bodies))
        self.assertCountEqual(codes, [201, 412])
        self.assertEqual(self.send("GET", path), (200, bodies[codes.index(201)]))
        self.assertEqual(self.send("GET", path, Authorization="")[0], 403)
        self.assertEqual(self.send("GET", "/originals/invalid")[0], 404)

    def test_replayed_event_must_match_and_rejects_extra_fields(self):
        event = {"id": str(uuid4()), "tenant": "example", "category": "METER", "revision": 1, "amount": 1}
        headers = {"Idempotency-Key": event["id"]}

        def deliver(data):
            return self.send("POST", "/alerts", json.dumps(data).encode(), **headers)[0]

        self.assertEqual(deliver({**event, "note": "not in the delivery contract"}), 400)
        self.assertEqual(deliver({**event, "id": str(uuid4())}), 400)
        self.assertEqual(deliver(event), 202)
        self.assertEqual(deliver(event), 202)
        self.assertEqual(deliver({**event, "amount": 2}), 409)
        self.assertEqual(len(list(self.receiver.ROOT.iterdir())), 1)
        headers["Idempotency-Key"] = str(uuid4())
        escalation = {**event, "id": headers["Idempotency-Key"], "revision": 2, "escalated": True}
        self.assertEqual(deliver({**escalation, "assignee": "private"}), 400)
        self.assertEqual(deliver({**escalation, "escalated": "true"}), 400)
        self.assertEqual(deliver({**escalation, "amount": 0}), 400)
        self.assertEqual(deliver(escalation), 202)
        self.assertEqual(deliver(escalation), 202)
