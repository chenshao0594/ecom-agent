"""From a signed seller diagnosis to a dated follow-up, using a new isolated demo tenant."""
from datetime import datetime, timedelta
import os
from uuid import uuid4
from zoneinfo import ZoneInfo

from playwright.sync_api import expect, sync_playwright
from pilot import BASE, PASSWORD, User, provision, setting
from tiktok_sync import completed
from workspace_ui import sign_in


def main():
    platform = User("platform", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"))
    member, tenant = provision(platform, "qa-follow")
    day = datetime.now(ZoneInfo("America/Los_Angeles")).date() - timedelta(days=1)
    root = "/shops/us/tiktok"
    conn = member.api("PUT", root, json={"mode": "DEMO", "startDate": str(day - timedelta(days=1)), "scheduled": False})["id"]
    base = root + "/" + conn
    run = member.api("POST", base + "/runs", json={"requestId": str(uuid4())})["id"]
    completed(member, base, run)
    url = base + "/analytics/PRODUCTS"
    report = member.api("POST", url + f"?start={day}&end={day}")["id"]
    detail = url + "/7001/insights"
    revision = member.api("POST", detail + "?report=" + report + "&metric=NBFR")["revision"]
    target = f"{BASE}/#/{tenant}/sync/{conn}~PRODUCTS~{report}~7001~{revision}~NBFR/us"
    due = str(day + timedelta(days=4))
    create = {"metric":"NBFR", "revision":revision, "index":0, "due":due, "note":"抽查包装"}
    member.api("POST", detail + "/follow", json={**create, "due":str(day)}, status=400)
    member.api("POST", detail + "/follow", json={**create, "index":20}, status=400)
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(viewport={"width":390,"height":844}, locale="zh-CN")
        errors = []
        page.on("pageerror", lambda exc: errors.append(str(exc)))
        page.goto(BASE)
        sign_in(page, tenant, PASSWORD)
        page.goto(target)
        product = page.get_by_role("region",name="商品表现",exact=True)
        expect(product).to_contain_text("退货退款原因 商品破损")
        product.get_by_role("button",name="建立复查").first.click()
        product.get_by_label("改进计划").fill("抽查包装")
        product.get_by_label("计划复查日").fill(due)
        product.get_by_role("button",name="保存复查计划").click()
        expect(product).to_contain_text("已加入商品问题复查")
        board = page.get_by_role("region",name="商品问题复查")
        expect(board).to_contain_text("抽查包装")
        page.goto(BASE + "/#/" + tenant + "/home")
        page.get_by_role("link",name="商品问题 · 1 项待复查").click()
        expect(board).to_contain_text(due)
        board.get_by_role("button",name="登记处理").click()
        board.get_by_label("复查说明").fill("完成包装抽检")
        board.get_by_role("button",name="完成复查").click()
        expect(board).to_contain_text("完成包装抽检")
        board.get_by_role("button",name="重新打开").click()
        board.get_by_label("复查说明").fill("再次跟进物流")
        board.get_by_role("button",name="确认重开").click()
        expect(board).to_contain_text("再次跟进物流")
        board.get_by_role("button",name="处理历史").click()
        expect(board.locator("article")).to_have_count(3)
        assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
        board.get_by_role("button",name="查看原诊断").first.click()
        expect(product).to_contain_text("退货退款原因 商品破损")
        page.goto(BASE + "/#/" + tenant + "/tasks")
        usage = page.get_by_role("region", name="操作用量")
        usage.get_by_label("操作类型").select_option("followups")
        row = usage.get_by_role("button",name="完成商品复查")
        expect(row).to_contain_text("0 Token")
        expect(row).to_contain_text("耗时")
        row.click()
        expect(board.locator("article")).to_have_count(1)
        expect(board).to_contain_text("v2 · 完成包装抽检")
        expect(board).not_to_contain_text("再次跟进物流")
        page.reload()
        expect(board).to_contain_text("v2 · 完成包装抽检")
        board.get_by_role("button",name="处理历史").click()
        expect(board.locator("article")).to_have_count(3)
        assert not errors, errors
        browser.close()
    viewer = User(tenant, PASSWORD)
    viewer.base = "/api/w/" + tenant
    viewer.api("POST", detail + "/follow", json=create, status=409)
    issues = base + "/analytics/issues"
    row, = viewer.api("GET",issues)["rows"]
    assert row["revision"] == 3 and row["order_id"].startswith("T") and row["sku"]=="8101"
    action = {"action":"RESOLVE", "revision":1, "note":"复查完成"}
    viewer.api("POST",issues+"/"+row["id"],json=action,status=409)
    viewer.api("POST",issues+"/"+row["id"],json={**action,"revision":3})
    assert not viewer.api("GET","/overview")["syncAlerts"]["issues"]
    # Keep the same login while changing the new button permissions and shop scope.
    login = "staff-" + uuid4().hex[:8]
    viewer.api("POST", "/members", json={"login":login,"password":PASSWORD,"role":"OPERATOR","shopIds":["us"]})
    staff = User(login, PASSWORD, tenant=tenant)
    staff.base = viewer.base
    uid = staff.system("GET","/auth/get-permission-info")["user"]["id"]
    role = viewer.system("POST","/role/create",json={"name":"售后核查","code":"after_sale","status":0,"sort":3})
    menus = {m["permission"]:m["id"] for m in viewer.system("GET","/menu/simple-list")}
    def grant(*names):
        ids = [menus["ecom:sync:"+n] for n in ("query","performance","reviews",*names)]
        viewer.system("POST","/permission/assign-role-menu", json={"roleId":role,"menuIds":ids})
    grant()
    viewer.system("POST","/permission/assign-user-role", json={"userId":uid,"roleIds":[role]})
    assert staff.api("GET", issues+"?filter=RESOLVED")["rows"][0]["revision"] == 4
    task = {"revision":4, "action":"REOPEN", "due":due, "note":"核对退货原因"}
    target = issues+"/"+row["id"]
    staff.api("POST",target,json=task,status=403)
    viewer.api("POST",detail+f"/returns?report={report}&sourceRevision={revision}")
    link = detail+"?report="+report+"&metric=RETURNS"
    log = "/operations/analytics?shop=us"
    staff.api("GET",link,status=403)
    assert not any(r.get("metric")=="RETURNS" for r in staff.api("GET",log)["rows"])
    grant("returns","followup")
    assert len(staff.api("GET",link)["data"]["entries"]) == 2
    assert any(r.get("metric")=="RETURNS" for r in staff.api("GET",log)["rows"])
    staff.api("POST",target,json=task)
    grant()
    staff.api("POST",target,json={**action,"revision":5},status=403)
    staff.api("GET",link,status=403)
    viewer.api("PUT","/members/"+login+"/shops",json={"shops":[]})
    staff.api("GET","/operations/followups?shop=us",status=404)
    staff.api("GET",issues,status=404)
    viewer.api("POST",target,json={**action,"revision":5})
    print("复查来源、工作台提醒、完成和重开、版本跳转、移动端、动态授权和同令牌撤权通过")


if __name__ == "__main__":
    main()
