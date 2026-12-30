"""One lease per report dimension, actual scheduler, report dedup and stop on disconnection."""
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo
import time
import os
from playwright.sync_api import sync_playwright, expect
from pilot import BASE, PASSWORD, User, provision, setting
from workspace_ui import sign_in

pw = setting("DEMO_PASSWORD")
user, tenant = provision(User("platform",setting("PLATFORM_PASSWORD") or pw),"qa-reports")
shop = "/shops/us/tiktok"
key = user.api("PUT",shop,json={"mode":"DEMO","startDate":"2026-01-01","scheduled":False})["id"]
path = shop+"/"+key
reports = [path+"/analytics/"+k for k in ("PRODUCTS","VIDEOS","SKUS","LIVES","LIVE_MARKETING","LIVE_AFFILIATE")]
today = datetime.now(ZoneInfo("America/Los_Angeles")).date()
begin = (today-timedelta(days=2)).isoformat()
user.api("PUT",reports[-1]+"/schedule?enabled=true&source=EXPORT",status=400)
user.api("PUT",reports[-1]+"/schedule?enabled=true&from="+today.isoformat(),status=400)
user.api("PUT",reports[-1]+"/schedule?enabled=true&from="+(today-timedelta(days=32)).isoformat(),status=400)
reader = User("voyage-reader",pw,tenant="voyage")
reader.call("GET","/api/w/voyage"+reports[0]+"/schedule",status=403)
user.api("PUT",path+"/analytics/REVIEWS/schedule?enabled=true",status=400)
for url in reports:
    assert user.api("GET",url+"/schedule")["state"]=="OFF"
    suffix="&from="+begin if url==reports[-1] else ""
    assert user.api("PUT",url+"/schedule?enabled=true"+suffix)["state"]=="WAITING"
    user.api("PUT",url+"/schedule?enabled=true",status=409)
until=time.monotonic()+65
while time.monotonic()<until:
    jobs=[user.api("GET",url+"/schedule") for url in reports]
    assert all(j["state"]!="PAUSED" for j in jobs),jobs
    if all(j["last_report"] for j in jobs) and jobs[-1]["target_day"]==today.isoformat():
        break
    time.sleep(1)
else:
    raise AssertionError(jobs)
for url,job in zip(reports,jobs):
    result = user.api("GET",url)
    assert job["state"]=="WAITING" and job["next_at"] and job["last_report"]==result["id"]
    if url.endswith("SKUS"):
        assert result["stock"]["bySku"]=={}
    day=result["data"]["start"]
    assert day==result["data"]["end"] and result["data"]["rows"]
    assert datetime.fromisoformat(job["target_day"])-datetime.fromisoformat(day)==timedelta(days=1)
    assert user.api("POST",url+"?start="+day+"&end="+day)["id"]==result["id"]
    history=user.api("GET",url)["history"]
    assert len(history)==(2 if url==reports[-1] else 1)
    if url==reports[-1]:
        assert history[-1]["begins"]==begin
        user.api("GET",reports[-2]+"?id="+job["last_report"],status=404)
assert user.api("PUT",reports[0]+"/schedule?enabled=false")["state"]=="STOPPED"
assert user.api("GET",reports[1]+"/schedule")["state"]=="WAITING"
with sync_playwright() as ctx:
    browser=ctx.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
    page=browser.new_page(viewport={"width":390,"height":844})
    page.goto(BASE)
    sign_in(page,tenant,PASSWORD)
    page.get_by_role("link",name="平台同步与对账",exact=True).first.click()
    live=page.get_by_role("region",name="官方账号直播表现")
    live.get_by_role("button",name="打开最近日报").click()
    expect(live).to_contain_text("直播归因 GMV 288 USD")
    live.get_by_role("button",name="停止定时读取").click()
    expect(live).to_contain_text("手动停止")
    live.get_by_label("直播补读起始日").fill(begin)
    live.get_by_role("button",name="开启定时读取").click()
    expect(live.get_by_role("button",name="停止定时读取")).to_be_visible()
    live.get_by_role("button",name="刷新状态").click()
    expect(live.get_by_role("button",name="停止定时读取")).to_be_enabled()
    live.get_by_label("直播账号类型").select_option("LIVE_AFFILIATE")
    affiliate=page.get_by_role("region",name="联盟达人直播表现")
    affiliate.get_by_role("button",name="打开最近日报").click()
    expect(affiliate).to_contain_text("联盟达人 · 打包技巧直播")
    affiliate.get_by_role("button",name="停止定时读取").click()
    expect(affiliate).to_contain_text("手动停止")
    affiliate.get_by_label("直播账号类型").select_option("LIVE_MARKETING")
    marketing=page.get_by_role("region",name="营销账号直播表现")
    expect(marketing.get_by_role("button",name="停止定时读取")).to_be_enabled()
    expect(marketing).to_contain_text("营销账号 · 打包技巧直播")
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    browser.close()
user=User(tenant,PASSWORD)
user.base="/api/w/"+tenant
user.api("DELETE",path)
for url in reports:
    job=user.api("GET",url+"/schedule")
    assert job["state"]=="STOPPED" and job["next_at"] is None
    user.api("PUT",url+"/schedule?enabled=true",status=409)
print("六类自动日报运行、直播逐日补读、单维度防重、手动读取复用、独立停止与连接停用通过")
