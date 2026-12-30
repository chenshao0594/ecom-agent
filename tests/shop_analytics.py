"""Signed product, video and LIVE performance, shop isolation and mobile filtering."""
import os
from datetime import date, timedelta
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
for kind in ["PRODUCTS", "SKUS", "VIDEOS", "LIVES", "LIVE_MARKETING", "LIVE_AFFILIATE"]:
    path=url+kind
    if kind.startswith("LIVE_"):
        day=reports["LIVES"]["data"]["end"]
        user.api("POST",path+"?start="+day+"&end="+day)
    snapshot = user.api("GET",path)
    assert len(snapshot["requests"])==3
    data = snapshot["data"]
    assert len(data["rows"])==3 and data["zone"]=="America/Los_Angeles"
    query = "?start="+data["start"]+"&end="+data["end"]
    receipt=user.api("POST",path+query)
    assert receipt["id"]==snapshot["id"] and receipt["reused"]
    assert len(receipt["requests"])==3 and set(snapshot["requests"]).isdisjoint(receipt["requests"])
    assert user.api("GET",path+"?id="+snapshot["id"])["requests"]==snapshot["requests"]
    user.api("POST",path+"?start=2026-01-01&end=2026-03-01",status=400)
    other.api("GET",path,status=404)
    reader.api("GET",path,status=403)
    reader.api("POST",path+query,status=403)
    reports[kind]=snapshot

user.api("GET",url+"PRODUCTS?id="+reports["VIDEOS"]["id"],status=404)
skus=reports["SKUS"]
assert skus["data"]["rows"][0]["product"]=="7001" and skus["data"]["rows"][0]["gmv"]==360
assert "items" not in skus["data"]["rows"][2]
stock=skus["stock"]["bySku"]
assert stock["8101"]["available"]==256 and stock["8101"]["warehouses"]==2
assert stock["8103"]["available"]==0
rows=reports["PRODUCTS"]["data"]["rows"]
assert rows[0]["ctr"]==8.33 and rows[0]["cart"]==24 and "ctr" not in rows[2]
def inspect(kind, item):
    path = url + kind + "/" + item + "/insights?report=" + reports[kind]["id"]
    reader.api("GET", path, status=403)
    reader.api("POST", path, status=403)
    other.api("GET", path, status=404)
    other.api("POST", path, status=404)
    user.api("POST", path.replace("/" + item + "/", "/999999/"), status=400)
    first = user.api("POST", path)
    receipt = user.api("POST", path)
    assert receipt["reused"] and first["revision"] == receipt["revision"] and first["request"] != receipt["request"]
    snapshot = user.api("GET", path + "&revision=" + str(first["revision"]))
    assert snapshot["mode"] == "DEMO" and snapshot["detail"]["request_id"] != receipt["request"]
    return snapshot["data"]

path=url+"SCORES"
reports["SCORES"]=user.api("GET",path)
assert len(reports["SCORES"]["requests"])==3
a,b,c=reports["SCORES"]["data"]["rows"]
assert a["score"]==4.6 and a["share"]==0.75 and b["orders"]==25 and c.get("score") is None
assert user.api("POST",path+"/current")["reused"]
reader.api("POST",path+"/current",status=403)
other.api("GET",path,status=404)
user.api("GET",path+"?id="+reports["PRODUCTS"]["id"],status=404)
user.api("PUT",path+"/schedule?enabled=true",status=400)
score = inspect("PRODUCTS", "7001")
assert inspect("SCORES","7001")==score
assert score["ONRR"]["value"] == 1.2 and score["PRR"]["target"] == 95
assert score["NBFR"].get("value") is None
assert inspect("PRODUCTS", "7003") == {}
def diagnosis(item,metric):
    link=url+"PRODUCTS/"+item+"/insights?report="+reports["PRODUCTS"]["id"]+"&metric="+metric
    reader.api("GET",link,status=403)
    other.api("POST",link,status=404)
    run=user.api("POST",link)
    retry=user.api("POST",link)
    assert retry["reused"] and retry["requests"]!=run["requests"]
    snapshot=user.api("GET",link+"&revision="+str(retry["revision"]))
    assert "omitted" not in str(snapshot)
    return snapshot

negative=diagnosis("7001","ONRR")
assert [i["value"] for i in negative["data"]["issues"]]==["2","1"]
assert len(negative["detail"]["requests"])==2 and len(negative["evidence"])==1
nbfr = diagnosis("7001","NBFR")
assert nbfr["data"]["issues"][0]["value"]=="商品破损"
base=url+"PRODUCTS/7001/insights"
returns=base+"/returns?report="+reports["PRODUCTS"]["id"]+"&sourceRevision="+str(nbfr["detail"]["revision"])
reader.api("POST", returns, status=403)
other.api("POST", returns, status=404)
reader.api("GET",url+"issues",status=403)
other.api("GET",url+"issues",status=404)
receipt=user.api("POST",returns)
assert len(receipt["requests"])==2 and user.api("POST",returns)["reused"]
snapshot=user.api("GET",base+"?metric=RETURNS&report="+reports["PRODUCTS"]["id"])
assert len(snapshot["data"]["entries"])==2 and snapshot["data"]["source"]["unmatched"]==1
assert "omitted" not in str(snapshot) and "T-NotSynced" not in str(snapshot)
assert diagnosis("7002","ONRR")["data"]=={"issues":[],"noData":False}
assert diagnosis("7003","NBFR")["data"]["noData"]
user.api("POST",url+"VIDEOS/6001/insights?report="+reports["VIDEOS"]["id"]+"&metric=NBFR",status=400)
user.api("POST", url+"PRODUCTS/7001/insights?report="+reports["VIDEOS"]["id"], status=404)

assert inspect("VIDEOS", "6001") == ["packing cubes", "旅行收纳"]
assert inspect("VIDEOS", "6002") == []
user.api("POST", url+"VIDEOS/6001/insights?report="+reports["PRODUCTS"]["id"], status=404)

sessions=reports["LIVES"]["data"]["rows"]
assert sessions[0]["gmv"]==288 and sessions[0]["orders"]==12 and sessions[0]["comments"]==72
assert sessions[0]["ctr"]==8.33 and sessions[0]["end"]-sessions[0]["start"]==3600
assert not reports["LIVES"]["data"]["creators"] and "ctr" not in sessions[2]
marketing=reports["LIVE_MARKETING"]
affiliate=reports["LIVE_AFFILIATE"]
for result in [marketing,affiliate]:
    assert "demo-private" not in str(result) and "demo-host" not in str(result)
    assert all(row["id"].startswith("local-") for row in result["data"]["rows"])
    user.api("GET",url+"LIVES?id="+result["id"],status=404)
user.api("GET",url+"LIVE_MARKETING?id="+affiliate["id"],status=404)
user.api("POST",url+"LIVE_AFFILIATE?start=1970-01-01&end=1970-01-01",status=400)
assert all("comments" in row and "likes" in row for row in marketing["data"]["rows"])
assert all("comments" not in row and "likes" not in row for row in affiliate["data"]["rows"])
assert any("views" not in row and "ctr" not in row for row in affiliate["data"]["rows"])
top = reports["VIDEOS"]["data"]["creators"][0]
assert top["id"]=="C1" and top["videos"]==2 and top["gmv"]==270 and top["orders"]==9
# Read a different day and then re-read the original. Each execution has a distinct receipt.
today=reports["SKUS"]["data"]["start"]
prior=(date.fromisoformat(today)-timedelta(days=1)).isoformat()
old=user.api("POST",url+"SKUS?start="+prior+"&end="+prior)["id"]
user.api("POST",url+"SKUS?start="+today+"&end="+today)
user.api("POST",url+"SKUS?start="+today+"&end="+today)
usage="/operations/analytics?shop=us"
reader.api("GET",usage,status=403)
log=user.api("GET",usage)["rows"]
sku_reads=[r for r in log if r["step"]=="SKUS"]
assert sku_reads[0]["run_id"]!=sku_reads[1]["run_id"] and sku_reads[0]["target"]==sku_reads[1]["target"]
assert sku_reads[2]["target"]==conn["id"]+"~SKUS~"+old
assert all(r["elapsed_ms"]>=0 for r in log)
assert not any(conn["id"] in r["target"] for r in other.api("GET",usage)["rows"])
with sync_playwright() as pwctx:
    browser=pwctx.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
    page=browser.new_page(viewport={"width":390,"height":844})
    page.goto(BASE)
    sign_in(page,"admin",pw)
    page.get_by_role("link",name="平台同步与对账",exact=True).first.click()
    board=page.get_by_role("region",name="全店商品评分")
    board.get_by_role("button",name="读取全店评分").click()
    expect(board).to_contain_text("沿用原版本")
    board.get_by_label("低分优先").check()
    expect(board.locator("article").first).to_contain_text("3.1 / 5")
    expect(board.locator("article").last).to_contain_text("未出分")
    board.get_by_label("筛选评分商品或编号").fill("压缩")
    expect(board.locator("article")).to_have_count(1)
    expect(board).to_contain_text("占比 75%")
    skus=page.get_by_role("region",name="SKU 表现",exact=True)
    skus.get_by_label("筛选 SKU 或商品编号").fill("7001")
    expect(skus.locator("article")).to_have_count(1)
    expect(skus).to_contain_text("SKU 8101")
    expect(skus).to_contain_text("可售 256 件")
    expect(skus).to_contain_text("GMV 360 USD")
    products=page.get_by_role("region",name="商品表现",exact=True)
    expect(products).to_contain_text("点击率 —")
    products.get_by_label("筛选商品编号").fill("7001")
    expect(products.locator("article")).to_have_count(1)
    products.get_by_text("商品评分与评价指标",exact=True).click()
    products.get_by_role("button",name="读取商品评分",exact=True).click()
    expect(products).to_contain_text("订单差评率 1.2%")
    expect(products).to_contain_text("单项得分 4.1 / 5")
    expect(products).to_contain_text("权重 35%")
    expect(products).to_contain_text("非买家原因退货退款率 未提供")
    expect(products).to_contain_text("数据未变，复用历史版本")
    products.get_by_label("商品诊断类型").select_option("ONRR")
    products.get_by_role("button",name="读取差评诊断").click()
    expect(products).to_contain_text("星级 2")
    expect(products).to_contain_text("已匹配")
    products.get_by_label("只看未匹配").check()
    expect(products).to_contain_text("显示 1 / 2 条")
    expect(products).to_contain_text("T-NotSynced")
    products.get_by_label("商品诊断类型").select_option("NBFR")
    products.get_by_role("button",name="读取退货退款诊断").click()
    expect(products).to_contain_text("退货退款原因 商品破损")
    products.get_by_role("button",name="查询已匹配订单的售后单").click()
    after=page.get_by_role("region",name="订单售后单")
    expect(after).to_contain_text("查询 1 笔订单 · 返回 2 张售后单")
    expect(after).to_contain_text("已完成退款")
    after.get_by_label("售后单状态").select_option("RETURN_OR_REFUND_REQUEST_CANCEL")
    expect(after.locator(".inset")).to_have_count(1)
    expect(after.locator(".inset")).to_contain_text("申请已取消")
    after.get_by_role("button",name="查看退货退款诊断").click()
    expect(products).to_contain_text("退货退款原因 商品破损")
    videos=page.get_by_role("region",name="视频与达人表现")
    videos.get_by_text("按达人汇总",exact=False).first.click()
    expect(videos).to_contain_text("GMV 270 USD")
    videos.get_by_label("按达人筛选").select_option("C1")
    expect(videos.locator("article")).to_have_count(2)
    videos.get_by_label("搜索视频、标题或关联商品").fill("7002")
    expect(videos.locator("article")).to_have_count(1)
    expect(videos).to_contain_text("行李箱空间实测")
    videos.get_by_text("视频看后搜关键词", exact=True).click()
    videos.get_by_role("button", name="读取视频关键词", exact=True).click()
    expect(videos).to_contain_text("packing cubes")
    expect(videos).to_contain_text("旅行收纳")
    expect(videos).to_contain_text("数据未变，复用历史版本")
    videos.get_by_label("搜索视频、标题或关联商品").fill("6002")
    expect(videos.locator("article")).to_have_count(1)
    videos.get_by_text("视频看后搜关键词", exact=True).click()
    expect(videos).to_contain_text("尚未配置看后搜关键词")
    live=page.get_by_role("region",name="官方账号直播表现")
    live.get_by_label("搜索直播场次或标题").fill("打包技巧")
    expect(live.locator("article")).to_have_count(1)
    expect(live).to_contain_text("直播归因 GMV 288 USD")
    expect(live).to_contain_text("观看 780 · 点赞 195 · 评论 72")
    live.get_by_label("直播账号类型").select_option("LIVE_MARKETING")
    marketing=page.get_by_role("region",name="营销账号直播表现")
    expect(marketing.locator("article")).to_have_count(3)
    expect(marketing).to_contain_text("营销账号 · 打包技巧直播")
    marketing.get_by_label("直播账号类型").select_option("LIVE_AFFILIATE")
    affiliate=page.get_by_role("region",name="联盟达人直播表现")
    expect(affiliate).to_contain_text("联盟达人 · 打包技巧直播")
    expect(affiliate).to_contain_text("观看 未提供 · 点赞 未提供 · 评论 未提供")
    expect(affiliate).not_to_contain_text("营销账号 · 打包技巧直播")
    with page.expect_response(lambda r: "/analytics/LIVE_AFFILIATE?" in r.url and r.request.method=="POST") as read:
        affiliate.get_by_role("button",name="读取联盟达人直播表现").click()
    assert read.value.ok
    expect(affiliate.get_by_label("直播账号类型")).to_be_enabled()
    expect(affiliate).to_contain_text("数据未变，沿用原版本")
    affiliate.get_by_text("查看平台请求记录",exact=False).first.click()
    expect(affiliate).to_contain_text("AFFILIATE_ACCOUNTS")
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    def records():
        page.goto(BASE+"/#/voyage/tasks")
        panel=page.get_by_role("region",name="操作用量")
        panel.get_by_label("操作类型").select_option("analytics")
        return panel

    row=records().get_by_role("button",name="SKU 表现").filter(has_text=prior).first
    expect(row).to_contain_text("0 Token")
    expect(row).to_contain_text("耗时")
    row.click()
    expect(skus.get_by_label("版本历史")).to_have_value(old)
    records().get_by_role("button",name="单品评分 7001").first.click()
    expect(products).to_contain_text("订单差评率 1.2%")
    expect(products.get_by_label("筛选商品编号")).to_have_value("7001")
    records().get_by_role("button",name="差评诊断 7001").first.click()
    expect(products).to_contain_text("星级 2")
    expect(products.get_by_label("商品诊断类型")).to_have_value("ONRR")
    sale=records().get_by_role("button",name="售后单查询 7001").first
    expect(sale).to_contain_text("0 Token")
    expect(sale).to_contain_text("耗时")
    sale.click()
    expect(after).to_contain_text("已完成退款")
    expect(products.get_by_label("商品诊断类型")).to_have_value("RETURNS")
    records().get_by_role("button",name="联盟达人直播表现").first.click()
    expect(affiliate.get_by_label("直播账号类型")).to_have_value("LIVE_AFFILIATE")
    expect(affiliate).to_contain_text("联盟达人 · 打包技巧直播")
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    browser.close()
print("全店评分、SKU 表现和分仓库存、商品/视频/直播报表、权限、用量记录精确跳转及手机筛选通过")
