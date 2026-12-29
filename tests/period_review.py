"""Verify the seeded period reviews, the US/GB listing pair and shop visibility."""
import os
from datetime import date, timedelta

from playwright.sync_api import expect, sync_playwright
from pilot import BASE, User, setting
from workspace_ui import sign_in


def main():
    password = setting("DEMO_PASSWORD")
    admin = User("admin", password)
    reader = User("voyage-reader", password, tenant="voyage")
    admin.base = reader.base = "/api/w/voyage"
    path = "/shops/us/period-reviews?cadence="
    week = admin.api("GET", path+"WEEK")
    end = date.fromisoformat(week["report"]["cohortEnd"])
    rates = {r["prior"]: r["rate"] for r in week["report"]["returns"] if r["sku"] == "TR-REVIEW"}
    assert rates == {old: 25 if (end-timedelta(weeks=int(old))).isocalendar().week % 2 == 0 else 0
                     for old in (True, False)}
    usd = next(r for r in week["report"]["current"]["performance"] if r["currency"] == "USD")
    impact = usd["impact"]
    assert (impact["verifiedDays"], impact["verified"], impact["estimated"]) == (5, 30, 70)
    assert (impact["effectiveRate"], impact["missed"], impact["savedMinutes"]) == (66.67, 1, 175)
    saved = f"&end={week['dates']['to']}&revision={week['revision']}"
    assert admin.api("GET", path+"WEEK"+saved)["report"] == week["report"]
    reader.api("POST", path+"WEEK", status=403)
    month = admin.api("GET", path+"MONTH")["report"]
    item = next(r for r in month["stock"]["manual"] if r["sku"] == "TR-REVIEW")
    assert item["cover"] == 9 and item["gap"] == 30
    assert any(r.get("turnoverDays") == 5 for r in month["current"]["performance"])
    products = admin.api("GET", "/products")
    pid = next(p["id"] for p in products if p["sku"] == "TR-080" and p["shop_id"] == "us")
    endpoint = f"/products/{pid}/sites"
    visible = reader.api("GET", endpoint)
    assert [p["shop_id"] for p in visible["sites"]] == ["us"] and visible["total"] == 256
    reader.api("PUT", endpoint, json={"revision": 1, "pools": {}}, status=403)
    view = admin.api("GET", endpoint)
    assert view["total"] == 272 and view["poolCount"] == 3, view["issues"]
    gb = next(p["id"] for p in view["sites"] if p["shop_id"] == "west-gb")
    foreign = User("admin", password, tenant="forest")
    foreign.call("GET", "/api/w/forest"+endpoint, status=404)
    groups = admin.api("GET", "/shops/us/experiments/comparison?productId="+pid)
    pair = next(r for r in groups if r["campaign"] == "9002")
    assert len(pair["ids"]) >= 2 and pair["incremental"] == len(pair["ids"])*8 and pair["incrementalCost"] == 7.5
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page()
        page.goto(BASE)
        sign_in(page, "admin", password)
        page.get_by_role("link", name="经营分析", exact=True).click()
        area = page.get_by_role("region", name="周月经营复盘")
        expect(area).to_contain_text("尺寸不符" if 25 in rates.values() else "TR-REVIEW")
        expect(area).to_contain_text("节省 175 分钟")
        expect(area).to_contain_text("商家核实收益 US$30.00")
        area.get_by_role("button", name="每月库存").click()
        expect(area).to_contain_text("到货前预计缺口 30 件")
        expect(area).to_contain_text("占比变化 -4 个百分点")
        area.get_by_text("维护本店同义词", exact=False).click()
        button = area.get_by_role("button", name="填入归并建议 · TR-GROUP · 拉链卡顿")
        button.click()
        expect(area.get_by_label("归并规则", exact=True)).to_have_value("拉链卡住=拉链卡顿")
        page.set_viewport_size({"width": 390, "height": 844})
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth+1")
        page.goto(f"{BASE}/#/voyage/products/{pid}")
        page.get_by_text("跨实验效果对比", exact=True).click()
        expect(page.get_by_text("每笔新增订单成本", exact=False).first).to_be_visible()
        sites = page.get_by_role("region", name="跨站刊登与共享库存")
        expect(sites).to_contain_text("授权范围去重可售 272 件")
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth+1")
        sites.get_by_role("button", name="打开本站商品档案").click()
        expect(page).to_have_url(f"{BASE}/#/voyage/products/{gb}")
        expect(sites).to_contain_text("授权范围去重可售 272 件")
        browser.close()
    print("周月复盘、等期退货、实验比较、同款共享库存、店铺及企业隔离和手机布局通过")


if __name__ == "__main__":
    main()
