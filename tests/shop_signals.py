"""Shop-scoped daily merchant exports with revisions, evidence and phone filters."""
import os
from pathlib import Path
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
for kind in ("REVIEWS","KEYWORDS"):
    path=url+kind
    snapshot=user.api("GET",path)
    data=snapshot["data"]
    assert not snapshot["requests"] and len(data["fingerprint"])==64
    day=data["day"]
    source=(Path(__file__).parents[1]/"examples"/("shop-"+kind.lower()+".csv")).read_text()
    csv=source.replace("STORE_ID",conn["remote_id"]).replace("2026-01-01",day)
    body={"day":day,"csv":csv}
    assert user.api("POST",path+"/import",json=body)["id"]==snapshot["id"]
    user.api("POST",path+"/import",json=dict(body,csv=source),status=400)
    user.api("POST",path+"?start="+day+"&end="+day,status=400)
    reader.api("GET",path,status=403)
    reader.api("POST",path+"/import",json=body,status=403)
    other.api("GET",path,status=404)
    if kind=="REVIEWS":
        assert data["groups"][0]["records"]==[2,3] and data["groups"][0]["low"]==2
    else:
        assert data["rows"][0]["acos"]==15 and "conversion" not in data["rows"][2]
        changed=csv.replace("28.80","32.40")
        new=user.api("POST",path+"/import",json=dict(body,csv=changed))["id"]
        assert new!=snapshot["id"] and user.api("GET",path+"?id="+snapshot["id"])["data"]==data
        assert user.api("GET",path)["data"]["rows"][0]["spend"]==32.4
        user.api("POST",path+"/import",json=body)

with sync_playwright() as ctx:
    browser=ctx.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
    page=browser.new_page(viewport={"width":390,"height":844})
    page.goto(BASE)
    sign_in(page,"admin",pw)
    page.get_by_role("link",name="平台同步与对账",exact=True).first.click()
    review=page.get_by_role("region",name="商品评价",exact=True)
    review.get_by_role("button",name="拉链卡顿",exact=False).click()
    expect(review.locator("article")).to_have_count(2)
    review.get_by_label("查找商品或主题").fill("R002")
    expect(review.locator("article")).to_have_count(1)
    expect(review).to_contain_text("CSV 第 3 条")
    keywords=page.get_by_role("region",name="关键词表现")
    expect(keywords).to_contain_text("广告花费占比 15%")
    keywords.get_by_label("仅有花费无成交额").check()
    expect(keywords.locator("article")).to_have_count(1)
    expect(keywords).to_contain_text("zip bag")
    keywords.get_by_label("导入关键词表现").set_input_files({"name":"batch.csv","mimeType":"text/csv","buffer":csv.encode()})
    expect(keywords.locator("article")).to_have_count(3)
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    browser.close()
print("店铺评价与关键词导入、文件去重与修订、跨店隔离、低星主题回溯和手机筛选通过")
