"""Shop-scoped daily merchant exports with revisions, evidence and phone filters."""
import os
import time
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo
from pathlib import Path
from playwright.sync_api import sync_playwright, expect
from pilot import BASE, PASSWORD, User, provision, setting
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
    expected=str(datetime.now(ZoneInfo("America/Los_Angeles")).date()-timedelta(days=1))
    assert snapshot["data"]["day"]==expected
    data=snapshot["data"]
    assert snapshot["mode"]=="DEMO" and not snapshot["requests"] and len(data["fingerprint"])==64
    day=data["day"]
    assert user.api("POST",path+"/delivery?day="+day)["id"]==snapshot["id"]
    reader.api("POST",path+"/delivery?day="+day,status=403)
    other.api("POST",path+"/delivery?day="+day,status=404)
    user.api("POST",path+"/delivery?day=2099-01-01",status=400)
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

# Use a fresh tenant for the scheduled jobs, leaving merchant schedules unchanged.
operator, tenant = provision(User("platform", setting("PLATFORM_PASSWORD") or pw), "qa-signal")
today = datetime.now(ZoneInfo("America/Los_Angeles")).date()
yesterday = today - timedelta(days=1)
first = today - timedelta(days=2)
target = operator.api("PUT", shop, json={"mode":"DEMO", "startDate":str(first), "scheduled":False})["id"]
base = shop + "/" + target + "/analytics/"
paths = [base + kind for kind in ("REVIEWS", "KEYWORDS")]
for path in paths:
    begin = path + "/schedule?enabled=true&source=EXPORT&from="
    operator.api("PUT", begin + str(today - timedelta(days=32)), status=400)
    job = operator.api("PUT", begin + str(first))
    assert job["state"] == "WAITING" and job["target_day"] == str(first)
    operator.api("PUT", begin + str(first), status=409)
until = time.monotonic() + 70
while time.monotonic() < until:
    jobs = [operator.api("GET", path + "/schedule") for path in paths]
    assert all(job["state"] != "PAUSED" for job in jobs), jobs
    if all(job["target_day"] == str(today) and job["last_report"] for job in jobs):
        break
    time.sleep(1)
else:
    raise AssertionError(jobs)
for path, job in zip(paths, jobs):
    archive = operator.api("GET", path)
    assert len(archive["history"]) == 2 and archive["id"] == job["last_report"]
    assert archive["data"]["day"] == str(yesterday) and not archive["requests"]
    assert operator.api("POST", path + "/delivery?day=" + str(yesterday))["id"] == archive["id"]
    operator.api("POST", path + "/schedule/retry", status=409)
    assert operator.api("PUT", path + "/schedule?enabled=false")["state"] == "STOPPED"

# Freeze the two complete months on an isolated shop; corrections cannot mutate a historical report.
monthly = "/shops/us/period-reviews?cadence=MONTH"
ratings = "/shops/us/period-reviews/ratings"
remote = next(x["remote_id"] for x in operator.api("GET", shop)["connections"] if x["id"] == target)
dates = operator.api("GET", monthly)["dates"]


def deliver(day, *rows):
    csv = "shop_id,date,product_id,review_id,stars,topic\n" + "".join(f"{remote},{day},{r}\n" for r in rows)
    return operator.api("POST", paths[0] + "/import", json={"day": day, "csv": csv})["id"]


deliver(dates["priorFrom"], "501,before,2,换色", "501,changed,1,包装", "503,old,2,提手太窄")
saved = deliver(dates["from"], "501,changed,5,颜色很好", "501,after,1,换色", "502,other,1,换色", "503,recent,1,提手偏窄")
assert operator.api("GET", paths[0])["data"]["day"] == str(yesterday)
assert operator.api("GET", paths[0]+"?id="+saved)["data"]["day"] == dates["from"]
archive = operator.api("POST", monthly)
params = dict(end=dates["to"], revision=archive["revision"], connection=target, product="501")
trend = operator.api("GET", ratings, params=params)
assert trend["current"]["sample"] == 2 and trend["previous"]["sample"] == 1 and trend["change"] == -50
assert trend["topics"] == [{"name":"换色", "current":1, "previous":1}]
assert trend["sources"][0]["snapshot"] == saved
assert "ratingArchives" not in reader.api("GET", monthly).get("report", {})
reader.api("GET", ratings, params=params, status=403)
other.api("GET", ratings, params=params, status=404)
deliver(dates["from"], "501,changed,5,颜色很好", "501,after,5,换色", "502,other,1,换色", "503,recent,1,提手偏窄")
corrected = operator.api("POST", monthly)
assert corrected["revision"] > archive["revision"]
assert operator.api("GET", ratings, params=params) == trend
assert operator.api("GET", ratings, params={**params, "revision": corrected["revision"]})["current"]["low"] == 0

with sync_playwright() as ctx:
    browser=ctx.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
    page=browser.new_page(viewport={"width":390,"height":844})
    page.goto(BASE)
    sign_in(page,"admin",pw)
    page.get_by_role("link",name="平台同步与对账",exact=True).first.click()
    review=page.get_by_role("region",name="商品评价",exact=True)
    expect(review).to_contain_text("合成导出文件")
    review.get_by_role("button", name="立即读取商品评价").click()
    expect(review).to_contain_text("商品评价已读取")
    review.get_by_label("按商品编号筛选评价").select_option("7002")
    expect(review.locator("article")).to_have_count(1)
    review.get_by_label("按商品编号筛选评价").select_option("7001")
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
    page.context.close()
    page = browser.new_page(viewport={"width":390,"height":844})
    page.goto(BASE)
    sign_in(page, tenant, PASSWORD)
    page.get_by_role("link",name="平台同步与对账",exact=True).first.click()
    panel = page.get_by_role("region", name="关键词表现")
    panel.get_by_role("button", name="开启投递读取").click()
    panel.get_by_role("button", name="停止投递读取").click()
    expect(panel).to_contain_text("手动停止")
    panel.get_by_role("button", name="打开最近投递报表").click()
    expect(panel).to_contain_text("广告花费占比 15%")
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    page.get_by_role("link",name="经营分析",exact=True).first.click()
    area = page.get_by_role("region",name="周月经营复盘")
    area.get_by_role("button",name="每月库存").click()
    area.get_by_label("复盘版本").select_option(str(archive["revision"]))
    ratings_panel = area.get_by_role("region",name="TikTok Shop 商品评价复盘")
    ratings_panel.get_by_role("button",name="查看评价复盘").click()
    expect(ratings_panel).to_contain_text("低星占比变化 -50 个百分点")
    ratings_panel.get_by_role("button",name="换色 · 本期 1 / 上期 1 条").click()
    expect(ratings_panel).to_contain_text("低星明细 · 2 条")
    ratings_panel.get_by_text("评价 after",exact=False).click()
    expect(ratings_panel.get_by_text("原主题 换色 · CSV 第 3 条",exact=False)).to_be_visible()
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    # Only the latest version can propose a draft. Conflicting edits stay intact.
    area.get_by_label("复盘版本").select_option(str(corrected["revision"]))
    ratings_panel.get_by_role("button", name="查看评价复盘").click()
    ratings_panel.get_by_label("复盘商品编号").select_option("503")
    proposal = ratings_panel.get_by_role("button", name="填入本店词典草稿 · 提手偏窄")
    proposal.click()
    draft = area.get_by_label("归并规则", exact=True)
    expect(draft).to_have_value("提手太窄=提手偏窄")
    draft.fill("提手太窄=人工分类")
    proposal.click()
    expect(area).to_contain_text("未写入")
    expect(draft).to_have_value("提手太窄=人工分类")
    draft.fill("提手太窄=提手偏窄")
    area.get_by_role("button", name="保存规则并重算").click()
    expect(area).to_contain_text("维护本店同义词 · 当前 v1")
    merged = operator.api("GET", monthly)
    latest = {**params, "revision":merged["revision"], "product":"503"}
    details = operator.api("GET", ratings, params=latest)
    assert details["topics"] == [{"name":"提手偏窄","current":1,"previous":1}]
    assert not details["suggestions"] and details["sources"][1]["original"] == "提手太窄"
    assert operator.api("GET", ratings, params={**params, "product":"503"})["suggestions"]
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    browser.close()
print("评价与关键词定时补读、单日读取、文件修订、跨店隔离、低星主题回溯和手机筛选通过")
