"""Start the local stack and prepare two repeatable merchant demos using public APIs."""
import argparse
import csv
import io
import json
import os
import subprocess
import sys
import time
from datetime import datetime, timedelta
from http.cookiejar import CookieJar
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPCookieProcessor, ProxyHandler, Request, build_opener
from uuid import NAMESPACE_URL, uuid4, uuid5
from zoneinfo import ZoneInfo

ROOT = Path(__file__).resolve().parents[1]
GOAL = "演示 · 美国旅行收纳用品选品与试卖"
SHOP = "us"


class Merchant:
    def __init__(self, url, tenant, password):
        self.url = url.rstrip("/")
        self.tenant = tenant
        self.http = build_opener(ProxyHandler({}), HTTPCookieProcessor(CookieJar()))
        self.csrf = self.request("/api/session")["csrf"]
        self.request("/api/login", "POST", urlencode({"username": tenant, "password": password}).encode(),
                     "application/x-www-form-urlencoded")
        self.csrf = self.request("/api/session")["csrf"]

    def request(self, path, method="GET", data=None, content_type="application/json"):
        headers = {"Content-Type": content_type}
        if method != "GET":
            headers["X-CSRF-TOKEN"] = self.csrf
        if data is not None and not isinstance(data, bytes):
            data = json.dumps(data, ensure_ascii=False).encode()
        req = Request(self.url + path, data=data, headers=headers, method=method)
        try:
            with self.http.open(req, timeout=15) as response:
                payload = response.read()
                return json.loads(payload) if payload else None
        except HTTPError as error:
            try:
                reason = json.loads(error.read()).get("message", error.reason)
            except (ValueError, AttributeError):
                reason = error.reason
            raise RuntimeError(f"{method} {path} 返回 {error.code}，{reason}") from None

    def api(self, path, method="GET", data=None):
        return self.request("/api/w/" + self.tenant + path, method, data)

    def upload(self, kind, filename, content):
        boundary = uuid4().hex
        parts = []
        for field, value in (("kind", kind), ("shop", SHOP), ("file", content)):
            header = f'--{boundary}\r\nContent-Disposition: form-data; name="{field}"'
            if field == "file":
                header += f'; filename="{filename}"\r\nContent-Type: text/csv'
            parts.append(header + "\r\n\r\n" + value + "\r\n")
        body = ("".join(parts) + f"--{boundary}--\r\n").encode()
        return self.request("/api/w/" + self.tenant + "/materials", "POST", body,
                            "multipart/form-data; boundary=" + boundary)["id"]


def wait_for(read, ready, label):
    until = time.monotonic() + 75
    while time.monotonic() < until:
        value = read()
        if ready(value):
            return value
        if isinstance(value, dict) and value.get("status") in {"PAUSED", "FAILED", "CANCELLED", "WAITING_INPUT"}:
            raise RuntimeError(f"{label}：{value.get('message')}")
        time.sleep(0.6)
    raise RuntimeError(f"{label}超时，可重新运行继续")


def sales(anchor, tenant):
    output = io.StringIO()
    writer = csv.writer(output, lineterminator="\n")
    writer.writerow("order_id sku market currency order_date revision_at net_sales product_cost logistics fees ads after_sale quantity".split())
    # One completed experiment and one running experiment, with different results per company.
    for label, offset, units, ad in [("A", 9, 60, 480 if tenant == "voyage" else 240),
                                     ("B", 1, 50, 505 if tenant == "voyage" else 225)]:
        day = anchor - timedelta(days=offset)
        writer.writerow([f"DEMO-{anchor}-{label}", "TR-080", "US", "USD", day, f"{day}T12:00:00Z",
                         30*units, 8*units, 6*units, 5*units, ad, 2*units, units])
    return output.getvalue()


def prepare(merchant):
    tenant = merchant.tenant
    q = merchant.upload("QUOTE", "demo-quotes.csv", (ROOT / "examples/quotes.csv").read_text())
    e = merchant.upload("EVIDENCE", "demo-evidence.csv", (ROOT / "examples/evidence.csv").read_text())
    request_id = str(uuid5(NAMESPACE_URL, "ecom-pilot/research-demo-v1/" + tenant))
    task = merchant.api("/tasks", "POST", {"requestId": request_id, "goal": GOAL, "shop": SHOP, "wanted": 3,
                        "quoteId": q, "evidenceId": e, "usePage": True, "manualReview": False})
    task = wait_for(lambda: merchant.api("/tasks/" + task["id"]), lambda t: t["status"] == "DELIVERED", "选品报告")
    bag = next(item for item in task["report"]["items"] if item["candidate"]["sku"] == "TR-080")
    product_id = bag["productId"]
    path = "/products/" + product_id

    def product():
        return next(p for p in merchant.api("/products") if p["id"] == product_id)

    record = product()
    if not record["pricing"]:
        merchant.api(path + "/pricing", "PUT", {"sourceTask": record["task_id"], "price": 30, "ad": 5, "target": 3})
    if not record["draft"]:
        merchant.api(path + "/draft", "PUT", {"title": "Travel Compression Packing Cubes · Set of 6",
                     "description": "演示草案 · 六件套旅行压缩收纳袋，按行李尺寸分类收纳。",
                     "checks": "发布前需确认尺寸、拉链测试结果及图片使用权。"})
    anchor = datetime.fromisoformat(task["created_at"].replace("Z", "+00:00")).astimezone(ZoneInfo("America/Los_Angeles")).date()
    merchant.upload("SALES", "demo-trial-orders.csv", sales(anchor, tenant))
    shop = next(s for s in merchant.api("/overview")["shops"] if s["id"] == SHOP)
    if not shop["daily_owner"] and not merchant.api("/shops/us/daily"):
        merchant.api("/access/daily/us", "PUT", {"enabled": True})
    for first, last, criteria in [(-16, -3, "演示 · 首轮试卖复盘"), (-2, 11, "演示 · 第二轮预算与利润跟踪")]:
        start, end = anchor + timedelta(days=first), anchor + timedelta(days=last)
        if not any(r["start_on"] == str(start) and r["due_on"] == str(end) for r in record["reviews"]):
            merchant.api(path + "/reviews", "POST", {"startOn": str(start), "dueOn": str(end), "criteria": criteria,
                         "adBudget": 500, "targetProfit": 3})
    ready = wait_for(product, lambda p: any(r["result"] and r["criteria"] == "演示 · 首轮试卖复盘" for r in p["reviews"]), "试卖复盘")
    initial = next(r["result"]["tracking"] for r in ready["reviews"] if r["criteria"] == "演示 · 首轮试卖复盘")
    print(f"{tenant} · {len(task['report']['items'])} 款候选 · 首轮每件贡献利润 {initial['perUnitProfit']:.2f} USD")
    print(f"{merchant.url}/#/{tenant}/products/{product_id}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed-only", action="store_true", help="为已经启动的本地演示环境准备数据")
    parser.add_argument("--url", help="本机工作台地址，默认使用 WEB_PORT 或 8780")
    args = parser.parse_args()
    subprocess.run([sys.executable, "infra/configure.py"], cwd=ROOT, check=True)
    cfg = dict(line.split("=", 1) for line in (ROOT / ".env").read_text().splitlines() if "=" in line and not line.startswith("#"))
    password = os.environ.get("DEMO_PASSWORD", cfg.get("DEMO_PASSWORD", ""))
    if not password:
        raise SystemExit("此环境未开启演示账号，请使用独立的本地演示配置。")
    url = args.url or "http://127.0.0.1:" + os.environ.get("WEB_PORT", cfg.get("WEB_PORT", "8780"))
    if urlsplit(url).hostname not in {"localhost", "127.0.0.1", "::1"}:
        raise SystemExit("演示初始化使用本机地址。")
    if not args.seed_only:
        subprocess.run(["docker", "compose", "up", "-d", "--build", "--wait"], cwd=ROOT, check=True)
    for tenant in ("voyage", "forest"):
        prepare(Merchant(url, tenant, password))
    print(f"工作台 {url} · 管理端 {url}/platform · 演示密码见 .env 的 DEMO_PASSWORD")


if __name__ == "__main__":
    main()
