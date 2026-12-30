"""Exercise policy versions, independent per-tenant budgets, usage and rollback without a provider key."""
import os
import re
import time
from uuid import uuid4
from playwright.sync_api import sync_playwright, expect
from pilot import BASE, User, setting, provision, PASSWORD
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
        member.call("GET",path+"/industry",status=403)
        area.get_by_text("企业行业标注集").click()
        area.get_by_role("button",name="运行合成行业样例").click()
        expect(area).to_contain_text("行业样本通过 1 / 2")
        expect(area).to_contain_text("人工 collar · 规则 leash")
        original=platform.call("GET",path+"/industry")["id"]
        platform.call("GET","/api/platform/usage/forest/research/industry?id="+original,status=404)
        assert platform.call("POST",path+"/industry",json={"previous":original})["id"]==original
        platform.call("POST",path+"/industry",json={"csv":"broken"},status=400)
        area.get_by_text("固定标注集回归").click()
        area.get_by_role("button", name="运行离线回归").click()
        expect(area).to_contain_text("通过 20 / 20")
        expect(area).to_contain_text("宠物用品 2 / 2")
        area.get_by_label("分析方式").select_option("REPLAY")
        area.get_by_label("每月上限 USD").fill("0.01")
        area.get_by_role("button", name="发布新版本").click()
        expect(area).to_contain_text("当前 v1")
        trial = {"engine":"REPLAY","revision":1,"requestId":str(uuid4())}
        member.call("POST",path+"/trials",json=trial,status=403)
        platform.call("POST",path+"/trials",json=trial,status=409)
        task = member.task(**data)["id"]
        hold = member.wait(task, "PAUSED")
        assert "模型预算" in hold["message"] and hold["reserved"] == hold["billed"] == 0
        area.get_by_label("每月上限 USD").fill("0.1")
        area.get_by_role("button", name="发布新版本").click()
        expect(area).to_contain_text("当前 v2")
        member.api("POST", "/tasks/" + task + "/resume")
        report = member.wait(task, "DELIVERED")["report"]
        assert report["analysisRevision"] == 2 and "模拟" in report["method"]
        row = member.api("GET", "/operations?shop=us&task="+task)["rows"][0]
        assert row["engine"] == "REPLAY" and row["input_units"] > 0 and row["output_units"] > 0
        assert row["elapsed_ms"] >= 0 and row["task_id"] == task
        masked = platform.call("GET", path.removesuffix("/research") + "/operations")["rows"][0]
        assert not masked.get("goal") and not masked.get("owner_login") and masked["task_id"] == task
        state = platform.call("GET", path)
        assert 0 < state["used"] < state["reserve"] and state["stats"][0]["held"] == 0
        bill = path + "/bills?engine=REPLAY&month=" + state["month"]
        member.call("GET", bill, status=403)
        project = bill.replace("/bills?", "/bills/project?")
        member.call("POST",project,status=403)
        feed=bill.replace("/bills?", "/bills/requests?")
        member.call("POST",feed,status=403)
        loaded=platform.call("POST",feed)
        assert loaded==platform.call("POST",feed)
        assert platform.call("GET",bill)["history"][0]["source_digest"]
        costs = platform.call("POST",project)
        assert platform.call("POST",project)==costs
        report_cost = platform.call("GET",project)["statement"]
        assert report_cost["amount"]==0.005 and report_cost["settled"]==state["used"]
        entry = platform.call("GET", bill)["ledger"][0]
        assert entry.pop("state") == "SETTLED" and entry["reference"].startswith("demo-")
        platform.call("POST", bill, json={"entries": [entry, entry]}, status=400)
        result = platform.call("POST", bill, json={"entries": [entry]})
        assert platform.call("POST", bill, json={"entries": [entry]}) == result
        platform.call("POST", bill, json={"entries": [{**entry, "usd": 0}]})
        diff = platform.call("GET", bill)
        assert diff["rows"][0]["status"] == "费用不符"
        note = {"reference":entry["reference"], "revision":0, "reviewed":True, "note":"核实供应商赠送额度"}
        review = path+"/bills/"+diff["id"]+"/review"
        member.call("PUT",review,json=note,status=403)
        platform.call("PUT",path+"/bills/"+result["id"]+"/review",json=note,status=400)
        platform.call("PUT",review,json=note)
        platform.call("PUT",review,json=note,status=409)
        platform.call("PUT",review,json={**note,"revision":1,"reviewed":False})
        assert len(platform.call("GET",bill)["reviews"])==2
        assert platform.call("GET",path)["used"]==state["used"]
        assert platform.call("GET", bill+"&id="+result["id"])["rows"][0]["status"] == "一致"
        assert platform.call("GET", bill.replace("REPLAY","LIVE"))["history"] == []
        platform.call("POST",path+"/trials",json=trial,status=409)
        trial["revision"] = 2
        first = platform.call("POST", path+"/trials", json=trial)
        assert first[0]["meter_state"] == "SETTLED" and len(first)==1
        assert first[0]["input_units"] > 0 and first[0]["elapsed_ms"] >= 0
        assert platform.call("POST",path+"/trials",json=trial)==first
        assert platform.call("GET",path)["used"] > state["used"]
        assert len(platform.call("GET",bill)["ledger"]) == 2
        area.get_by_text("版本评测与费用").click()
        area.get_by_role("button", name=re.compile("^运行模拟计量评测")).click()
        expect(area.locator("summary").filter(has_text="通过 20 / 20")).to_have_count(2)
        area.get_by_text("核对模型供应商账单",exact=True).click()
        tokens=bill.replace("/bills?", "/bills/tokens?")
        member.call("POST",tokens,status=403)
        record=platform.call("POST",tokens)
        assert platform.call("POST",tokens)==record
        platform.call("GET",tokens.replace(tenant,"forest")+"&id="+record["id"],status=404)
        assert platform.call("GET",tokens.replace("REPLAY","LIVE"))["history"]==[]
        days=platform.call("GET",tokens)["report"]["days"]
        assert sum(d["requests"] for d in days)==3 and sum(d["pending"] for d in days)==0
        assert days[0]["provider"]=={"input":100,"output":30,"cached":40,"requests":1}
        area.get_by_text("每日 Token 核对",exact=True).click()
        area.get_by_role("button",name="核对模拟用量").click()
        expect(area).to_contain_text("含缓存 40")
        day=next(d["date"] for d in days if any(r.get("task")==task for r in d["runs"]))
        area.locator("summary").filter(has_text=day+" · 需核对").click()
        link_target=area.get_by_role("link",name="查看任务结果 "+task[:8])
        assert link_target.get_attribute("href").endswith("/"+tenant+"/tasks/"+task)
        with page.context.expect_page() as target_popup:
            link_target.click()
        destination=target_popup.value
        expect(destination.get_by_label("企业简称",exact=True)).to_have_value(tenant)
        destination.close()
        eval_day=next(d["date"] for d in days if any(r["run"]==trial["requestId"] for r in d["runs"]))
        if eval_day!=day:
            area.locator("summary").filter(has_text=eval_day+" · 需核对").click()
        area.get_by_role("button",name="查看评测 "+trial["requestId"][:8]).click()
        expect(area).to_contain_text("本次评测通过 20 / 20")
        area.get_by_text("每日 Token 核对",exact=True).click()
        area.get_by_text("供应商项目月费",exact=True).click()
        area.get_by_role("button",name="读取并核对项目月费").click()
        expect(area).to_contain_text("供应商 0.005 USD")
        area.get_by_role("button",name="读取用量明细").click()
        expect(area).to_contain_text("1 笔待核查")
        area.get_by_label("模型费用复核依据").fill("按请求号复查账单")
        area.get_by_role("button",name="复核费用差异").click()
        expect(area).to_contain_text("0 笔待核查")
        area.get_by_label("模型费用复核依据").fill("等待供应商新账单")
        area.get_by_role("button",name="重新打开差异").click()
        expect(area).to_contain_text("1 笔待核查")
        area.get_by_role("button",name="模拟评测回执中断").click()
        csv=area.get_by_label("模拟回执明细").input_value()
        endpoint = "/api/platform/usage/alerts"
        member.call("GET", endpoint, status=403)
        member.call("POST", endpoint+"/scan", status=403)
        member.call("POST", endpoint+"/test", status=403)
        alerts = page.get_by_role("region", name="运行告警")
        alerts.get_by_label("告警企业简称").fill(tenant)
        alerts.get_by_text("自动值班规则",exact=True).click()
        alerts.get_by_label("值班告警类别").select_option("QUEUE")
        alerts.get_by_role("button",name="载入值班规则").click()
        expect(alerts).to_contain_text("未启用 v0")
        alerts.get_by_label("首接账号").fill("platform")
        alerts.get_by_role("button",name="发布值班规则").click()
        expect(alerts).to_contain_text("已启用 v1")
        rule={"tenant":tenant,"category":"QUEUE","revision":0,"handler":"platform","enabled":True,"minutes":15}
        member.call("POST",endpoint+"/duty",json=rule,status=403)
        platform.call("POST",endpoint+"/duty",json=rule,status=409)
        platform.call("POST",endpoint+"/duty",json={**rule,"revision":1,"backup":"platform"},status=400)
        alerts.get_by_role("button",name="停用值班规则").click()
        expect(alerts).to_contain_text("未启用 v2")
        alerts.get_by_role("button", name="立即检查").click()
        expect(alerts).to_contain_text("模型用量待核账（模拟） · 1 项")

        def delivered(count):
            deadline = time.monotonic()+40
            while time.monotonic()<deadline:
                view=platform.call("GET",endpoint+"?tenant="+tenant+"&history=true")
                assert view["demo"] and view["enabled"]
                rows=[r for r in view["rows"] if r["category"]=="METER_TEST" and r["is_current"]]
                assert not any(r["delivery"]=="FAILED" for r in rows),rows
                if len(rows)==1 and rows[0]["amount"]==count and rows[0]["delivery"]=="DELIVERED":
                    assert rows[0]["status_code"]==202 and rows[0]["sent_at"] and "destination" not in rows[0]
                    return rows[0]
                time.sleep(.25)
            raise AssertionError(view)

        event=delivered(1)
        # The demo only has one platform administrator. Simulate a failed first assignment
        # in the two list responses around the real manual assignment, leaving writes untouched.
        def unavailable(route):
            response = route.fetch()
            data = response.json()
            for row in data["rows"]:
                if row["id"] == event["id"]:
                    row.update(duty_revision=1, duty_state="UNAVAILABLE")
            route.fulfill(response=response, json=data)
        page.route("**/api/platform/usage/alerts?*", unavailable, times=2)
        alerts.get_by_role("button", name="刷新告警").click()
        expect(alerts).to_contain_text("首接时账号不可用，请人工分派")
        member.call("POST",endpoint+"/"+event["id"]+"/ack",json={"note":"拒绝越权"},status=403)
        assignment=endpoint+"/"+event["id"]+"/assign"
        duty={"assignee":"platform","minutes":15,"version":0}
        member.call("POST",assignment,json=duty,status=403)
        platform.call("POST",assignment,json={**duty,"assignee":tenant},status=400)
        platform.call("POST",assignment,json={**duty,"minutes":0},status=400)
        alerts.get_by_label("值班平台账号").fill("platform" if setting("PLATFORM_PASSWORD") else "admin")
        alerts.get_by_label("响应时限（分钟）").fill("15")
        alerts.get_by_role("button",name="分派告警",exact=True).click()
        expect(alerts).to_contain_text("分派给 platform")
        expect(alerts).to_contain_text("已人工分派")
        expect(alerts).not_to_contain_text("请人工分派")
        platform.call("POST",assignment,json=duty,status=409)
        platform.call("POST",endpoint+"/"+event["id"]+"/ack",json={"note":"旧版本"},status=409)
        alerts.get_by_label("告警跟进说明").fill("对照回执核账")
        alerts.get_by_role("button",name="确认告警").click()
        expect(alerts).to_contain_text("对照回执核账")
        platform.call("POST",endpoint+"/"+event["id"]+"/ack",json={"note":"不能重复确认"},status=409)
        platform.call("POST",endpoint+"/"+event["id"]+"/retry",status=409)
        alerts.get_by_role("button",name="测试告警投递").click()
        expect(alerts).to_contain_text("本机模拟接收端已接收 · HTTP 202")
        key=csv.splitlines()[1].split(",")[0]
        area.get_by_label("供应商 CSV 明细").fill(csv)
        area.get_by_role("button",name="核对并留档").click()
        local=area.locator("article").filter(has_text=key)
        local.get_by_label("选择同一请求的回执").select_option(key)
        local.get_by_label("模型费用复核依据").fill("核对唯一请求编号及原费率")
        snapshot=platform.call("GET",bill)
        assert platform.call("POST",tokens)!=record
        assert sum(d["pending"] for d in platform.call("GET",tokens)["report"]["days"])==1
        assert platform.call("GET",tokens+"&id="+record["id"])["report"]["days"]==days
        before=platform.call("GET",path)["used"]
        link=path+"/bills/"+snapshot["id"]+"/recover"
        body={"local":key,"provider":key,"note":"已复核"}
        member.call("POST",link,json=body,status=403)
        platform.call("POST",link,json={**body,"provider":"wrong"},status=400)
        ref,inputs,outputs,_=csv.splitlines()[1].split(",")
        forged={"reference":ref,"input":int(inputs),"output":int(outputs),"usd":"0.9"}
        mismatch=platform.call("POST",bill,json={"entries":[forged]})["id"]
        platform.call("POST",path+"/bills/"+mismatch+"/recover",json=body,status=409)
        assert platform.call("GET",path)["used"]==before
        page.once("dialog",lambda d:d.accept())
        local.get_by_role("button",name="核验并补记费用").click()
        expect(local).to_contain_text("已补记")
        assert platform.call("GET",path)["used"]<before
        platform.call("POST",endpoint+"/scan")
        closed=delivered(0)
        assert closed["revision"]==event["revision"]+1 and closed["id"]!=event["id"]
        alerts.get_by_label("包含历史和恢复记录").check()
        expect(alerts).to_contain_text("已恢复")
        expect(alerts).to_contain_text("对照回执核账")
        print("平台告警按企业发现、投递、确认、恢复及越权拦截通过")
        platform.call("POST",link,json=body,status=409)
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
        area.get_by_role("button", name="用本样本运行模拟计量评测").click()
        expect(area).to_contain_text("企业样本 · v2 · 模拟计量 · 通过 1 / 2")
        sample_trial = next(t for t in platform.call("GET", path+"/trials") if t.get("sample_id") == original)
        platform.call("POST",path+"/trials",json={**trial,"requestId":sample_trial["run_id"]},status=409)
        platform.call("POST",path+"/trials",json={**trial,"requestId":str(uuid4()),"sampleId":str(uuid4())},status=404)
        page.locator(".record").filter(has_text=tenant).get_by_role("button", name="操作记录", exact=True).click()
        records = page.get_by_role("region",name="操作用量")
        records.get_by_label("操作类型").select_option("trials")
        custom = records.get_by_role("button",name="企业标注集").first
        expect(custom).to_contain_text("模拟 Token")
        custom.click()
        expect(records).to_contain_text("本次评测通过 1 / 2")
        member.call("GET",path.removesuffix("/research")+"/operations/trials",status=403)
        platform.call("GET","/api/platform/usage/forest/operations/trials/"+sample_trial["run_id"],status=404)
        records.get_by_label("操作类型").select_option("tasks")
        with page.context.expect_page() as popup:
            records.get_by_role("button", name="查看任务结果").first.click()
        detail = popup.value
        expect(detail.get_by_label("企业简称",exact=True)).to_have_value(tenant)
        detail.get_by_label("账号",exact=True).fill(tenant)
        detail.get_by_label("密码",exact=True).fill(PASSWORD)
        detail.get_by_role("button",name="登录",exact=True).click()
        expect(detail.get_by_role("heading",name="选品报告")).to_be_visible()
        expect(detail).to_have_url(f"{BASE}/#/{tenant}/tasks/{task}")
        detail.close()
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
