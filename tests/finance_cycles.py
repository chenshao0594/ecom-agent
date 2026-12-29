"""Read a signed synthetic period and reconcile actual payout currency in a new workspace."""
import os
from playwright.sync_api import expect, sync_playwright
from pilot import ROOT, BASE, PASSWORD, User, setting, provision
from workspace_ui import sign_in

password = setting("DEMO_PASSWORD")
platform = User("admin", setting("PLATFORM_PASSWORD") or password, "platform")
member, tenant = provision(platform, "qa-finance")
shop = "/shops/us/tiktok"
member.api("PUT", shop, json={"mode":"DEMO","startDate":"2026-01-01","scheduled":False})
connection = member.api("GET", shop)["connections"][0]
url = shop + "/" + connection["id"]
path = url + "/cycles"
window = "?start=2026-01-01&end=2026-01-07"
member.api("POST", path+"?start=2026-01-01&end=2026-02-01", status=400)
statements = member.api("POST", path+window)
full = member.api("POST", path+window+"&includePayments=true")
assert member.api("POST", path+window+"&includePayments=true") == full
snapshot = member.api("GET", path)
assert len(snapshot["requests"]) == 7 and len(snapshot["history"]) == 2
assert len(snapshot["cycle"]["statements"]) == 3
assert snapshot["cycle"]["payments"][1]["originalCurrency"] == "EUR"
assert snapshot["cycle"]["payments"][1]["currency"] == "USD"
raw = (ROOT/"examples/bank-receipts.csv").read_text().replace("STORE_ID", connection["remote_id"])
bank = member.api("POST","/materials",data={"shop":"us","kind":"BANK_BOOK"},
                  files={"file":("bank.csv",raw.encode(),"text/csv")})["id"]
match = url + "/payouts/from-cycle"
member.api("POST", match, json={"cycle":statements["id"],"bankBook":bank}, status=400)
body = {"cycle":full["id"],"bankBook":bank}
result = member.api("POST", match, json=body)
assert member.api("POST", match, json=body) == result
lines = member.api("GET", url+"/payouts")["report"]["lines"]
assert lines["P1"]["outcome"] == "一致" and lines["P2"]["difference"] == -2
assert "P3" not in lines and lines["P4"]["outcome"] == "仅银行"
assert lines["P2"]["statement"]["refs"][0]["document"] == "cycle-"+full["id"]
reader = User("voyage-reader", password, tenant="voyage")
reader.call("GET","/api/w/voyage"+path,status=403)
User("admin", password, tenant="forest").call("GET","/api/w/forest"+path,status=404)
# A revised bank statement lets the browser prove it opened the newly created report.
revised = member.api("POST", "/materials", data={"shop": "us", "kind": "BANK_BOOK"},
                     files={"file": ("bank2.csv", raw.replace("B3,USD,48", "B3,USD,49").encode(), "text/csv")})["id"]
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
    page = browser.new_page(viewport={"width":390,"height":844})
    page.goto(BASE)
    sign_in(page, tenant, PASSWORD)
    page.get_by_role("link", name="平台同步与对账",exact=True).first.click()
    area = page.get_by_role("region", name="平台财务账期")
    expect(area).to_contain_text("平台打款 4 笔")
    expect(area).to_contain_text("结算 45 EUR")
    area.get_by_label("同账期银行流水").select_option(revised)
    panel = page.get_by_role("region", name="账期与银行到账")
    expect(panel.get_by_label("到账核对历史")).to_have_value(result["id"])
    expect(panel).to_contain_text("差额 -2 USD")
    area.get_by_role("button", name="使用平台打款核对到账").click()
    expect(panel).to_contain_text("差额 -1 USD")
    expect(panel.get_by_label("到账核对历史").locator("option")).to_have_count(2)
    panel.get_by_label("到账核对历史").select_option(result["id"])
    expect(panel).to_contain_text("差额 -2 USD")
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    browser.close()
print("七页财务分页、重复及范围拒绝、打款原币和换汇金额、到账差异、快照溯源、权限及移动布局通过")
