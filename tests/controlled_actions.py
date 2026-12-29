"""Exercise single-action approvals and their independent receivers in an isolated local stack."""
import csv
import io
import os
from concurrent.futures import ThreadPoolExecutor
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright
from pilot import BASE, PASSWORD, SUFFIX, User, provision, setting, subscription
from workspace_ui import sign_in

ENDPOINT = "/shops/us/actions"


def proposal(kind, target, **fields):
    return {"requestId": str(uuid4()), "kind": kind, "mode": "DEMO", "objectId": target,
            "validMinutes": 120, "reason": "核对经营操作与独立接收方", **fields}


def create(user, form):
    return ENDPOINT + "/" + user.api("POST", ENDPOINT, json=form)["id"]


def approve(user, path, status=200):
    return user.api("POST", path + "/approve", json={"version": 1, "note": "已核对本次原值与范围"}, status=status)


def invite(user, name, role):
    login = name + "-" + SUFFIX
    user.api("POST", "/members", json={"login": login, "password": PASSWORD, "role": role, "shopIds": ["us"]})
    result = User(login, PASSWORD, tenant=user.base.split('/')[-1])
    result.base = user.base
    return result


def supplier_receipt(user, path, **values):
    template = user.api("GET", path + "/receipt-template.csv").text
    row = next(csv.DictReader(io.StringIO(template)))
    row.update(outcome="CONFIRMED", reference="SUP-9001")
    row.update(values)
    buffer = io.StringIO()
    writer = csv.DictWriter(buffer, fieldnames=row)
    writer.writeheader()
    writer.writerow(row)
    return buffer.getvalue().encode()


def browser_workflow(user, tenant, purchase):
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(viewport={"width": 1360, "height": 900}, locale="zh-CN")
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.goto(BASE)
        sign_in(page, tenant, PASSWORD)
        expect(page.get_by_role("heading", name="运营工作台", exact=True)).to_be_visible()
        page.goto(f"{BASE}/#/{tenant}/actions")
        page.get_by_role("button", name="新建申请").click()
        page.get_by_label("操作类型").select_option("AD_BUDGET")
        page.get_by_label("拟调整日预算").fill("165")
        page.get_by_label("申请原因").fill("复核后调整日预算")
        page.get_by_role("button", name="读取原值并提交审批").click()
        expect(page.get_by_role("heading", name="广告日预算 · 9001")).to_be_visible()
        page.get_by_label("处理说明").fill("核对上限及广告账号")
        page.get_by_role("button", name="批准本次操作").click()
        page.get_by_role("button", name="执行已批准操作").click()
        expect(page.get_by_role("heading", name="经营效果复盘")).to_be_visible()
        page.get_by_label("复盘证据来源").fill("测试活动日报")
        page.get_by_label("实际结果").fill("预算已调为 165 美元，订单效果待下次复查")
        page.get_by_role("button", name="保存经营复盘").click()
        expect(page.get_by_text("已复盘", exact=True).first).to_be_visible()
        reviewed = user.api("GET", ENDPOINT + "/" + page.url.rsplit("/", 1)[1])
        assert reviewed["state"] == "REVIEWED" and reviewed["events"][-2]["evidence"]["values"]["amount"] == "165"
        page.goto(f"{BASE}/#/{tenant}/tasks")
        usage = page.get_by_role("region", name="操作用量")
        usage.get_by_label("操作类型").select_option("actions")
        entry = usage.get_by_role("button", name="采购下单").filter(has_text=purchase.rsplit("/",1)[1][:8])
        expect(entry).to_contain_text("0 Token")
        entry.click()
        with page.expect_download() as download:
            page.get_by_role("link", name="下载采购单 CSV").click()
        assert download.value.suggested_filename.startswith("order-")
        page.get_by_label("导入接收方回执").set_input_files(
            {"name": "supplier.csv", "mimeType": "text/csv", "buffer": supplier_receipt(user, purchase)})
        page.get_by_role("button", name="核对并登记回执").click()
        expect(page.get_by_role("heading", name="经营效果复盘")).to_be_visible()
        page.set_viewport_size({"width": 390, "height": 844})
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
        page.goto(f"{BASE}/#/{tenant}/diagnosis")
        page.get_by_label("效率统计起始日").fill("2026-10-20")
        page.get_by_label("效率统计截止日").fill("2026-10-21")
        page.get_by_role("button", name="查询经营效率").click()
        expect(page.get_by_text("9.33%", exact=True)).to_be_visible()
        expect(page.get_by_text("0.2857 次", exact=True)).to_be_visible()
        page.get_by_text("核对 2 条日报来源").click()
        expect(page.get_by_role("link", name="原件第 3 行")).to_be_visible()
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
        assert not errors, errors
        browser.close()


def main():
    platform = User("admin", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"), "platform")
    admin, tenant = provision(platform, "qa-actions")
    other, _ = provision(platform, "qa-action-other")
    operator = invite(admin, "action-op", "OPERATOR")
    viewer = invite(admin, "action-reader", "VIEWER")
    quote, evidence = admin.upload("QUOTE", "quotes.csv")["id"], admin.upload("EVIDENCE", "evidence.csv")["id"]
    job = admin.task(quoteId=quote, evidenceId=evidence)
    admin.wait(job["id"], "DELIVERED")
    product = next(p for p in admin.api("GET", "/products") if p["sku"] == "TR-080")["id"]
    admin.api("PUT", "/products/" + product + "/draft", json={"title": "Packing cubes set",
              "description": "Six fabric bags", "checks": "类目和主图已核对", "expectedVersion": 0})
    spec = {"category":"5001", "imageUri":"demo/bag", "warehouse":"701", "kilograms":0.5}
    form = proposal("CREATE_DRAFT", product, productId=product, amount=30, currency="USD",
                    draftSpec=spec, listingChecks="已核对主图和类目")
    draft = create(operator, form)
    operator.api("POST", draft+"/execute", status=409)
    approve(admin, draft)
    operator.api("POST", draft+"/execute")
    operator.api("POST", draft+"/execute")
    saved = admin.api("GET", draft)
    assert saved["state"] == "CONFIRMED", saved["events"][-1]["note"]
    created = saved["events"][-1]["evidence"]["values"]
    assert created["status"] == "DRAFT" and created["operationId"] == saved["id"]
    assert saved["proposed"]["inventory"] == "0"
    operator.api("POST", ENDPOINT, json={**form,"requestId": str(uuid4())},status=409)
    preview = "/shops/us/actions/listing-preview"
    check = operator.api("POST", preview, json={"mode":"DEMO","objectId":created["productId"],
                         "skuId":created["skuId"],"productId":product})
    assert not check["passed"] and "面料" in check["checks"]
    second = next(p["id"] for p in admin.api("GET", "/products") if p["sku"] == "TR-112")
    admin.api("PUT", "/products/"+second+"/draft", json={"title":"Travel kit", "description":"Travel bag", "checks":"检查包装"})
    lost = create(operator, proposal("CREATE_DRAFT", second, productId=second, amount=25, currency="USD",
                  draftSpec={**spec,"imageUri":"demo/lost-draft"}, listingChecks="已核对"))
    approve(admin, lost)
    operator.api("POST", lost+"/execute")
    state = admin.api("GET", lost)
    assert state["state"] == "UNCERTAIN"
    for status, outcome, reference in [(400,"NO_EFFECT","799500"), (409,"CONFIRMED",created["productId"]), (200,"CONFIRMED","799500")]:
        admin.api("POST", lost+"/receipt",data={"version":state["revision"]}, status=status,
                  files={"file":("recovered.csv",supplier_receipt(admin,lost,outcome=outcome,reference=reference),"text/csv")})
    assert admin.api("GET", lost)["state"] == "CONFIRMED"
    print("单规格建稿、禁止重复提交、缺项预检、丢回执后拒绝错单及找回草稿通过")
    query = {"mode": "DEMO", "objectId": "7997", "skuId": "8997", "productId": product}
    viewer.api("POST", preview, json=query, status=403)
    other.api("POST", preview, json=query, status=404)
    expired = operator.api("POST", preview, json={**query,"objectId":"7996","skuId":"8996"})
    assert not expired["passed"] and "已到期" in expired["checks"]
    failed = operator.api("POST", preview, json=query)
    assert not failed["passed"] and "面料" in failed["checks"] and "质检单" in failed["checks"]
    operator.api("POST", "/shops/us/actions", json=proposal("PUBLISH","7997",skuId="8997",productId=product,
                 listingChecks="手填说明不能绕过缺失项"), status=409)
    good = operator.api("POST", preview, json={**query, "objectId": "7901", "skuId": "8901"})
    assert "DEMO-TEST-2" in good["verification"]
    revoked = operator.api("POST",preview,json={**query,"objectId":"7994","skuId":"8994"})
    assert not revoked["passed"] and "已撤销" in revoked["checks"]
    operator.api("POST", "/shops/us/actions", json=proposal("PUBLISH","7994",skuId="8994",productId=product,
                 listingChecks="撤销资质不可发布"), status=409)
    assert good["passed"] and good["category"] == "5001" and len(good["request"].split(" / ")) == 3
    price = proposal("PRICE", "7001", skuId="8101", productId=product, amount="32", currency="USD")
    path = create(operator, price)
    assert create(operator, price) == path
    operator.api("POST", ENDPOINT, json={**price, "amount": "40"}, status=409)
    operator.api("POST", path + "/execute", status=409)
    approve(operator, path, 403)
    viewer.api("POST", ENDPOINT, json=price, status=403)
    other.api("GET", path, status=404)
    assert admin.api("GET", path)["before_data"]["values"]["amount"] == "30"
    later = create(admin, {**price, "requestId": str(uuid4()), "amount": "35"})
    approve(admin, path)
    approve(admin, later, 409)
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda actor: actor.api("POST", path + "/execute"), [operator, admin]))
    result = admin.api("GET", path)
    assert result["state"] == "CONFIRMED" and result["events"][-1]["evidence"]["values"]["amount"] == "32"
    assert [e["state"] for e in result["events"]].count("SENDING") == 1
    approve(admin, later)
    operator.api("POST", later + "/execute")
    assert admin.api("GET", later)["state"] == "STALE"
    listing = create(operator, proposal("PUBLISH", "7901", skuId="8901", productId=product, listingChecks="核实类目图片、资质"))
    assert "total" not in admin.api("GET", listing)["timing"]
    approve(admin, listing)
    operator.api("POST", listing + "/execute")
    published = viewer.api("GET", listing)
    assert published["state"] == "CONFIRMED" and published["events"][-1]["evidence"]["values"]["title"] == "Packing cubes set"
    assert published["before_data"]["values"]["status"] == "DRAFT"
    report = admin.api("GET", listing)
    assert report["proposed"]["sourceTask"] == job["id"]
    assert report["proposed"]["manualChanges"] == "0" and report["proposed"]["trackedFrom"] == "1"
    clocks = report["timing"]
    segments = ("research", "preparation", "approval", "executionWait", "verification")
    assert 0 <= clocks["total"] - sum(clocks[k] for k in segments) <= 4
    for target, expected in (("7998", "SUBMITTED"), ("7999", "NO_EFFECT")):
        attempt = create(operator, proposal("PUBLISH", target, skuId="8" + target[1:], productId=product, listingChecks="核对审核样例"))
        approve(admin, attempt)
        operator.api("POST", attempt + "/execute")
        partial = admin.api("GET", attempt)
        assert partial["state"] == expected and "total" not in partial["timing"]
        operator.api("POST", attempt + "/verify")
        assert admin.api("GET", attempt)["state"] == ("CONFIRMED" if target == "7998" else "NO_EFFECT")
    admin.api("POST", ENDPOINT, json={**price, "requestId": str(uuid4()), "mode": "LIVE"}, status=409)
    print("通过：未批准禁止执行、成员与企业隔离、并发调价只提交一次、原值变化停止、草稿发布后查回", flush=True)

    buy = {"productId": product, "supplier": "=Example supplier", "quantity": 100}
    straight = create(operator, proposal("PURCHASE", "DEMO-ERP-100", **buy))
    approve(admin, straight)
    operator.api("POST", straight+"/execute")
    assert admin.api("GET", straight)["state"] == "CONFIRMED"
    remote = create(operator, proposal("PURCHASE", "DEMO-LOST-REPLY-100", **buy))
    approve(admin, remote)
    operator.api("POST", remote + "/execute")
    assert admin.api("GET", remote)["state"] == "UNCERTAIN"
    operator.api("POST", remote + "/execute")
    assert any(i["id"] == remote.rsplit("/", 1)[1] for i in admin.api("GET", "/overview")["actionInbox"])
    operator.api("POST", remote + "/verify")
    confirmed = admin.api("GET", remote)
    assert confirmed["state"] == "CONFIRMED" and confirmed["submit_ref"] is None
    assert confirmed["events"][-1]["evidence"]["values"]["operationId"] == confirmed["id"]
    assert [e["state"] for e in confirmed["events"]].count("SENDING") == 1
    purchase = create(operator, proposal("PURCHASE", "PO-200", mode="DOCUMENT", **buy))
    approve(admin, purchase)
    operator.api("POST", purchase + "/execute")
    record = admin.api("GET", purchase)
    assert record["state"] == "SUBMITTED" and record["proposed"]["total"] == "800"
    csv_order = next(csv.DictReader(io.StringIO(admin.api("GET", purchase + "/order.csv").text)))
    assert csv_order["approved_by"] == tenant and csv_order["supplier"] == "'=Example supplier"
    admin.api("POST", purchase + "/receipt", data={"version": record["revision"]},
              files={"file": ("wrong.csv", supplier_receipt(admin, purchase, total="801"), "text/csv")}, status=400)
    assert admin.api("GET", purchase)["state"] == "SUBMITTED"
    print("通过：回执丢失后按原操作号独立核验，采购单保留报价、起订量、币种，金额有差异时拒收回执", flush=True)

    batch = admin.upload("PERFORMANCE", "performance.csv")["id"]
    params = {"from": "2026-10-20", "to": "2026-10-21"}
    report = viewer.api("GET", "/shops/us/performance", params=params)[0]
    assert (report["conversion"], report["averageInventory"], report["turnoverDays"]) == (9.33, 1050, 7)
    assert report["sources"][1]["material_id"] == batch
    assert other.api("GET", "/shops/us/performance", params=params) == []
    browser_workflow(admin, tenant, purchase)
    plan_id = "qa-action-" + SUFFIX
    platform.call("PUT", "/api/platform/packages/" + plan_id,
                  json={"name": "禁用采购-" + SUFFIX, "active": True, "capabilities": ["research", "diagnosis", "execution"]})
    platform.call("PUT", "/api/platform/workspaces/" + tenant, json=subscription(tenant, packageId=plan_id))
    assert "PURCHASE" not in admin.api("GET", ENDPOINT)["modes"]
    admin.api("GET", purchase, status=403)
    platform.call("PUT", "/api/platform/packages/" + plan_id, json={"name": "仅广告审批-" + SUFFIX, "active": True,
                  "capabilities": ["execution"]})
    index = admin.api("GET", ENDPOINT)
    assert set(index["modes"]) == {"AD_BUDGET"} and all(r["kind"] == "AD_BUDGET" for r in index["rows"])
    admin.api("GET", listing, status=403)
    print("通过：桌面审批改预算及复盘、移动端回执与效率报表、指标来源行、撤销采购套餐授权", flush=True)


if __name__ == "__main__":
    main()
