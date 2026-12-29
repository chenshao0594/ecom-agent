"""Validate statement and bank import evidence plus the multi-month feedback rollup."""
from pilot import ROOT, SUFFIX, User, setting

account = User("admin", setting("DEMO_PASSWORD"))
account.base = "/api/w/voyage"
shop = "/shops/us"
connection = next(r for r in account.api("GET",shop+"/tiktok")["connections"] if r["source_mode"]=="DEMO")
path = shop+"/tiktok/"+connection["id"]+"/payouts"
current = account.api("GET", path)
lines = current["report"]["lines"]
assert current["report"]["exceptions"] == 4
assert lines["P1"]["difference"] == 0 and len(lines["P1"]["bank"]["refs"]) == 2
assert lines["P2"]["difference"] == -2 and lines["P3"]["outcome"] == "待到账"
assert lines["P4"]["outcome"] == "币种不同" and lines["P4"].get("difference") is None
assert lines["P5"]["outcome"] == "仅银行"
row = current["history"][0]
pair = {"bankBook":row["bank_book"],"statementBook":row["statement_book"]}
assert account.api("POST", path, json=pair)["id"] == current["id"]
other = User("admin",setting("DEMO_PASSWORD"),tenant="forest")
other.call("GET","/api/w/forest"+path,status=404)
reader = User("voyage-reader",setting("DEMO_PASSWORD"),tenant="voyage")
reader.call("GET",account.base+path,status=403)
def pending():
    return next(item for item in account.api("GET", "/overview")["syncAlerts"]["payouts"]
                if item["connection_id"] == connection["id"] and item["cycle_end"] == "2026-01-07")


assert pending()["pending"] == 4 and pending()["id"] == current["id"]
restricted = reader.call("GET", account.base+"/overview")
assert not restricted["syncAlerts"]["payouts"]
assert not any(m["kind"] in {"PAYOUT_BOOK", "BANK_BOOK"} for m in restricted["materials"])
reader.call("GET", account.base+"/materials/"+pair["bankBook"]+"/file", status=403)
review = path + "/" + current["id"] + "/review"
revision = next((r["revision"] for r in current["reviews"] if r["payout_id"] == "P2"), 0)
body = {"payout": "P2", "note": "核对脱敏银行回单 B3，与平台差 2 美元", "revision": revision, "reviewed": True}
reader.call("PUT", account.base + review, json=body, status=403)
account.api("PUT", review, json={**body, "payout": "P1"}, status=400)
account.api("PUT", review, json=body)
try:
    account.api("PUT", review, json=body, status=409)
    assert pending()["pending"] == 3
    assert account.api("GET", path)["report"] == current["report"]
    raw = (ROOT / "examples/bank-receipts.csv").read_text().replace("STORE_ID", connection["remote_id"])
    raw = raw.replace(",B3,", ",B3-" + SUFFIX + ",")
    updated = account.api("POST", "/materials", data={"shop": "us", "kind": "BANK_BOOK"},
                          files={"file": ("bank-update.csv", raw.encode(), "text/csv")})
    report = account.api("POST", path, json={**pair, "bankBook": updated["id"]})
    assert report["id"] != current["id"] and not account.api("GET", path)["reviews"]
    assert pending()["id"] == report["id"] and pending()["pending"] == 4
finally:
    account.api("PUT", review, json={**body, "revision": revision+1, "reviewed": False, "note": "需补充凭证"})
old = account.api("GET", path+"?id="+current["id"])
assert [r["state"] for r in old["reviews"] if r["payout_id"] == "P2"][:2] == ["OPEN", "REVIEWED"]
topics = account.api("GET",shop+"/period-reviews?cadence=MONTH")["report"]["feedback"]
assert any(t["sku"]=="TR-HISTORY" and t["sample"]>=100 and t["rate"]==10 for t in topics)
print("平台打款与银行到账五类结果、复核与重开、版本隔离、工作台提醒、幂等、数据隔离及 90 天反馈通过")
