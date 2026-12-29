"""Use the seeded QA shop. Change the working dictionary and then restore it."""
from pilot import User, setting

pw = setting("DEMO_PASSWORD")
admin = User("admin", pw)
reader = User("voyage-reader", pw, tenant="voyage")
admin.base = reader.base = "/api/w/voyage"
shop = "/shops/us"
period = shop + "/period-reviews"
monthly = period + "?cadence=MONTH"
old = admin.api("GET", monthly)
end = old["dates"]["to"]
url = period + "/topics?end=" + end
rules = old["dictionary"]
change = {"revision": rules["revision"], "terms": {"尺寸偏小":"尺码问题", "偏紧":"尺码问题"}}
reader.api("PUT", url, json=change, status=403)
admin.api("PUT", url, json={**change, "terms":{"a":"b","b":"a"}}, status=400)
merged = admin.api("PUT", url, json=change)
try:
    admin.api("PUT", url, json=change, status=409)
    items = merged["report"]["feedback"]
    assert any(r["reason"]=="尺码问题" and r["sample"]>=100 and r["sources"][0]["reason"]=="尺寸偏小" for r in items)
    assert admin.api("GET", monthly+"&end="+end+"&revision="+str(old["revision"]))["report"] == old["report"]
finally:
    admin.api("PUT", url, json={"terms":rules["terms"],"revision":merged["dictionary"]["revision"]})

product = next(p for p in admin.api("GET", "/products") if p["shop_id"]=="us" and p["sku"]=="TR-080")
expenses = shop + "/experiments"
rows = admin.api("GET", expenses+"?productId="+product["id"])
row = next(r for r in rows if r["inputs"]["campaign"] == "9001")
path = expenses+"/"+row["id"]+"/spend-check"
reader.api("GET", path, status=403)
totals = admin.api("GET", path)
assert totals["total"] == 60 and totals["difference"] == 0 and len(totals["daily"]) == 1
assert "estimated" in totals
print("反馈同义词维护、归并和历史回看、广告花费及对照估算和权限校验通过")
