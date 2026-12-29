"""Exercise the isolated ad reporting credential and both financial panels after demo seeding."""
import os
import time
from datetime import date, timedelta

from playwright.sync_api import expect, sync_playwright
from pilot import BASE, User, provision, setting
from workspace_ui import sign_in

password = setting("DEMO_PASSWORD")
account = User("admin", password)
account.base = "/api/w/voyage"
shop = "/shops/us/tiktok"
connection = next(c for c in account.api("GET", shop)["connections"] if c["source_mode"] == "DEMO")
path = shop + "/" + connection["id"] + "/ads"
report = account.api("GET", path)
payload = report["payload"]
assert payload["zone"] == "America/Los_Angeles" and payload["currency"] == "USD"
assert len(report["requests"]) == 3
a, b = [payload["campaigns"][k] for k in ("9001", "9002")]
assert (a["spend"], a["impressions"], a["clicks"], a["ctr"], a["cpc"]) == (60, 12000, 1000, 8.33, 0.06)
assert b["ctr"] == 0 and b.get("cpc") is None and b["spend"] == 12.5
assert account.api("POST", path + "?day=" + report["history"][0]["report_day"])["id"] == report["id"]
account.api("POST", path + "?day=2099-01-01", status=400)
reader = User("voyage-reader", password, tenant="voyage")
for method in ("GET", "POST", "PUT"):
    reader.call(method, account.base + path + "?enabled=true", status=403)
User("admin", password, tenant="forest").call("GET", "/api/w/forest" + path, status=404)
# A separate connection with no manual pulls proves the scheduler itself ran.
platform = User("admin", setting("PLATFORM_PASSWORD") or password, "platform")
isolated, tenant = provision(platform, "qa-reports")
binding = {"mode": "DEMO", "startDate": str(date.today() - timedelta(days=2)), "scheduled": False}
conn = isolated.api("PUT", shop, json=binding)["id"]
endpoint = shop + "/" + conn + "/ads"
assert not isolated.api("GET", endpoint)["history"]
isolated.api("PUT", endpoint + "?enabled=true")
try:
    assert isolated.api("GET", endpoint)["owner"] == tenant
    isolated.api("PUT", endpoint + "?enabled=true", status=409)
    deadline = time.monotonic() + 80
    while time.monotonic() < deadline:
        observed = isolated.api("GET", endpoint)
        assert not observed.get("error"), observed.get("error")
        if observed["history"]:
            assert len(observed["history"]) == 1 and len(observed["payload"]["campaigns"]) == 2
            break
        time.sleep(2)
    else:
        raise AssertionError("未等到首份自动广告日报")
    isolated.api("PUT", endpoint + "?enabled=false")
    assert not isolated.api("GET", endpoint).get("owner")
    isolated.api("PUT", endpoint + "?enabled=true")
finally:
    isolated.api("DELETE", shop + "/" + conn)
assert not isolated.api("GET", endpoint).get("owner")
isolated.api("POST", endpoint, status=409)
print("自动读取活动日报、停止定时、撤销连接后阻止继续读取通过", flush=True)

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
    page = browser.new_page()
    page.goto(BASE)
    sign_in(page, "admin", password)
    page.get_by_role("link", name="银行到账 · 4 项待复核").click()
    page.wait_for_url("**/*~payout~*")
    ads = page.get_by_role("region", name="广告活动日报")
    expect(ads).to_contain_text("活动 9002")
    expect(ads).to_contain_text("每次点击成本 —")
    bank = page.get_by_role("region", name="账期与银行到账")
    expect(bank).to_contain_text("4 组待核")
    bank.get_by_label("仅列待核").check()
    expect(bank.locator("details")).to_have_count(4)
    page.set_viewport_size({"width": 390, "height": 844})
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth+1")
    browser.close()
print("广告两页、零点击、时区、幂等、定时授权、隔离及广告和银行移动视图通过")
