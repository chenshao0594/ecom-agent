"""Signed product and video performance, shop isolation and mobile filtering."""
import os
from playwright.sync_api import sync_playwright, expect
from pilot import BASE, User, setting
from workspace_ui import sign_in

pw = setting("DEMO_PASSWORD")
user = User("admin",pw)
reader = User("voyage-reader",pw,tenant="voyage")
other = User("admin",pw,tenant="forest")
user.base = reader.base = "/api/w/voyage"
other.base = "/api/w/forest"
shop = "/shops/us/tiktok"
conn = next(x for x in user.api("GET",shop)["connections"] if x["source_mode"]=="DEMO")
url = shop+"/"+conn["id"]+"/analytics/"
reports = {}
for kind in ["PRODUCTS", "VIDEOS", "LIVES"]:
    path=url+kind
    snapshot = user.api("GET",path)
    assert len(snapshot["requests"])==3
    data = snapshot["data"]
    assert len(data["rows"])==3 and data["zone"]=="America/Los_Angeles"
    query = "?start="+data["start"]+"&end="+data["end"]
    assert user.api("POST",path+query)["id"]==snapshot["id"]
    user.api("POST",path+"?start=2026-01-01&end=2026-03-01",status=400)
    other.api("GET",path,status=404)
    reader.api("GET",path,status=403)
    reader.api("POST",path+query,status=403)
    reports[kind]=snapshot

user.api("GET",url+"PRODUCTS?id="+reports["VIDEOS"]["id"],status=404)
rows=reports["PRODUCTS"]["data"]["rows"]
assert rows[0]["ctr"]==8.33 and rows[0]["cart"]==24 and "ctr" not in rows[2]
sessions=reports["LIVES"]["data"]["rows"]
assert sessions[0]["gmv"]==288 and sessions[0]["orders"]==12 and sessions[0]["comments"]==72
assert sessions[0]["ctr"]==8.33 and sessions[0]["end"]-sessions[0]["start"]==3600
assert not reports["LIVES"]["data"]["creators"] and "ctr" not in sessions[2]
top = reports["VIDEOS"]["data"]["creators"][0]
assert top["id"]=="C1" and top["videos"]==2 and top["gmv"]==270 and top["orders"]==9
with sync_playwright() as pwctx:
    browser=pwctx.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
    page=browser.new_page(viewport={"width":390,"height":844})
    page.goto(BASE)
    sign_in(page,"admin",pw)
    page.get_by_role("link",name="平台同步与对账",exact=True).first.click()
    products=page.get_by_role("region",name="商品表现",exact=True)
    expect(products).to_contain_text("点击率 —")
    products.get_by_label("筛选商品编号").fill("7001")
    expect(products.locator("article")).to_have_count(1)
    videos=page.get_by_role("region",name="视频与达人表现")
    videos.get_by_text("按达人汇总",exact=False).first.click()
    expect(videos).to_contain_text("GMV 270 USD")
    videos.get_by_label("按达人筛选").select_option("C1")
    expect(videos.locator("article")).to_have_count(2)
    videos.get_by_label("搜索视频、标题或关联商品").fill("7002")
    expect(videos.locator("article")).to_have_count(1)
    expect(videos).to_contain_text("行李箱空间实测")
    live=page.get_by_role("region",name="官方账号直播表现")
    live.get_by_label("搜索直播场次或标题").fill("打包技巧")
    expect(live.locator("article")).to_have_count(1)
    expect(live).to_contain_text("直播归因 GMV 288 USD")
    expect(live).to_contain_text("观看 780 · 点赞 195 · 评论 72")
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    browser.close()
print("商品、直播和视频签名分页、跨企业隔离、指标计算、达人汇总、多商品防重复及手机筛选通过")
