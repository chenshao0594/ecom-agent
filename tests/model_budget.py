"""Exercise policy versions, independent per-tenant budgets, usage and rollback without a provider key."""
import os
from playwright.sync_api import sync_playwright, expect
from pilot import BASE, User, setting, provision
from workspace_ui import sign_in

def main():
    password = setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD")
    platform = User("platform", password)
    member, tenant = provision(platform, "qa-cost")
    path = "/api/platform/usage/" + tenant + "/research"
    member.call("GET", path, status=403)
    assert platform.call("GET", path)["cards"][0]["revision"] == 0
    data = {"quoteId": member.upload("QUOTE", "quotes.csv")["id"],
            "evidenceId": member.upload("EVIDENCE", "evidence.csv")["id"]}
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(locale="zh-CN")
        page.set_default_timeout(7000)
        page.goto(BASE + "/platform")
        sign_in(page, "platform", password)
        page.get_by_role("button", name="资源用量").click()
        page.locator(".record").filter(has_text=tenant).get_by_role("button", name="模型预算与评测").click()
        area = page.get_by_role("region", name="选品模型预算")
        area.get_by_text("固定标注集回归").click()
        area.get_by_role("button", name="运行离线回归").click()
        expect(area).to_contain_text("通过 8 / 8")
        area.get_by_label("分析方式").select_option("REPLAY")
        area.get_by_label("每月上限 USD").fill("0.01")
        area.get_by_role("button", name="发布新版本").click()
        expect(area).to_contain_text("当前 v1")
        task = member.task(**data)["id"]
        hold = member.wait(task, "PAUSED")
        assert "模型预算" in hold["message"] and hold["reserved"] == hold["billed"] == 0
        area.get_by_label("每月上限 USD").fill("0.1")
        area.get_by_role("button", name="发布新版本").click()
        expect(area).to_contain_text("当前 v2")
        member.api("POST", "/tasks/" + task + "/resume")
        report = member.wait(task, "DELIVERED")["report"]
        assert report["analysisRevision"] == 2 and "模拟" in report["method"]
        state = platform.call("GET", path)
        assert 0 < state["used"] < state["reserve"] and state["stats"][0]["held"] == 0
        bill = path + "/bills?engine=REPLAY&month=" + state["month"]
        member.call("GET", bill, status=403)
        entry = platform.call("GET", bill)["ledger"][0]
        assert entry.pop("state") == "SETTLED" and entry["reference"].startswith("demo-")
        platform.call("POST", bill, json={"entries": [entry, entry]}, status=400)
        result = platform.call("POST", bill, json={"entries": [entry]})
        assert platform.call("POST", bill, json={"entries": [entry]}) == result
        platform.call("POST", bill, json={"entries": [{**entry, "usd": 0}]})
        assert platform.call("GET", bill)["rows"][0]["status"] == "费用不符"
        assert platform.call("GET", bill+"&id="+result["id"])["rows"][0]["status"] == "一致"
        assert platform.call("GET", bill.replace("REPLAY","LIVE"))["history"] == []
        usage = next(r for r in platform.call("GET", "/api/platform/usage") if r["id"] == tenant)
        assert usage["model_input"] == usage["model_output"] == 0
        line = report["items"][0]["candidate"]["line"]
        grade = f"/tasks/{task}/grades/{line}"
        body = {"revision":0, "approved":False, "reason":"初评证据不足"}
        member.api("PUT", f"/tasks/{task}/grades/9999", json=body, status=400)
        member.api("PUT", grade, json=body)
        member.api("PUT", grade, json=body, status=409)
        member.api("PUT", grade, json={**body, "revision":1, "approved":True,"reason":"复核报价后认可"})
        assert len(member.api("GET","/tasks/"+task)["grades"]) == 2
        score = platform.call("GET", path)["stats"][0]
        assert score["graded"] == score["accepted"] == 1 and "reason" not in score
        area.get_by_role("button", name="刷新用量").click()
        expect(area).to_contain_text("人工认可 1 / 1")
        expect(area).to_contain_text("交付率 100.0%")
        area.get_by_role("button", name="回退至 v0").click()
        expect(area).to_contain_text("当前 v3")
        page.set_viewport_size({"width": 390, "height": 900})
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth+1")
        browser.close()
    clean = member.wait(member.task(**data)["id"], "DELIVERED")
    assert clean["report"]["analysisRevision"] == 3 and "模拟" not in clean["report"]["method"]
    assert member.api("GET","/tasks/" + task)["report"] == report
    platform.call("POST", path, json={"expectedRevision": 1, "restore": 0}, status=409)
    print("通过模型上限暂停、释放额度、模拟计量、按版本评测、回退、权限与历史报告核验")

if __name__ == "__main__":
    main()
