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
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import ProxyHandler, Request, build_opener
from uuid import NAMESPACE_URL, uuid4, uuid5
from zoneinfo import ZoneInfo

ROOT = Path(__file__).resolve().parents[1]
GOAL = "演示 · 美国旅行收纳用品选品与试卖"
SHOP = "us"


class Merchant:
    def __init__(self, url, tenant, password):
        self.url = url.rstrip("/")
        self.tenant = tenant
        self.http = build_opener(ProxyHandler({}))
        self.headers = {"client-type": "2"}
        if tenant == "platform":
            tenant_id = self.request("/admin-api/system/tenant/entry")["platformId"]
        else:
            tenant_id = self.request("/admin-api/system/tenant/get-by-login-name?" + urlencode({"loginName": tenant}))["id"]
        self.headers["tenant-id"] = str(tenant_id)
        auth = self.request("/admin-api/system/auth/login", "POST", {"username": tenant, "password": password})
        self.headers["Authorization"] = "Bearer " + auth["accessToken"]

    def request(self, path, method="GET", data=None, content_type="application/json"):
        headers = {"Content-Type": content_type, **self.headers}
        if data is not None and not isinstance(data, bytes):
            data = json.dumps(data, ensure_ascii=False).encode()
        req = Request(self.url + path, data=data, headers=headers, method=method)
        try:
            with self.http.open(req, timeout=15) as response:
                payload = response.read()
                result = json.loads(payload) if payload else None
                if path.startswith("/admin-api/"):
                    if result["code"] != 0:
                        raise RuntimeError(result["msg"])
                    return result["data"]
                return result
        except HTTPError as error:
            try:
                reason = json.loads(error.read()).get("message", error.reason)
            except (ValueError, AttributeError):
                reason = error.reason
            raise RuntimeError(f"{method} {path} 返回 {error.code}，{reason}") from None

    def api(self, path, method="GET", data=None):
        return self.request("/api/w/" + self.tenant + path, method, data)

    def upload(self, kind, filename, content, shop=SHOP):
        boundary = uuid4().hex
        parts = []
        for field, value in (("kind", kind), ("shop", shop), ("file", content)):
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


def daily_samples(merchant, anchor, remote):
    zone = ZoneInfo("America/Los_Angeles")
    today = datetime.now(zone).date()
    day, previous = today - timedelta(days=1), today - timedelta(days=2)
    output = io.StringIO()
    writer = csv.writer(output, lineterminator="\n")
    writer.writerow("order_id sku market currency order_date revision_at net_sales product_cost logistics fees ads after_sale quantity refunded".split())
    # Also qualify the generated trial orders for the refund-rate denominator. Keep older source batches readable.
    for row in csv.reader(io.StringIO(sales(anchor, merchant.tenant))):
        if row[0].startswith("DEMO-"):
            row[5] = row[5].replace("12:00:00", "12:00:01")
            writer.writerow(row + [0])
    for offset, on, revenue, ads in [(2, previous, 980, 120), (1, day, 1250, 580)]:
        for n in range(4):
            writer.writerow([f"BRIEF-{today}-{offset}-{n}", "TR-112", "US", "USD", on, f"{on}T10:00:00Z",
                             revenue//2, 145, 90, 55, ads//2, 22, 10, int(offset == 1 and n == 0)])
    merchant.upload("SALES", "demo-daily-orders.csv", output.getvalue())
    sample = "tiktok-stock-plan.csv" if remote else "observations.csv"
    observation = (ROOT / "examples" / sample).read_text().replace("2026-10-21", str(day)).replace("STORE_ID", remote or "")
    merchant.upload("OBSERVATION", "demo-inventory-feedback.csv", observation)
    brief = merchant.api(f"/shops/us/briefs?day={day}", "POST")["versions"][0]
    return brief


def period_samples(merchant):
    """Create complete reference periods without changing trial SKU economics or daily actions."""
    today = datetime.now(ZoneInfo("America/Los_Angeles")).date()
    sunday = today - timedelta(days=today.weekday()+1)
    mature = today - timedelta(days=7+(today.weekday()+1) % 7)
    closing = today.replace(day=1) - timedelta(days=1)
    output = io.StringIO()
    writer = csv.writer(output, lineterminator="\n")
    writer.writerow("order_id sku market currency order_date revision_at net_sales product_cost logistics fees ads after_sale quantity returned return_reason refunded".split())
    # One fixed set of lines per order week. Re-running in a later week reuses the same revisions.
    for week in sorted({sunday, sunday-timedelta(days=7), mature, mature-timedelta(days=7)}):
        day = week-timedelta(days=5)
        for n in range(4):
            returned = int(n == 0 and week.isocalendar().week % 2 == 0)
            writer.writerow([f"COHORT-{week}-{n}", "TR-REVIEW", "US", "USD", day, f"{day}T19:00:00Z",
                             0 if returned else 39, 10, 4, 2, 5, 3 if returned else 0, 1,
                             returned, "尺寸不符" if returned else "", returned])
    merchant.upload("SALES", "demo-return-cohorts.csv", output.getvalue())
    output = io.StringIO()
    writer = csv.writer(output, lineterminator="\n")
    writer.writerow(("market business_date currency revision_at sessions converting_sessions cost_of_sales "
                     "opening_inventory_cost closing_inventory_cost unallocated_ads fixed_expenses "
                     "manual_minutes assisted_minutes rework_count reviewed_actions effective_actions "
                     "missed_alerts estimated_gain verified_gain gain_evidence").split())
    days = {sunday-timedelta(days=n) for n in range(14)} | {closing-timedelta(days=n) for n in range(closing.day)}
    # A performance revision is a complete row. Keep the two daily examples in that same series.
    days.update([today-timedelta(days=1), today-timedelta(days=2)])
    for day in sorted(days):
        yesterday = day == today-timedelta(days=1)
        revised = day+timedelta(days=1 if yesterday else 2)
        evidence = [6, f"合成台账 DEMO-{day}"] if day.weekday() < 5 else ["", ""]
        writer.writerow(["US", day, "USD", f"{revised}T00:00:00Z", 200, 16, 200, 1100, 900,
                         20 if yesterday else 15, 80,
                         45, 20, int(day.weekday() == 0), 3, 2, int(day.weekday() == 4), 10, *evidence])
    merchant.upload("PERFORMANCE", "demo-period-expenses.csv", output.getvalue())
    merchant.upload("OBSERVATION", "demo-feedback-history.csv",
                    "business_date,sku,market,feedback_sample,issue_count,issue_reason\n"
                    f"{closing-timedelta(days=12)},TR-HISTORY,US,40,6,尺寸偏小\n"
                    f"{closing-timedelta(days=5)},TR-HISTORY,US,60,4,尺寸偏小\n")
    merchant.upload("OBSERVATION", "demo-feedback-groups.csv",
                    "business_date,sku,market,feedback_sample,issue_count,issue_reason\n"
                    f"{closing-timedelta(days=53)},TR-GROUP,US,50,5,拉链卡住\n"
                    f"{closing-timedelta(days=9)},TR-GROUP,US,100,6,拉链卡顿\n")
    merchant.upload("OBSERVATION", "demo-month-end.csv",
                    "business_date,sku,market,available_units,avg_daily_units,replenishment_days\n"
                    f"{closing},TR-REVIEW,US,90,10,12\n")


def demo_batch(merchant, path, payload, kind, key, label, *, start=None):
    """Reuse a completed demo request, following prior failures without replaying successful work."""
    deadline = time.monotonic() + 75
    token = f"{kind}-v1/{key}"
    while time.monotonic() < deadline:
        request = {**payload, "requestId": str(uuid5(NAMESPACE_URL, token))}
        batch_id = merchant.api(path, "POST", request)["id"]
        endpoint = f"{path}/{batch_id}"
        result = merchant.api(endpoint)
        row = result.get("batch", result)
        if row["state"] not in {"FAILED", "STOPPED"}:
            if row["state"] != "SUCCEEDED":
                result = wait_for(lambda: merchant.api(endpoint),
                                  lambda r: r.get("batch", r)["state"] in {"SUCCEEDED", "FAILED", "STOPPED"}, label)
                row = result.get("batch", result)
                if row["state"] != "SUCCEEDED":
                    raise RuntimeError(f"{label}失败，{row['message']}")
            if start is None or row["since_sec"] <= start:
                return batch_id, result
        # A failed request or a pre-upgrade window that missed yesterday needs a new key.
        token = f"{kind}-retry/{batch_id}"
        time.sleep(0.1)
    raise RuntimeError(f"{label}重试超时，请检查演示批次记录")


def platform_demo(merchant):
    endpoint = "/shops/us/tiktok"
    day = datetime.now(ZoneInfo("America/Los_Angeles")).date() - timedelta(days=1)
    connections = merchant.api(endpoint)["connections"]
    connection = next((c for c in connections if c["source_mode"] == "DEMO"), None)
    if connection is None:
        merchant.api(endpoint, "PUT", {"mode": "DEMO", "startDate": str(day-timedelta(days=2)), "scheduled": False})
        connection = next(c for c in merchant.api(endpoint)["connections"] if c["source_mode"] == "DEMO")
    if not connection["enabled"]:
        print(f"{merchant.tenant} · 演示连接已由管理员停用")
        return
    path = endpoint + "/" + connection["id"]
    start = int(datetime.combine(day, datetime.min.time(), ZoneInfo("America/Los_Angeles")).timestamp())
    run, completed = demo_batch(merchant, path + "/runs", {"from": str(day)}, "tiktok-sync",
                                f"{merchant.tenant}/{day}", "TikTok 订单及库存同步", start=start)
    refs = {}
    for kind, key, file in [("ORDER_BOOK","orderBook","tiktok-order-book.csv"), ("STOCK_BOOK","stockBook","tiktok-stock-book.csv")]:
        template = (ROOT / "examples" / file).read_text()
        if kind == "STOCK_BOOK":
            template = template.replace("2026-01-01T20:00:00Z", completed["finished_at"])
        csv_text = template.replace("STORE_ID",connection["remote_id"]).replace("2026-01-01",str(day)).replace("20260101",day.strftime("%Y%m%d"))
        refs[key] = merchant.upload(kind, "demo-"+str(day)+"-"+file, csv_text)
    index = merchant.api(path)
    follow = not index["reports"]
    if index["follow"]:
        previous = merchant.api(path + "/reports/" + index["follow"])["report"]
        if previous["business_date"] < str(day):
            materials = {m["id"]: m["filename"] for m in merchant.api("/overview")["materials"]}
            follow = all(materials.get(previous[field]) == f"demo-{previous['business_date']}-{filename}"
                         for field, filename in (("order_book", "tiktok-order-book.csv"), ("stock_book", "tiktok-stock-book.csv")))
    report = merchant.api(path + "/reports", "POST", {"run": run, "day": str(day), "follow": follow, **refs})
    result = merchant.api(path + "/reports/" + report["id"])
    print(f"{merchant.tenant} · TikTok Shop 只读对账 {result['total']} 项 · {merchant.url}/#/{merchant.tenant}/sync")
    template = (ROOT / "examples/tiktok-settlement-book.csv").read_text()
    data = template.replace("STORE_ID", connection["remote_id"]).replace("2026-01-01", str(day)).replace("20260101", day.strftime("%Y%m%d"))
    book = merchant.upload("SETTLEMENT_BOOK", f"demo-{day}-settlement.csv", data)
    finance = path + "/runs/" + run + "/settlements"
    _, result = demo_batch(merchant, finance, {"day": str(day), "bookId": book}, "settlement", run, "卖家结算核对")
    for total in result["totals"]:
        print(f"{merchant.tenant} · 已结算 {total['settled']} 单 · 净额 {total['net']} {total['currency']} · 成本齐全 {total['costed']} 单")
    payout = {}
    for key, kind, file in [("statementBook","PAYOUT_BOOK","tiktok-payouts.csv"),("bankBook","BANK_BOOK","bank-receipts.csv")]:
        payload = (ROOT/"examples"/file).read_text().replace("STORE_ID",connection["remote_id"])
        payout[key] = merchant.upload(kind, "demo-"+file, payload)
    merchant.api(path+"/payouts", "POST", payout)
    merchant.api(path + "/cycles?start=2026-01-01&end=2026-01-07&includePayments=true", "POST", {})
    merchant.api(path + "/analytics/SCORES/current", "POST", {})
    merchant.api(path + f"/analytics/SKUS?start={day}&end={day}", "POST", {})
    report = merchant.api(path + f"/analytics/PRODUCTS?start={day}&end={day}", "POST", {})
    for metric in ("ONRR", "NBFR"):
        detail = merchant.api(path + f"/analytics/PRODUCTS/7001/insights?report={report['id']}&metric={metric}", "POST", {})
        if metric == "NBFR":
            merchant.api(path + f"/analytics/PRODUCTS/7001/insights/returns?report={report['id']}&sourceRevision={detail['revision']}", "POST", {})
    # Pin two closed months of identifiable synthetic product reviews for the monthly comparison.
    closing = (day + timedelta(days=1)).replace(day=1) - timedelta(days=1)
    existing = {row["begins"] for row in merchant.api(path + "/analytics/REVIEWS")["history"]}
    for end in (closing.replace(day=1) - timedelta(days=1), closing):
        sample = end - timedelta(days=5)
        if str(sample) in existing:
            continue
        topics = [(2, "背带太紧"), (1, "背带偏紧"), (5, "容量")] if end == closing else [(2, "背带偏紧"), (4, "容量")]
        reviews = "shop_id,date,product_id,review_id,stars,topic\n" + "".join(
            f"{connection['remote_id']},{sample},7001,DM{sample:%Y%m}{index},{stars},{topic}\n"
            for index, (stars, topic) in enumerate(topics))
        merchant.api(path + "/analytics/REVIEWS/import", "POST", {"day": str(sample), "csv": reviews})
    for kind, file in (("REVIEWS","shop-reviews.csv"),("KEYWORDS","shop-keywords.csv")):
        csv=(ROOT/"examples"/file).read_text().replace("STORE_ID",connection["remote_id"]).replace("2026-01-01",str(day))
        merchant.api(path + "/analytics/"+kind+"/import","POST",{"day":str(day),"csv":csv})
    for kind in ("LIVES", "LIVE_MARKETING", "LIVE_AFFILIATE"):
        merchant.api(path + f"/analytics/{kind}?start={day}&end={day}", "POST", {})
    merchant.api(path + f"/analytics/VIDEOS?start={day}&end={day}", "POST", {})
    ad = merchant.api(path + "/ads", "POST", {})
    print(f"{merchant.tenant} · 广告活动日报 {ad['id']} · {merchant.url}/#/{merchant.tenant}/sync")
    return connection["remote_id"]


def site_demo(merchant, original):
    """Two independent internal listings, one shared pool and one local pool per site."""
    site, name = "west-gb", "英国站 · 同款演示"
    shops = merchant.api("/overview")["shops"]
    found = next((s for s in shops if s["id"] == site), None)
    if not found:
        merchant.api("/shops", "POST", {"id": site, "name": name, "market": "GB", "timeZone": "Europe/London"})
    elif not found["enabled"] or found["name"] != name:
        return

    def sample(file, kind):
        lines = (ROOT / "examples" / file).read_text().splitlines()[:2]
        # Synthetic local prices. No conversion of actual US sales or invoices.
        text = ("\n".join(lines) + "\n").replace(",US,", ",GB,").replace(",USD,USD,", ",GBP,GBP,")
        return merchant.upload(kind, "gb-" + file, text, site)
    task = merchant.api("/tasks", "POST", {"requestId": str(uuid5(NAMESPACE_URL, "sites-v1/"+merchant.tenant)),
        "goal": "演示 · 英国站同款刊登准备", "shop": site, "wanted": 1, "usePage": False, "manualReview": False,
        "quoteId": sample("quotes.csv", "QUOTE"), "evidenceId": sample("evidence.csv", "EVIDENCE")})
    result = wait_for(lambda: merchant.api("/tasks/"+task["id"]), lambda t:t["status"]=="DELIVERED", "英国站调研")
    target = result["report"]["items"][0]["productId"]
    product = next(p for p in merchant.api("/products") if p["id"] == target)
    if not product["draft"]:
        merchant.api("/products/"+target+"/draft", "PUT", {"title": "Travel Packing Cubes · UK · Set of 6",
            "description": "Six compression packing cubes for organising a suitcase.",
            "checks": "英国站 · 核实本地尺寸标注、类目与包装信息", "expectedVersion": product["draft_version"]})
    path = f"/shops/{site}/tiktok"
    day = datetime.now(ZoneInfo("Europe/London")).date()
    connection = next((c for c in merchant.api(path)["connections"] if c["source_mode"]=="DEMO"), None)
    if connection is None:
        merchant.api(path, "PUT", {"mode":"DEMO", "startDate":str(day-timedelta(days=3)), "scheduled":False})
        connection = next(c for c in merchant.api(path)["connections"] if c["source_mode"]=="DEMO")
    if not connection["enabled"]:
        return
    path += "/" + connection["id"] + "/runs"
    run = merchant.api(path, "POST", {"requestId":str(uuid5(NAMESPACE_URL,f"sites-v1/{connection['id']}/{day}"))})["id"]
    wait_for(lambda: merchant.api(path+"/"+run),lambda r:r["state"]=="SUCCEEDED","英国站模拟库存")
    for item, country in ((original, "US"), (target, "GB")):
        endpoint = "/products/"+item+"/sites"
        view = merchant.api(endpoint)
        if view["link"]["revision"] is not None:
            continue
        option = next((w for w in view["available"] if w["source_mode"]=="DEMO" and w["sku_id"]=="8101"),None)
        if option:
            merchant.api(endpoint, "PUT", {"revision":0, "groupCode":"CUBES-6", "connectionId":option["connection_id"],
                         "skuId":"8101","pools":{"W1":"SHARED", "W2":country+"-LOCAL"}})
    view = merchant.api("/products/"+original+"/sites")
    print(f"{merchant.tenant} · 同款 {len(view['sites'])} 个站点 · 去重可售 {view['total'] if view['total'] is not None else '待核对'}")


def experiment_demo(merchant, product_id, day):
    key = str(uuid5(NAMESPACE_URL, f"ad-test-v3/{merchant.tenant}/{product_id}/{day}"))
    trial = {"requestId": key, "productId": product_id, "campaign": "9001", "source": "TikTok Shop 演示 · 短视频",
             "window": "点击后 7 天", "start": day, "end": day, "currency": "USD", "spend": 60, "attributed": 12,
             "control": {"audience": 1000, "orders": 12, "baselineAudience": 1000, "baselineOrders": 4,
                         "design": "同期随机留出，每位下单用户一单一件"},
             "funnel": {"reached": 10000, "clicked": 1000, "added": 100, "purchased": 12}}
    path = "/shops/us/experiments"
    # Keep comparison samples on a different campaign from the approval walkthrough.
    for offset in (2, 1):
        stamp = (datetime.fromisoformat(day).date() - timedelta(days=offset)).isoformat()
        pair = dict(trial, campaign="9002", start=stamp, end=stamp,
                    requestId=str(uuid5(NAMESPACE_URL, f"ad-compare-v2/{merchant.tenant}/{product_id}/{stamp}")))
        merchant.api(path, "POST", pair)
    experiment = merchant.api(path, "POST", trial)["id"]
    metrics = merchant.api(path + "/" + experiment)["result"]
    print(f"{merchant.tenant} · 估计新增 {metrics['incremental']} 单 · 增量成本 {metrics['incrementalCost']} USD · {metrics['advice']}")


def controlled_demo(merchant, product):
    scope = merchant.request("/admin-api/system/auth/get-permission-info")["workspace"]
    caps = scope["capabilities"].split(",")
    if "execution" not in caps:
        return
    path = "/shops/us/actions"
    samples = [
        ("PUBLISH", "7901", {"skuId": "8901", "listingChecks": "演示资料已核对类目、主图使用权与商品资质"}, "CONFIRMED"),
        ("PRICE", "7001", {"skuId": "8101", "amount": 32, "currency": "USD"}, "PENDING"),
        ("AD_BUDGET", "9001", {"amount": 150, "currency": "USD"}, "APPROVED"),
    ]
    if "procurement" in caps:
        samples.append(("PURCHASE", "DEMO-PO-001", {"quantity": 100, "supplier": "旅行用品演示供应商"}, "SUBMITTED"))
    for kind, target, fields, goal in samples:
        form = {"requestId": str(uuid5(NAMESPACE_URL, "controlled-v1/"+merchant.tenant+"/"+kind)),
                "kind": kind, "mode": "DOCUMENT" if kind == "PURCHASE" else "DEMO",
                "objectId": target, "productId": None if kind == "AD_BUDGET" else product,
                "validMinutes": 10080, "reason": "演示 · 美国旅行收纳用品经营操作", **fields}
        doc = merchant.api(path, "POST", form)["id"]
        detail = path + "/" + doc
        row = merchant.api(detail)
        if row["state"] == "PENDING" and goal != "PENDING":
            merchant.api(detail + "/approve", "POST", {"version": row["revision"], "note": "演示 · 已核对对象和拟执行内容"})
            row = merchant.api(detail)
        if row["state"] == "APPROVED" and goal in {"CONFIRMED", "SUBMITTED"}:
            merchant.api(detail + "/execute", "POST")
    print(f"{merchant.tenant} · 操作审批 {merchant.url}/#/{merchant.tenant}/actions")


def permission_demo(merchant):
    """Create a reusable example, leaving existing grants and user assignments alone."""
    system = "/admin-api/system/"
    roles = merchant.request(system + "role/page?code=research_demo&pageSize=200")
    if any(role["code"] == "research_demo" for role in roles["list"]):
        return
    if not any(d["name"] == "选品演示组" for d in merchant.request(system + "dept/list")):
        merchant.request(system + "dept/create", "POST", {
            "name": "选品演示组", "sort": 10, "parentId": 0, "status": 0, "dataScopeType": 5})
    grants = {"ecom:home:query", "ecom:task:query", "ecom:product:query",
              "ecom:material:query", "system:profile:query"}
    menus = merchant.request(system + "menu/simple-list")
    role = merchant.request(system + "role/create", "POST", {
        "name": "选品演示员", "code": "research_demo", "sort": 30, "status": 0,
        "remark": "仅查看授权店铺的任务和商品，资料默认只看本人，未授权创建或下载。"})
    merchant.request(system + "permission/assign-role-menu", "POST", {
        "roleId": role, "menuIds": [m["id"] for m in menus if m["permission"] in grants and m["builtin"]]})
    merchant.request(system + "permission/doc-scopes", "PUT", {
        "roleId": role, "scopes": [{"resourceCode": kind, "dataScope": 1} for kind in ("task", "product")]})


def prepare(merchant):
    tenant = merchant.tenant
    permission_demo(merchant)
    if not merchant.api("/shops/us/strategy"):
        merchant.api("/shops/us/strategy", "PUT", {"revision": 1, "positioning": "美国短途旅行，优先轻量收纳用品",
                     "exclusions": "易碎,玻璃", "maxMoq": 200})
    q = merchant.upload("QUOTE", "demo-quotes.csv", (ROOT / "examples/quotes.csv").read_text())
    e = merchant.upload("EVIDENCE", "demo-evidence.csv", (ROOT / "examples/evidence.csv").read_text())
    request_id = str(uuid5(NAMESPACE_URL, "ecom-pilot/research-demo-v1/" + tenant))
    task = merchant.api("/tasks", "POST", {"requestId": request_id, "goal": GOAL, "shop": SHOP, "wanted": 3,
                        "quoteId": q, "evidenceId": e, "usePage": True, "manualReview": False,
                        "capitalLimit": 2200, "budgetCurrency": "USD"})
    task = wait_for(lambda: merchant.api("/tasks/" + task["id"]), lambda t: t["status"] == "DELIVERED", "选品报告")
    bag = next(item for item in task["report"]["items"] if item["candidate"]["sku"] == "TR-080")
    product_id = bag["productId"]
    path = "/products/" + product_id

    def product():
        return next(p for p in merchant.api("/products") if p["id"] == product_id)

    record = product()
    if not record["stages"]:
        review = datetime.now(ZoneInfo("America/Los_Angeles")).date() + timedelta(days=14)
        merchant.api(f"/shops/us/products/{product_id}/stage", "PUT",
                     {"revision": 1, "stage": "TRIAL", "goal": "核对自然转化与投放增量，单件贡献至少 3 美元",
                      "constraints": "放量前核对补货周期和可售量", "budget": 500, "currency": "USD", "reviewOn": str(review)})
    if not record["pricing"]:
        merchant.api(path + "/pricing", "PUT", {"sourceTask": record["task_id"], "price": 30, "ad": 5, "target": 3})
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
    draft = record["draft"]
    # Upgrade only the unmodified draft written by the original demo. Preserve operator edits.
    legacy = {"title": "Travel Compression Packing Cubes · Set of 6",
              "description": "演示草案 · 六件套旅行压缩收纳袋，按行李尺寸分类收纳。",
              "checks": "发布前需确认尺寸、拉链测试结果及图片使用权。"}
    if not draft or (record["draft_version"] == 0 and draft == legacy):
        supplier = next(r for r in csv.DictReader((ROOT / "examples/quotes.csv").read_text().splitlines())
                        if r["sku"] == bag["candidate"]["sku"] and r["spec"] == bag["candidate"]["spec"])
        fields = {"sourceTask": record["task_id"], "language": "en", "expectedVersion": record["draft_version"],
                  "localName": supplier["name_en"], "localSpec": supplier["spec_en"]}
        preview = merchant.api(path + "/listing", "POST", fields)
        merchant.api(path + "/listing", "PUT", {**fields, "previewKey": preview["previewKey"]})
    remote = platform_demo(merchant)
    if remote and tenant == "voyage":
        site_demo(merchant, product_id)
    controlled_demo(merchant,product_id)
    period_samples(merchant)
    brief = daily_samples(merchant, anchor, remote)
    # Include any revisions imported with the latest daily samples.
    for cadence in ("WEEK", "MONTH"):
        review = merchant.api("/shops/us/period-reviews?cadence=" + cadence, "POST")
        print(f"{merchant.tenant} · {cadence} · 截至 {review['dates']['to']} · 复盘 v{review['revision']}")
    experiment_demo(merchant, product_id, brief["business_date"])
    ready = wait_for(product, lambda p: any(r["result"] and r["criteria"] == "演示 · 首轮试卖复盘" for r in p["reviews"]), "试卖复盘")
    initial = next(r["result"]["tracking"] for r in ready["reviews"] if r["criteria"] == "演示 · 首轮试卖复盘")
    print(f"{tenant} · {len(task['report']['items'])} 款候选 · 首轮每件贡献利润 {initial['perUnitProfit']:.2f} USD")
    first = bag["candidate"]["investment"]
    print(f"首批 {first['quantity']} 件 · {first['totalLow']} ～ {first['totalHigh']} {first['currency']} · {merchant.url}/#/{tenant}/products/{product_id}")
    print(f"{brief['business_date']} 行动 {len(brief['payload']['actions'])} 项 · {merchant.url}/#/{tenant}/diagnosis")


def token_demo(merchant, platform):
    """Only initialize an unconfigured demo. Never replace an operator's policy or request LIVE inference."""
    path = "/api/platform/usage/voyage/research"
    policy = {"engine": "REPLAY", "inputRate": 1, "outputRate": 2, "monthLimit": 1, "callLimit": 0.1}
    state = platform.request(path)
    current = state["cards"][0]
    if not state["demo"] or merchant.tenant != "voyage":
        return
    if current["revision"] == 0:
        platform.request(path, "POST", {"expectedRevision": 0, **policy})
        state = platform.request(path)
        current = state["cards"][0]
    if current["revision"] != 1 or any(current.get(k) != v for k, v in policy.items()):
        print("voyage · 保留当前模型版本，跳过模拟用量样例")
        return
    month = state["month"]

    def sample(kind, name):
        first = (ROOT / "examples" / name).read_text().splitlines()[:2]
        content = "\n".join(first).replace("TR-080", "TR-TOKEN") + "\n"
        return merchant.upload(kind, "demo-token-" + name, content)

    body = {"requestId": str(uuid5(NAMESPACE_URL, "ecom-pilot/token-demo/voyage/" + month)),
            "goal": "演示 · 逐笔 Token 与耗时", "shop": SHOP, "wanted": 1, "usePage": False,
            "manualReview": False, "quoteId": sample("QUOTE", "quotes.csv"),
            "evidenceId": sample("EVIDENCE", "evidence.csv")}
    view = merchant.api("/overview")
    if view.get("archiveEnabled"):
        quote = next((m for m in view["materials"] if m["id"] == body["quoteId"]), None)
        if quote and quote["filename"] == "demo-token-quotes.csv" and quote["archive_version"] == 0:
            merchant.api("/materials/" + quote["id"] + "/archive?version=0", "POST")
            print("voyage · 已归档并校验 demo-token-quotes.csv，可在企业资料回迁")
    task_id = merchant.api("/tasks", "POST", body)["id"]
    wait_for(lambda: merchant.api("/tasks/" + task_id), lambda t: t["status"] == "DELIVERED", "模拟用量样例")
    runs = merchant.api("/operations?shop=us&task=" + task_id)["rows"]
    measured = next(r for r in runs if r["engine"] == "REPLAY" and r["meter_state"] == "SETTLED")
    platform.request(path + "/bills/tokens?engine=REPLAY&month=" + month, "POST")
    print(f"voyage · 输入 {measured['input_units']} · 输出 {measured['output_units']} 模拟 Token · "
          f"耗时 {measured['elapsed_ms']} 毫秒 · {merchant.url}/#/voyage/tasks/{task_id}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed-only", action="store_true", help="为已经启动的本地演示环境准备数据")
    parser.add_argument("--url", help="本机工作台地址，默认使用 WEB_PORT 或 8780")
    args = parser.parse_args()
    subprocess.run([sys.executable, "infra/configure.py","--simple-demo-login"], cwd=ROOT, check=True)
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
        merchant = Merchant(url, tenant, password)
        prepare(merchant)
        if tenant == "voyage" and not (os.environ.get("PLATFORM_PASSWORD") or cfg.get("PLATFORM_PASSWORD")):
            token_demo(merchant, Merchant(url, "platform", password))
    password_hint = "密码 admin0594" if password == "admin0594" else "密码取自 DEMO_PASSWORD"
    print(f"工作台 {url} · 管理端 {url}/platform · 演示账号 admin · {password_hint}")
    if os.environ.get("PLATFORM_PASSWORD") or cfg.get("PLATFORM_PASSWORD"):
        print("平台入口使用单独配置的 PLATFORM_PASSWORD")


if __name__ == "__main__":
    main()
