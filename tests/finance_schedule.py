"""Exercise both finance job types, exclusively through their public endpoints."""
import time
from pilot import User, provision, setting

pw = setting("DEMO_PASSWORD")
user, tenant = provision(User("platform",setting("PLATFORM_PASSWORD") or pw),"qa-fjobs")
conn = "/shops/us/tiktok"
key = user.api("PUT",conn,json={"mode":"DEMO","startDate":"2026-01-01","scheduled":False})["id"]
path = conn+"/"+key
jobs = path+"/cycles/jobs"
User("voyage-reader",pw,tenant="voyage").call("GET","/api/w/voyage"+jobs,status=403)
user.api("POST",jobs+"?start=2024-01-01&end=2025-01-01",status=400)
rolling = user.api("POST",jobs)["id"]
user.api("POST",jobs,status=409)
hist = user.api("POST",jobs+"?start=2026-01-01&end=2026-03-12")["id"]
until = time.monotonic()+75
while time.monotonic()<until:
    rows = {row["id"]:row for row in user.api("GET",jobs)}
    assert all(r["state"]!="PAUSED" for r in rows.values()),rows
    if rows[hist]["state"]=="DONE" and rows[rolling]["finished"]:
        break
    time.sleep(1)
else:
    raise AssertionError("未完成定时或历史财务任务")
assert rows[hist]["finished"]==3 and rows[rolling]["next_at"]
cycles = user.api("GET",path+"/cycles")["history"]
assert {(r["begins"],r["ends"]) for r in cycles}.issuperset({
    ("2026-01-01","2026-01-31"),("2026-02-01","2026-03-03"),("2026-03-04","2026-03-12")})
user.api("PUT",jobs+"/"+rolling+"?resume=false")
user.api("PUT",jobs+"/"+rolling+"?resume=true",status=409)
user.api("POST",jobs)
user.api("DELETE",path)
assert all(x["state"] in ("DONE","STOPPED") for x in user.api("GET",jobs))
user.api("POST",jobs,status=409)
print("财务定时首轮自动运行、71 天按段无缝补拉、并发防重、停止和撤权通过")
