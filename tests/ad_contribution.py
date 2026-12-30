"""Isolated local demo. Pass --show to inspect the signed-in product page after the assertions."""
import argparse
import os
from datetime import datetime, timedelta
from uuid import uuid4
from zoneinfo import ZoneInfo

from playwright.sync_api import expect, sync_playwright

from controlled_actions import approve, create, invite, proposal
from operating_cycle import upload
from pilot import BASE, PASSWORD, User, provision, setting
from workspace_ui import sign_in


HEADER = "order_id,sku,spec,market,currency,order_date,revision_at,net_sales,product_cost,logistics,fees,ads,after_sale,quantity,refunded\n"


def main(show):
    platform = User("admin", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"), "platform")
    user, tenant = provision(platform, "qa-profit")
    other, _ = provision(platform, "qa-profit-other")
    reader = invite(user, "profit-reader", "VIEWER")
    day = datetime.now(ZoneInfo("America/Los_Angeles")).date() - timedelta(days=1)
    task = user.task(quoteId=user.upload("QUOTE", "quotes.csv")["id"],
                     evidenceId=user.upload("EVIDENCE", "evidence.csv")["id"])
    items = user.wait(task["id"], "DELIVERED")["report"]["items"]
    product = next(item["productId"] for item in items if item["candidate"]["sku"] == "TR-080")
    base = "/shops/us/tiktok"
    binding = {"mode": "DEMO", "startDate": str(day), "scheduled": False}
    conn = user.api("PUT", base, json=binding)["id"]
    report_id = user.api("POST", f"{base}/{conn}/ads?day={day}")["id"]
    trial = {"requestId": str(uuid4()), "productId": product, "campaign": "9001", "source": "TikTok Shop 演示",
             "window": "点击 7 天", "start": str(day), "end": str(day), "currency": "USD", "spend": 55, "attributed": 2,
             "control": {"audience": 100, "orders": 2, "baselineAudience": 50, "baselineOrders": 1,
                         "design": "同期随机留出，一人一单一件", "randomized": True}}
    experiment = user.api("POST", "/shops/us/experiments", json=trial)["id"]
    endpoint = f"/shops/us/experiments/{experiment}/contribution"
    assigned = {"exposed": ["P1", "P2"], "holdout": ["C1"], "certified": True}
    user.api("POST", endpoint+"/preview", json=assigned, status=409)
    batch = upload(user, "SALES", HEADER +
                   f"P1,TR-080,6件套,US,USD,{day},{day}T18:00:00Z,100,4,3,2,20,1,1,0\n"
                   f"P2,TR-080,6件套,US,USD,{day},{day}T18:00:00Z,60,4,3,2,20,1,1,0\n"
                   f"C1,TR-080,6件套,US,USD,{day},{day}T18:00:00Z,40,4,3,2,0,1,1,0\n")
    reader.api("POST", endpoint+"/preview", json=assigned, status=403)
    other.api("POST", endpoint+"/preview", json=assigned, status=404)
    user.api("POST", endpoint+"/preview", json={**assigned, "holdout": ["P2"]}, status=400)
    result = user.api("POST", endpoint+"/preview", json=assigned)
    calc = result["report"]
    assert calc["demo"] and calc["uncertain"] and calc["daily"][0]["id"] == report_id
    assert {row["material"] for row in calc["orders"]} == {batch}
    assert (calc["spend"], calc["spendDifference"], calc["estimatedContribution"]) == (60, 5, 20)
    save = {"input": assigned, "digest": result["digest"], "revision": result["revision"]}
    reader.api("POST", endpoint, json=save, status=403)
    budget = dict(amount=95, currency="USD", experimentId=experiment)
    before = create(user, proposal("AD_BUDGET", "9001", **budget))
    original = reader.api("GET", before)["proposed"]
    assert original["experimentId"] == experiment
    assert "contributionRevision" not in original
    with sync_playwright() as pw:
        browser = pw.chromium.launch(headless=not show, executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(viewport={"width": 390, "height": 844}, locale="zh-CN")
        errors = []
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(BASE)
        sign_in(page, tenant, PASSWORD)
        expect(page.get_by_role("heading", name="运营工作台", exact=True)).to_be_visible()
        page.goto(f"{BASE}/#/{tenant}/products/{product}")
        expect(page.get_by_text("提交预算申请时会关联该实验最新保存的台账复算版本", exact=False)).to_be_visible()
        page.get_by_text("按销售台账复算实验贡献", exact=True).click()
        page.get_by_label("投放组订单号").fill("P1\nP2")
        page.get_by_label("对照组订单号").fill("C1")
        checkbox = page.get_by_label("已核对随机分组")
        checkbox.check()
        page.get_by_role("button", name="核对订单并复算").click()
        expect(page.get_by_text("台账对照估计 US$20.00")).to_be_visible()
        page.get_by_role("button", name="保存复算记录").click()
        expect(page.get_by_text("已保存 v1 / 1")).to_be_visible()
        approve(user, before)
        assert user.api("GET", before)["state"] == "STALE"
        linked = create(user, proposal("AD_BUDGET", "9001", **budget))
        direct = create(user, proposal("AD_BUDGET", "9001", amount=95, currency="USD"))
        assert reader.api("GET", linked)["proposed"] == original
        assert user.api("POST", endpoint, json=save)["revision"] == 1
        approve(user, linked)
        assert user.api("GET", linked)["state"] == "APPROVED"
        reader.api("GET", endpoint, status=403)
        other.api("GET", endpoint, status=404)
        prior = create(user, proposal("AD_BUDGET", "9001", **budget))
        upload(user, "SALES", HEADER +
               f"P1,TR-080,6件套,US,USD,{day},{day}T19:00:00Z,0,4,3,2,20,1,1,1\n")
        approve(user, prior)
        assert user.api("GET", prior)["state"] == "STALE"
        assert not user.api("GET", endpoint)["current"]
        page.get_by_role("button", name="查看最新复算记录").click()
        expect(page.get_by_text("复算依据已变化", exact=False)).to_be_visible()
        user.api("POST", endpoint, json=save, status=409)
        page.get_by_role("button", name="载入订单重新核对").click()
        expect(checkbox).not_to_be_checked()
        checkbox.check()
        page.get_by_role("button", name="核对订单并复算").click()
        expect(page.get_by_text("台账对照估计 -US$80.00")).to_be_visible()
        page.get_by_role("button", name="保存复算记录").click()
        expect(page.get_by_text("已保存 v2 / 2")).to_be_visible()
        user.api("POST", linked + "/execute")
        assert user.api("GET", linked)["state"] == "STALE"
        approve(user, direct)
        assert user.api("GET", direct)["state"] == "APPROVED"
        user.api("POST", direct + "/cancel", json={"version": 2, "note": "独立预算验证完成"})
        page.get_by_role("button", name="上一版", exact=True).click()
        expect(page.get_by_text("历史版本，仅供追溯")).to_be_visible()
        expect(page.get_by_text("台账对照估计 US$20.00")).to_be_visible()
        page.get_by_role("button", name="查看最新复算记录").click()
        expect(page.get_by_text("台账对照估计 -US$80.00")).to_be_visible()
        page.get_by_text("从匿名分组表核对", exact=True).click()
        rows = [f"{experiment},anon_{i},{'EXPOSED' if i<100 else 'HOLDOUT'},{ {0:'P1',1:'P2',100:'C1'}.get(i,'') }"
                for i in range(150)]
        csv = "experiment_id,participant_key,group,order_id\n" + "\n".join(rows)
        page.get_by_label("匿名分组 CSV").set_input_files({"name":"roster.csv","mimeType":"text/csv","buffer":csv.encode()})
        expect(checkbox).not_to_be_checked()
        checkbox.check()
        page.get_by_role("button", name="核对订单并复算").click()
        expect(page.get_by_text("已核对完整分组表", exact=False)).to_be_visible()
        page.get_by_role("button", name="保存复算记录").click()
        expect(page.get_by_text("已保存 v3 / 3")).to_be_visible()
        archived=user.api("GET",endpoint)
        assert archived["report"]["rosterDigest"] and "anon_" not in str(archived)
        page.get_by_text("订单与花费依据", exact=False).click()
        expect(page.get_by_text("已退款", exact=False)).to_be_visible()
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), "商品页溢出"
        assert not errors, errors
        assert user.api("GET", endpoint+"?revision=1")["report"] == calc
        assert user.api("GET", endpoint)["report"]["estimatedContribution"] == -80
        if show:
            print("演示店铺", tenant, "平台花费只扣一次，退款前估计 20 USD，退款后估计 -80 USD。")
            input("可点击上一版查看原始记录，按回车关闭演示浏览器。")
        browser.close()
    print("广告实验对照复算、分组、退款修订、历史版本、权限和手机宽度验收通过")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--show", action="store_true", help="保留可交互的本地演示浏览器")
    main(parser.parse_args().show)
