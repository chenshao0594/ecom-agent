"""Isolated, deterministic seller API fixture. No seller credentials or external calls."""
import hashlib
import hmac
import json
import os
import time
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit
from uuid import uuid4
from zoneinfo import ZoneInfo

SECRET = os.getenv("TIKTOK_DEMO_SECRET", "")
SHOPS = "/authorization/202309/shops"
ORDERS = "/order/202309/orders/search"
PRODUCTS = "/product/202309/products/search"
INVENTORY = "/product/202309/inventory/search"
PRODUCT_ROWS = [
    ("7001", "8101", "TR-080", [("W1", 240, 12), ("W2", 16, 0)]),
    ("7002", "8102", "TR-112", [("W1", 30, 4)]),
    ("7003", "8103", "TR-126", [("W2", 0, 0)]),
]


def sign(text):
    return hmac.new(SECRET.encode(), text.encode(), hashlib.sha256).hexdigest()


def page(rows, query):
    size = min(100, max(1, int(query["page_size"])))
    start = int(query.get("page_token", "p0").removeprefix("p"))
    end = start + size
    return rows[start:end], ("p" + str(end)) if end < len(rows) else ""


class Partner(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, status, data=None, code=0):
        payload = json.dumps({"code": code, "data": data or {}, "request_id": "demo-" + uuid4().hex}).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        if self.path == "/health":
            return self.reply(200)
        self.serve()

    def do_POST(self):
        self.serve()

    def serve(self):
        url = urlsplit(self.path)
        if (self.command, url.path) not in {("GET", SHOPS), ("POST", ORDERS), ("POST", PRODUCTS), ("POST", INVENTORY)}:
            return self.reply(404, code=404)
        try:
            length = int(self.headers.get("Content-Length", 0))
            if length > 10000 or length < 0:
                return self.reply(400, code=400)
            raw = self.rfile.read(length).decode()
            q = {k: v[0] for k, v in parse_qs(url.query).items()}
            signature = q.pop("sign")
            body = json.loads(raw) if raw else {}
            remote, market, token_sig = self.headers["x-tts-access-token"].split(".")
            expected = sign(SECRET + url.path + "".join(k + q[k] for k in sorted(q)) + raw + SECRET)
            if not SECRET or q["app_key"] != "demo-app" or abs(time.time() - int(q["timestamp"])) > 300:
                return self.reply(403, code=403)
            if not hmac.compare_digest(expected, signature) or not hmac.compare_digest(sign(remote+"."+market), token_sig):
                return self.reply(403, code=403)
            cipher = "demo-" + remote
            if url.path == SHOPS:
                return self.reply(200, {"shops": [{"cipher": cipher, "id": remote, "region": market, "name": "TikTok Shop 合成店铺"}]})
            if q.get("shop_cipher") != cipher:
                return self.reply(403, code=403)
            yesterday = datetime.now(ZoneInfo("America/Los_Angeles")).date() - timedelta(days=1)
            moment = int(datetime.combine(yesterday, datetime.min.time(), timezone.utc).timestamp()) + 20 * 3600
            if url.path == ORDERS:
                rows = [{"id": "T"+yesterday.strftime("%Y%m%d")+str(i), "status": status, "create_time": moment+i,
                         "update_time": moment+i+1, "payment": {"currency": "USD", "total_amount": amount},
                         "line_items": [{"id": str(3100+i), "sku_id": str(8100+i), "seller_sku": PRODUCT_ROWS[i-1][2],
                                         "product_id": str(7000+i), "sale_price": amount}]}
                        for i, (status, amount) in enumerate([("COMPLETED", "32.00"), ("DELIVERED", "25.00"), ("CANCELLED", "0.00")], 1)]
                rows = [o for o in rows if body["update_time_ge"] <= o["update_time"] < body["update_time_lt"]]
                part, token = page(rows, q)
                return self.reply(200, {"orders": part, "total_count": len(rows), "next_page_token": token})
            if url.path == PRODUCTS:
                rows = [{"id": p[0]} for p in PRODUCT_ROWS if body["create_time_ge"] <= moment-86400 <= body["create_time_le"]]
                part, token = page(rows, q)
                return self.reply(200, {"products": part, "total_count": len(rows), "next_page_token": token})
            rows = [{"product_id": p, "skus": [{"id": sku, "seller_sku": name,
                    "warehouse_inventory": [{"warehouse_id": w, "available_quantity": a, "committed_quantity": c} for w,a,c in stock]}]}
                    for p,sku,name,stock in PRODUCT_ROWS if p in body["product_ids"]]
            self.reply(200, {"inventory": rows})
        except (ValueError, TypeError, KeyError, AttributeError):
            self.reply(400, code=400)


if __name__ == "__main__":
    ThreadingHTTPServer((os.getenv("DEMO_LISTEN", "0.0.0.0"), int(os.getenv("DEMO_PORT", "8090"))), Partner).serve_forever()
