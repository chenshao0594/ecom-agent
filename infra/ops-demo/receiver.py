"""Private Compose fixture for conditional blob writes and idempotent webhook delivery."""
import hmac
import json
import os
import re
import tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

LOCAL = os.environ.get("OPS_LOCAL_DEMO") == "true"
ROOT = Path(os.environ.get("OPS_STATE_DIR", "/state"))
KEY = os.environ.get("OPS_DEMO_SECRET", "")


def persist(path, data):
    with tempfile.NamedTemporaryFile(dir=ROOT) as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
        try:
            os.link(f.name, path)
        except FileExistsError:
            return False
    return True


class Receiver(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, code, data=b""):
        self.send_response(code)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def authorized(self):
        return KEY and hmac.compare_digest("Bearer " + KEY, self.headers.get("Authorization", ""))

    def body(self, limit):
        size = self.headers.get("Content-Length", "")
        if not re.fullmatch("[0-9]{1,7}", size) or not 0 < int(size) <= limit:
            return None
        self.connection.settimeout(8)
        data = self.rfile.read(int(size))
        return data if len(data) == int(size) else None

    def do_GET(self):
        if self.path == "/health":
            return self.reply(200)
        if not self.authorized():
            return self.reply(403)
        if not re.fullmatch("/originals/[a-f0-9]{64}", self.path):
            return self.reply(404)
        try:
            return self.reply(200, (ROOT / self.path.split("/")[-1]).read_bytes())
        except FileNotFoundError:
            return self.reply(404)

    def do_POST(self):
        if not self.authorized():
            return self.reply(403)
        if self.path != "/alerts":
            return self.reply(404)
        key = self.headers.get("Idempotency-Key", "")
        if not re.fullmatch(r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}", key):
            return self.reply(400)
        try:
            event = json.loads(self.body(2048) or b"")
        except (ValueError, UnicodeError):
            return self.reply(400)
        if not isinstance(event, dict) or set(event) - {"escalated"} != {"id", "tenant", "category", "revision", "amount"}:
            return self.reply(400)
        if ("escalated" in event and event["escalated"] is not True
                or "escalated" in event and event["amount"] == 0
                or event["id"] != key or not isinstance(event["tenant"], str)
                or not isinstance(event["category"], str)
                or type(event["revision"]) is not int or event["revision"] < 1
                or type(event["amount"]) is not int or event["amount"] < 0):
            return self.reply(400)
        path = ROOT / ("event-" + key)
        data = json.dumps(event, sort_keys=True).encode()
        if not persist(path, data) and path.read_bytes() != data:
            return self.reply(409)
        self.reply(202)

    def do_PUT(self):
        if not self.authorized():
            return self.reply(403)
        if not re.fullmatch("/originals/[a-f0-9]{64}", self.path):
            return self.reply(404)
        if self.headers.get("If-None-Match") != "*" or self.headers.get("x-ms-blob-type") != "BlockBlob":
            return self.reply(400)
        data = self.body(4 * 1024 * 1024)
        if not data:
            return self.reply(400)
        self.reply(201 if persist(ROOT / self.path.split("/")[-1], data) else 412)


if __name__ == "__main__":
    ROOT.mkdir(mode=0o700, parents=True, exist_ok=True)
    address = ("127.0.0.1", 18091) if LOCAL else ("0.0.0.0", 8091)
    ThreadingHTTPServer(address, Receiver).serve_forever()
