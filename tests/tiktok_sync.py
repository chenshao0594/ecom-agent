"""Exercise the two demo logins and the signed TikTok Shop connector through the running web app."""
import os
import time
from datetime import datetime, timedelta
from uuid import uuid4
from zoneinfo import ZoneInfo

from playwright.sync_api import expect, sync_playwright
from pilot import BASE, PASSWORD, ROOT, User, provision
from workspace_ui import sign_in


def completed(user, path, run, timeout=60):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        row = user.api("GET", f"{path}/runs/{run}")
        if row["state"] == "SUCCEEDED":
            return row
        assert row["state"] in {"QUEUED", "RUNNING"}, row["message"]
        time.sleep(0.3)
    raise AssertionError("同步未在预期时间内完成")


def verify_api(platform):
    user, tenant = provision(platform, "qa-tiktok")
    day = datetime.now(ZoneInfo("America/Los_Angeles")).date() - timedelta(days=1)
    endpoint = "/shops/us/tiktok"
    binding = {"mode": "DEMO", "startDate": str(day - timedelta(days=1)), "scheduled": False}
    user.api("PUT", endpoint, json={**binding, "mode": "LIVE"}, status=400)
    connection = user.api("PUT", endpoint, json=binding)["id"]
    path = f"{endpoint}/{connection}"
    source = user.api("GET", endpoint)["connections"][0]
    assert source["id"] == connection and source["source_mode"] == "DEMO"
    request = {"requestId": str(uuid4())}
    run = user.api("POST", path + "/runs", json=request)["id"]
    assert user.api("POST", path + "/runs", json=request)["id"] == run
    snapshot = completed(user, path, run)
    assert snapshot["pages"] == 4
    assert [r["id"] for r in user.api("GET", path + "/runs", params={"before": snapshot["seq"]+1})] == [run]
    assert not user.api("GET", path + "/runs", params={"before": snapshot["seq"]})
    orders = user.api("GET", f"{path}/runs/{run}/orders?size=1&offset=1")
    assert orders["total"] == 3 and len(orders["rows"]) == 1 and orders["rows"][0]["total_amount"] == 25
    stock = user.api("GET", f"{path}/runs/{run}/stock")
    assert {(s["sku_id"], s["warehouse_id"], s["available_qty"]) for s in stock["rows"]} == {
        ("8101", "W1", 240), ("8101", "W2", 16), ("8102", "W1", 30), ("8103", "W2", 0)}
    form = {"run": run, "day": str(day), "follow": True}
    for kind, filename, field in [("ORDER_BOOK", "tiktok-order-book.csv", "orderBook"),
                                  ("STOCK_BOOK", "tiktok-stock-book.csv", "stockBook")]:
        book = (ROOT / "examples" / filename).read_text().replace("STORE_ID", source["remote_id"])
        book = book.replace("2026-01-01T20:00:00Z", snapshot["finished_at"])
        book = book.replace("2026-01-01", str(day)).replace("20260101", day.strftime("%Y%m%d"))
        form[field] = user.api("POST", "/materials", data={"shop": "us", "kind": kind},
                               files={"file": (filename, book, "text/csv")})["id"]
    report = user.api("POST", path + "/reports", json=form)["id"]
    assert user.api("POST", path + "/reports", json=form)["id"] == report
    versions = user.api("GET", f"{path}/runs/{run}/reports?size=1")
    assert versions["total"] == 1 and versions["rows"][0]["id"] == report
    assert not user.api("GET", f"{path}/runs/{run}/reports?offset=1")["rows"]
    result = user.api("GET", f"{path}/reports/{report}")
    assert result["total"] == 9 and result["report"]["summary"] == {
        "MATCH": 3, "DIFFERENT": 2, "PLATFORM_ONLY": 2, "BOOK_ONLY": 2}
    changed = [row for row in result["rows"] if row["result"] == "DIFFERENT"]
    assert [r["detail"]["delta"] for r in changed] == [{"买家支付总额": 1}, {"可售量": -2}]
    assert all(r["detail"]["platform"]["request_id"] and r["detail"]["book"]["line"] >= 2 for r in changed)
    line = f"{path}/reports/{report}/lines/{changed[0]['line_no']}"
    decision = {"state": "REVIEWED", "version": 0, "note": "已核对原始订单和币种"}
    user.api("PUT", line, json=decision)
    user.api("PUT", line, json=decision, status=409)
    assert user.api("GET", line)[0]["actor"] == tenant
    assert user.api("GET", f"{path}/reports/{report}?filter=OPEN")["total"] == 5
    assert user.api("GET", "/overview")["platformChecks"][0]["pending"] == 5
    return tenant, user, path, report


def verify_browser(tenant, user, path, original):
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(viewport={"width": 1280, "height": 900}, locale="zh-CN")
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.goto(BASE)
        sign_in(page, "admin", "admin0594")
        expect(page.get_by_role("heading", name="运营工作台", exact=True)).to_be_visible()
        page.get_by_role("button", name="退出登录").click()
        expect(page.get_by_label("账号", exact=True)).to_be_visible()
        page.goto(BASE + "/platform")
        sign_in(page, "admin", "admin0594")
        expect(page.get_by_role("heading", name="企业管理")).to_be_visible()
        page.get_by_role("button", name="退出登录").click()
        expect(page.get_by_label("账号", exact=True)).to_be_visible()
        page.goto(f"{BASE}/#/{tenant}/home")
        sign_in(page, tenant, PASSWORD)
        page.get_by_role("link", name="TikTok Shop · 5 项差异").click()
        expect(page.get_by_role("heading", name="平台同步与对账")).to_be_visible()
        page.get_by_label("明细类型").select_option("stock")
        expect(page.get_by_text("可售 16 件", exact=False)).to_be_visible()
        page.get_by_label("对账结果").select_option("DIFFERENT")
        row = page.locator("article").filter(has_text="8101 / W2")
        expect(row).to_contain_text("可售量差额 -2")
        row.get_by_label("复查说明").fill("已复核二号仓原始记录")
        with page.expect_response(lambda r: "/lines/" in r.url and r.request.method == "PUT", timeout=8000) as saved:
            row.get_by_role("button", name="记录复查").click()
        assert saved.value.ok, (saved.value.status, saved.value.text())
        expect(row.get_by_role("button", name="重新打开")).to_be_visible()
        row.get_by_role("button", name="处理历史").click()
        expect(row).to_contain_text("已复核二号仓原始记录")
        page.get_by_role("button", name="立即同步").click()
        expect(page.get_by_label("历史报告")).not_to_have_value(original, timeout=45000)
        expect(page.get_by_text("一致 3", exact=True)).to_be_visible(timeout=20000)
        expect(page.get_by_label("历史报告")).to_have_count(1)
        current = page.get_by_label("历史报告").input_value()
        assert current and current != original
        assert user.api("GET", f"{path}/reports/{current}?filter=OPEN")["total"] == 6
        assert user.api("GET", f"{path}/reports/{original}?filter=OPEN")["total"] == 4
        page.set_viewport_size({"width": 390, "height": 844})
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), "同步页面移动端溢出"
        page.goto(f"{BASE}/#/{tenant}/tasks")
        usage = page.get_by_role("region", name="操作用量")
        usage.get_by_label("操作类型").select_option("sync")
        syncs = usage.get_by_role("button",name="订单与库存同步")
        expect(syncs.first).to_contain_text("0 Token")
        expect(syncs.first).to_contain_text("耗时")
        previous = user.api("GET", "/operations/sync?shop=us")["rows"][1]["run_id"]
        syncs.nth(1).click()
        expect(page.get_by_label("已发布批次")).to_have_value(previous)
        page.reload()
        expect(page.get_by_label("已发布批次")).to_have_value(previous)
        assert not errors, errors
        browser.close()


def main():
    workspace = User("admin", "admin0594")
    session = workspace.system("GET", "/auth/get-permission-info")
    assert session["user"]["username"] == "voyage" and session["workspace"]["id"] == "voyage"
    workspace.call("GET", "/api/platform/workspaces", status=403)
    platform = User("admin", "admin0594", "platform")
    session = platform.system("GET", "/auth/get-permission-info")
    assert session["roles"] == ["super_admin"] and "workspace" not in session
    platform.call("GET", "/api/w/voyage/overview", status=403)
    tenant, user, path, report = verify_api(platform)
    workspace.call("GET", f"{user.base}{path}/reports/{report}", status=403)
    verify_browser(tenant, user, path, report)
    print("通过：双入口 admin 登录与权限隔离、签名分页、3 笔订单和 4 条分仓库存、台账对账与去重、"
          "复查留痕、两次同步的独立报告，以及桌面和手机尺寸的操作界面")


if __name__ == "__main__":
    main()
