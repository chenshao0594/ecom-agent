"""Approve the destination shop's own draft through a linked site, including stale-link rejection."""
import os
from uuid import uuid4
from pilot import User, setting, BASE
from controlled_actions import proposal, approve
from workspace_ui import sign_in
from playwright.sync_api import sync_playwright, expect

password = setting("DEMO_PASSWORD")
admin = User("admin",password)
admin.base="/api/w/voyage"
sites={v["shop_id"]:v for v in admin.api("GET","/products") if v["sku"]=="TR-080"}
source=sites["us"]["id"]
destination=sites["west-gb"]["id"]
actions="/shops/west-gb/actions"
source_link="/products/"+source+"/sites"
def order(origin):
    token=str(uuid4().int % 1000000000 + 1000000000)
    return proposal("PUBLISH","79"+token,skuId="89"+token,productId=destination,
                    listingChecks="英国站类目及图片核查，审批后执行",crossSource=origin)
admin.api("POST",actions,json=order(destination),status=409)
admin.api("POST",actions,json=order(str(uuid4())),status=404)
old=actions+"/"+admin.api("POST",actions,json=order(source))["id"]
link=admin.api("GET",source_link)["link"]
assert not link["allocation"].get("SHARED")
admin.api("PUT",source_link+"/allocation",json={"revision":link["revision"],"pool":"SHARED","units":1})
try:
    approve(admin,old)
    assert admin.api("GET",old)["state"]=="STALE"
finally:
    admin.api("PUT",source_link+"/allocation",json={"revision":link["revision"]+1,"pool":"SHARED","units":0})
target=actions+"/"+admin.api("POST",actions,json=order(source))["id"]
record=admin.api("GET",target)
assert record["proposed"]["crossSource"]==source and record["proposed"]["title"]==sites["west-gb"]["draft"]["title"]
admin.api("POST",target+"/execute",status=409)
approve(admin,target)
admin.api("POST",target+"/execute")
assert admin.api("GET",target)["state"]=="CONFIRMED"
admin.api("GET",target.replace("/west-gb/","/us/"),status=404)
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
    page=browser.new_page(viewport={"width":390,"height":844})
    page.goto(BASE)
    sign_in(page,"admin",password)
    expect(page.get_by_role("heading",name="运营工作台",exact=True)).to_be_visible()
    page.goto(BASE+"/#/voyage/products/"+source)
    section=page.get_by_role("region",name="跨站刊登与共享库存")
    check = section.get_by_role("region",name="跨站准备检查")
    expect(check).to_contain_text("1 / 1 份目标档案可进入申请")
    expect(section).to_contain_text("新建草稿币种 GBP")
    check.get_by_role("button",name="只看待处理目标").click()
    expect(section.get_by_role("button",name="跨站刊登到",exact=False)).to_have_count(0)
    check.get_by_role("button",name="显示全部站点").click()
    section.get_by_role("button",name="跨站刊登到",exact=False).click()
    expect(page.get_by_label("当前店铺")).to_have_value("west-gb")
    expect(page.get_by_label("操作类型")).to_have_value("PUBLISH")
    expect(page.get_by_label("商品档案")).to_have_value(destination)
    expect(page.get_by_label("商品档案")).to_be_disabled()
    page.get_by_label("操作类型").select_option("CREATE_DRAFT")
    expect(page.get_by_label("币种",exact=True)).to_have_value("GBP")
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    page.goto(BASE+"/#/voyage/products/"+destination)
    page.reload()
    expect(page.get_by_label("当前店铺")).to_have_value("west-gb")
    expect(section).to_be_visible()
    page.get_by_label("当前店铺").select_option("us")
    expect(page).to_have_url(BASE+"/#/voyage/products")
    expect(page.get_by_role("heading",name="商品中心",exact=True)).to_be_visible()
    expect(page.get_by_label("当前店铺")).to_have_value("us")
    browser.close()
print("跨站同款校验、来源变更拦截、英国站草稿独立审批与查回、手机跳转和币种通过")
