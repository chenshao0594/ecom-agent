"""Isolated, deterministic seller API fixture. No seller credentials or external calls."""
import actions
import hashlib
import hmac
import json
import os
import re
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
        is_ads = url.path.startswith(actions.ADS)
        is_action = actions.supports(self.command, url.path)
        finance = self.command == "GET" and re.fullmatch(r"/finance/202501/orders/(T[0-9]{8}([123]))/statement_transactions", url.path)
        category = self.command == "GET" and re.fullmatch(r"/product/202309/categories/5001/(rules|attributes)", url.path)
        payments = self.command == "GET" and url.path == "/finance/202605/payments"
        statements = self.command == "GET" and url.path == "/finance/202309/statements"
        if not (is_ads or is_action or finance or category or statements or payments) and (self.command, url.path) not in {("GET", SHOPS), ("POST", ORDERS), ("POST", PRODUCTS), ("POST", INVENTORY)}:
            return self.reply(404, code=404)
        try:
            length = int(self.headers.get("Content-Length", 0))
            if length > 65536 or length < 0:
                return self.reply(400, code=400)
            raw = self.rfile.read(length).decode()
            q = {k: v[0] for k, v in parse_qs(url.query).items()}
            body = json.loads(raw) if raw else {}
            purchase = actions.PURCHASE.fullmatch(url.path)
            if purchase:
                scheme, token = self.headers.get("Authorization", "").split(" ",1)
                if scheme != "Bearer":
                    return self.reply(403,code=403)
            else:
                token = self.headers["Access-Token" if is_ads else "x-tts-access-token"]
            remote, market, token_sig = token.split(".")
            if not SECRET or not hmac.compare_digest(sign(remote+"."+market), token_sig):
                return self.reply(403, code=403)
            if purchase:
                if self.headers.get("X-ERP-Account") != remote:
                    return self.reply(403,code=403)
                if self.command=="POST" and (body["accountId"]!=remote or body["orderId"]!=purchase[1]
                        or self.headers.get("Idempotency-Key")!=body["operationId"]):
                    return self.reply(400,code=400)
                status,result = actions.seller(self.command, remote, url.path, body)
                return self.reply(status,{**result, "accountId":remote, "orderId":purchase[1]},code=0 if status==200 else status)
            if is_ads:
                status, result = actions.ads(self.command, remote, url.path, q, body)
                return self.reply(status, result, code=0 if status == 200 else status)
            signature = q.pop("sign")
            expected = sign(SECRET + url.path + "".join(k + q[k] for k in sorted(q)) + raw + SECRET)
            if not SECRET or q["app_key"] != "demo-app" or abs(time.time() - int(q["timestamp"])) > 300:
                return self.reply(403, code=403)
            if not hmac.compare_digest(expected, signature):
                return self.reply(403, code=403)
            cipher = "demo-" + remote
            if url.path == SHOPS:
                return self.reply(200, {"shops": [{"cipher": cipher, "id": remote, "region": market, "name": "TikTok Shop 合成店铺"}]})
            if q.get("shop_cipher") != cipher:
                return self.reply(403, code=403)
            if payments:
                if q["sort_field"] != "create_time" or q["sort_order"] != "ASC":
                    return self.reply(400, code=400)
                rows = [{"id":"P"+str(i),"create_time":int(q["create_time_ge"])+i,"status":status,
                         "amount":{"value":v,"currency":"USD"},
                         "settlement_amount":{"value":"45" if i==2 else v,"currency":"EUR" if i==2 else "USD"}}
                        for i,(v,status) in enumerate([("37.00","PAID"),("50.00","PAID"),("20","PROCESSING"),("40","FAILED")],1)]
                part, token = page(rows, q)
                return self.reply(200, {"payments":part,"next_page_token":token})
            if statements:
                if q["sort_field"] != "statement_time" or q["sort_order"] != "ASC":
                    return self.reply(400, code=400)
                rows = [{"id":"S"+str(i),"statement_time":int(q["statement_time_ge"])+i,
                         "settlement_amount":v,"currency":"USD","payment_status":status,"payment_id":"P"+str(i)}
                        for i,(v,status) in enumerate([("37.00","PAID"),("50.00","PAID"),("20.00","PROCESSING")],1)]
                part, token = page(rows, q)
                return self.reply(200, {"statements":part,"next_page_token":token})
            if category:
                if market == "US" and q.get("category_version") != "v2":
                    return self.reply(400, code=400)
                if category.group(1) == "attributes":
                    return self.reply(200, {"attributes": [{"id": "1", "type": "PRODUCT_PROPERTY", "is_required": True, "name": "面料"}]})
                return self.reply(200, {"package_dimension": {"is_required": True},
                                        "product_certifications": [{"id": "2", "name": "演示质检单", "is_required": True, "expiration_date": {"is_required": True}}]})
            if finance:
                order = finance.group(1)
                index = int(finance.group(2))
                payload = {"order_id": order, "currency": "USD", "sku_transactions": []}
                follow_up = q.get("demo_revision") == "2"
                if index != 3 or follow_up:
                    revenue, fees, shipping, net = (30, 3, 5, 22) if index == 1 else (24, 2, 4, 18)
                    if follow_up and index == 1:
                        fees, net = 5, 20
                    elif follow_up and index == 3:
                        revenue, fees, shipping, net = 0, 1, 0, -1
                    payload.update(revenue_amount=str(revenue), fee_and_tax_amount=str(fees),
                                   shipping_cost_amount=str(shipping), settlement_amount=str(net),
                                   sku_transactions=[{"statement_id": "S"+order, "sku_id": str(8100+index),
                                                      "quantity": "1", "settlement_amount": str(net)}])
                return self.reply(200, payload)
            if is_action:
                status, result = actions.seller(self.command, remote, url.path, body)
                return self.reply(status, result, code=0 if status == 200 else status)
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
                if body["create_time_ge"] <= moment-86400 <= body["create_time_le"]:
                    rows.extend({"id": key} for key, item in actions.read(remote)["products"].items()
                                if key.startswith("79") and item["status"] == "ACTIVATE")
                part, token = page(rows, q)
                return self.reply(200, {"products": part, "total_count": len(rows), "next_page_token": token})
            rows = [{"product_id": p, "skus": [{"id": sku, "seller_sku": name,
                    "warehouse_inventory": [{"warehouse_id": w, "available_quantity": a, "committed_quantity": c} for w,a,c in stock]}]}
                    for p,sku,name,stock in PRODUCT_ROWS if p in body["product_ids"]]
            for key, product in actions.read(remote)["products"].items():
                if key.startswith("79") and key in body["product_ids"]:
                    rows.append({"product_id": key, "skus": [
                        {"id": sku["id"], "seller_sku": sku["seller_sku"], "warehouse_inventory": sku["inventory"]}
                        for sku in product["skus"]]})
            self.reply(200, {"inventory": rows})
        except (ValueError, TypeError, KeyError, AttributeError):
            self.reply(400, code=400)


if __name__ == "__main__":
    ThreadingHTTPServer((os.getenv("DEMO_LISTEN", "0.0.0.0"), int(os.getenv("DEMO_PORT", "8090"))), Partner).serve_forever()
