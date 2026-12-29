"""Run against an isolated local Compose project. All account operations use the simulator."""
import os
import time
from datetime import datetime, timedelta
from uuid import uuid4
from zoneinfo import ZoneInfo

from playwright.sync_api import expect, sync_playwright

from controlled_actions import approve, create, invite, proposal
from pilot import BASE, PASSWORD, ROOT, User, provision, setting
from tiktok_sync import completed
from workspace_ui import sign_in


def upload(user, kind, csv):
    return user.api("POST", "/materials", data={"shop": "us", "kind": kind},
                    files={"file": ("check.csv", csv, "text/csv")})["id"]


def products(user, other, viewer, day):
    shop = "/shops/us"
    policy = {"revision": 1, "positioning": "旅行收纳", "maxMoq": 100, "exclusions": "双层",
              "capital": 2000, "currency": "USD", "marginFloor": 10}
    viewer.api("PUT", shop + "/strategy", json=policy, status=403)
    user.api("PUT", shop + "/strategy", json=policy)
    user.api("PUT", shop + "/strategy", json=policy, status=409)
    assert not other.api("GET", shop + "/strategy")
    task = user.task(quoteId=user.upload("QUOTE", "quotes.csv")["id"],
                     evidenceId=user.upload("EVIDENCE", "evidence.csv")["id"])
    user.api("PUT", shop + "/strategy", json={**policy, "revision": 2, "exclusions": "收纳袋"})
    report = user.wait(task["id"], "DELIVERED")
    assert report["strategy_snapshot"]["revision"] == 1
    item, = report["report"]["items"]
    assert item["candidate"]["sku"] == "TR-080"
    product = item["productId"]
    path = f"{shop}/products/{product}/stage"
    stage = {"revision": 1, "stage": "TRIAL", "goal": "单件贡献至少 3 美元", "constraints": "控制缺货",
             "budget": 500, "currency": "USD", "reviewOn": str(day + timedelta(days=14))}
    other.api("PUT", path, json=stage, status=404)
    user.api("PUT", path, json=stage)
    user.api("PUT", path, json=stage, status=409)
    obs = (ROOT / "examples/observations.csv").read_text().replace("2026-10-21", str(day))
    upload(user, "OBSERVATION", obs)
    trial = {"requestId": str(uuid4()), "productId": product, "campaign": "9001", "source": "TikTok Shop 演示",
             "window": "点击 7 天", "start": str(day), "end": str(day), "currency": "USD", "spend": 60, "attributed": 12,
             "control": {"audience": 1000, "orders": 12, "baselineAudience": 1000, "baselineOrders": 4, "design": "随机留出"},
             "funnel": {"reached": 10000, "clicked": 1000, "added": 100, "purchased": 12}}
    experiments = shop + "/experiments"
    viewer.api("POST", experiments, json=trial, status=403)
    user.api("POST", experiments, json={**trial, "control": {**trial["control"], "baselineOrders": None}}, status=400)
    user.api("POST", experiments, json={**trial, "funnel": {**trial["funnel"], "added": 1200}}, status=400)
    exp = user.api("POST", experiments, json=trial)["id"]
    assert user.api("POST", experiments, json=trial)["id"] == exp
    user.api("POST", experiments, json={**trial, "spend": 1}, status=409)
    other.api("GET", experiments + "/" + exp, status=404)
    other.api("GET", experiments + "/" + exp + "/budget-follow-up", status=404)
    metrics = viewer.api("GET", experiments + "/" + exp)["result"]
    assert [metrics[k] for k in ("attributedCost", "incremental", "incrementalCost", "unitContribution",
                                  "shortage", "needed")] == [5, 8, 7.5, 1.5, 80, 10]
    assert metrics["rates"] == [10, 10, 12] and metrics["advice"] == "暂缓扩大预算"
    assert "liftInterval" not in metrics and any("未确认" in note for note in metrics["reasons"])
    form = proposal("AD_BUDGET", "9001", amount=95, currency="USD", experimentId=exp)
    user.api("POST", "/shops/us/actions", json={**form, "objectId": "9002"}, status=409)
    action = create(user, form)
    assert create(user, form) == action
    assert user.api("GET", action)["proposed"]["experimentId"] == exp
    user.api("PUT", path, json={**stage, "stage": "CLEARANCE", "revision": 2})
    approve(user, action)
    assert user.api("GET", action)["state"] == "STALE"
    assert user.api("GET", experiments + "/" + exp + "/budget-follow-up") == []
    return product


def settlements(user, other, viewer, day):
    binding = {"mode": "DEMO", "startDate": str(day - timedelta(days=1)), "scheduled": False}
    base = "/shops/us/tiktok"
    path = base + "/" + user.api("PUT", base, json=binding)["id"]
    shop = user.api("GET", base)["connections"][0]["remote_id"]
    run = user.api("POST", path + "/runs", json={"requestId": str(uuid4())})["id"]
    completed(user, path, run)
    observation = (ROOT / "examples/tiktok-stock-plan.csv").read_text()
    upload(user, "OBSERVATION", observation.replace("STORE_ID", shop).replace("2026-10-21", str(day)))
    brief = user.api("POST", f"/shops/us/briefs?day={day}")["versions"][0]["payload"]
    stock = next(a for a in brief["actions"] if a["kind"] == "STOCK")
    assert "80 件" in stock["finding"] and "140 USD" in stock["finding"] and "W1" in stock["finding"]
    assert "demo-" in brief["stockRefs"]["TR-080"]
    url = path + "/runs/" + run + "/settlements"
    csv = (ROOT / "examples/tiktok-settlement-book.csv").read_text().replace("STORE_ID", shop)
    csv = csv.replace("2026-01-01", str(day)).replace("20260101", day.strftime("%Y%m%d"))
    form = {"requestId": str(uuid4()), "day": str(day), "bookId": upload(user, "SETTLEMENT_BOOK", csv)}
    viewer.api("POST", url, json=form, status=403)
    wrong = upload(user, "SETTLEMENT_BOOK", csv.replace(shop, "not-this-shop"))
    user.api("POST", url, json={**form, "bookId": wrong}, status=400)
    user.api("POST", url, json={**form, "day": str(day + timedelta(days=1))}, status=400)
    key = user.api("POST", url, json=form)["id"]
    assert user.api("POST", url, json=form)["id"] == key
    detail = url + "/" + key
    other.api("GET", detail, status=404)
    viewer.api("PUT", detail+"/watch", json={"enabled": True}, status=403)
    other.api("PUT", detail+"/watch", json={"enabled": True}, status=404)
    until = time.monotonic() + 45
    while True:
        report = viewer.api("GET", detail)
        if report["batch"]["state"] == "SUCCEEDED":
            break
        assert time.monotonic() < until and "rows" not in report and report["batch"]["state"] in {"QUEUED", "RUNNING"}, report
        time.sleep(.4)
    assert len(user.api("GET", url)) == 1
    assert report["totals"] == [{"currency": "USD", "net": 40, "settled": 2, "costed": 2, "contribution": 8}]
    assert [r["result"] for r in report["rows"]] == ["MATCH", "DIFFERENCE", "UNSETTLED", "BOOK_ONLY"]
    second, = user.api("GET", detail + "?offset=1&size=1")["rows"]
    assert (second["payment"], second["net"], second["difference"]) == (25, 18, -1)
    assert second["request_id"] and second["statements"] and second["book_line"] == 3
    assert not user.api("GET", f"/diagnosis?shop=us&from={day}&to={day}")
    return detail, second["order_id"]


def browser_test(tenant, product):
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(viewport={"width": 1280, "height": 920}, locale="zh-CN")
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.goto(BASE)
        sign_in(page, tenant, PASSWORD)
        expect(page.get_by_role("heading", name="运营工作台", exact=True)).to_be_visible()
        page.goto(f"{BASE}/#/{tenant}/materials")
        page.get_by_label("资料类型").select_option("SALES")
        expect(page.get_by_role("link", name="下载退货修订样例")).to_be_visible()
        page.get_by_label("资料类型").select_option("PERFORMANCE")
        expect(page.get_by_role("link", name="下载运营效果样例")).to_be_visible()
        page.goto(f"{BASE}/#/{tenant}/settings")
        expect(page.get_by_label("品牌与目标客户")).to_have_value("旅行收纳")
        page.goto(f"{BASE}/#/{tenant}/products/{product}")
        page.get_by_role("button", name="更新经营阶段").click()
        page.get_by_label("当前阶段").select_option("TRIAL")
        page.get_by_role("button", name="保存阶段计划").click()
        expect(page.get_by_text("查看 3 次阶段记录")).to_be_visible()
        page.get_by_role("button", name="登记投放实验").click()
        page.get_by_role("button", name="填入对照样例").click()
        page.get_by_role("button", name="保存实验并测算").click()
        expect(page.get_by_label("实验记录")).to_be_visible()
        expect(page.get_by_text("估计新增 8 单", exact=False)).to_be_visible()
        expect(page.get_by_text("新增订单 95% 置信区间", exact=False)).to_be_visible()
        page.set_viewport_size({"width": 390, "height": 844})
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), "商品页溢出"
        page.get_by_role("button", name="带入预算审批").click()
        expect(page.get_by_label("广告活动 ID")).to_have_value("9001")
        expect(page.get_by_label("拟调整日预算")).to_have_value("")
        page.get_by_label("拟调整日预算").fill("95")
        page.get_by_label("申请原因").fill("对照增量成本偏高，先降低预算")
        page.get_by_role("button", name="读取原值并提交审批").click()
        expect(page.get_by_role("heading", name="广告日预算 · 9001")).to_be_visible()
        expect(page.get_by_text("单笔增量成本")).to_be_visible()
        page.get_by_label("处理说明").fill("核对本次模拟广告预算")
        page.get_by_role("button", name="批准本次操作").click()
        page.get_by_role("button", name="执行已批准操作").click()
        expect(page.get_by_role("heading", name="经营效果复盘")).to_be_visible()
        page.goto(f"{BASE}/#/{tenant}/products/{product}")
        page.get_by_text("预算调整前后对比", exact=True).click()
        page.get_by_role("button", name="核对审批后变化").click()
        expect(page.get_by_text("请等观察期结束后再核对", exact=True)).to_be_visible()
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), "预算跟踪页溢出"
        page.goto(f"{BASE}/#/{tenant}/home")
        page.get_by_role("link", name="卖家结算 · 3 项待核对").click()
        expect(page.get_by_role("heading", name="卖家结算核对")).to_be_visible()
        line = page.locator("details.settlement-line").filter(has_text="净额不符")
        line.locator("summary").click()
        line.get_by_label("结算复查意见").fill("保留原始差额，待卖家核实")
        line.get_by_role("button", name="记录结算复查").click()
        expect(line.get_by_role("button", name="重新打开结算差异")).to_be_visible()
        page.get_by_role("button", name="跟踪结算 30 天").click()
        expect(page.get_by_text("净额调整 1 单", exact=True)).to_be_visible(timeout=30000)
        expect(page.get_by_text("新增结算 1 单", exact=True)).to_be_visible()
        expect(page.get_by_text("结算未变 1 单", exact=True)).to_be_visible()
        changed = page.locator("details.settlement-line").filter(has_text="净额调整")
        changed.locator("summary").click()
        expect(changed).to_contain_text("本次变动 -2 USD")
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), "结算页溢出"
        page.get_by_role("button", name="停止跟踪").click()
        expect(page.get_by_text("已手动停止", exact=True)).to_be_visible()
        page.get_by_role("button", name="查看上次结算").click()
        expect(page.get_by_text("40 USD", exact=True)).to_be_visible()
        assert not errors, errors
        browser.close()


def main():
    platform = User("admin", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"), "platform")
    user, tenant = provision(platform, "qa-cycle")
    other, _ = provision(platform, "qa-cycle-other")
    viewer = invite(user, "cycle-reader", "VIEWER")
    day = datetime.now(ZoneInfo("America/Los_Angeles")).date() - timedelta(days=1)
    user.upload("SALES", "returns.csv")
    user.upload("PERFORMANCE", "operating-impact.csv")
    week = user.api("POST", "/shops/us/period-reviews?cadence=WEEK&end=2025-10-26")["report"]
    assert week["returns"][0]["rate"] == 50
    assert week["current"]["performance"][0]["impact"]["verified"] == -3.5
    product = products(user, other, viewer, day)
    detail, order = settlements(user, other, viewer, day)
    browser_test(tenant, product)
    path, original = detail.rsplit("/", 1)
    follow, first = user.api("GET", path)
    assert follow["previous_id"] == first["id"] == original and first["book_id"] == follow["book_id"]
    result = user.api("GET", path+"/"+follow["id"])
    assert not result["watch"]["enabled"] and result["totals"][0]["net"] == 37
    assert result["rows"][0]["adjustment"] == -2 and result["rows"][2]["net"] == -1
    assert user.api("GET", detail)["rows"][1]["reviews"][0]["state"] == "REVIEWED"
    assert user.api("GET", "/overview")["settlementChecks"][0]["pending"] == 4
    assert not other.api("GET", "/overview")["settlementChecks"]
    user.api("PUT", detail + "/review", params={"order": order},
             json={"version": 0, "state": "OPEN", "note": "旧版复查"}, status=409)
    print("通过店铺策略、商品阶段、广告增量、预算审批失效、签名结算、跨期调整、停止跟踪、复查、企业权限和移动端布局验收")


if __name__ == "__main__":
    main()
