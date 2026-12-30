"""End-to-end acceptance against the local pilot. Each run creates two isolated test workspaces."""
import asyncio
import json
import os
import secrets
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo
from pathlib import Path
from uuid import uuid4

import httpx
import websockets

ROOT = Path(__file__).resolve().parents[1]
BASE = os.environ.get("PILOT_URL", "http://127.0.0.1:8780")
SUFFIX = uuid4().hex[:8]
PASSWORD = secrets.token_urlsafe(20)


def setting(key):
    if key in os.environ:
        return os.environ[key]
    return dict(line.split("=", 1) for line in (ROOT / ".env").read_text().splitlines() if "=" in line).get(key, "")


class User:
    def __init__(self, name, password, entry="workspace", tenant=None, client_type=2):
        self.client = httpx.Client(base_url=BASE, timeout=12, trust_env=False, headers={"client-type": str(client_type)})
        if entry == "platform" or (name == "platform" and not tenant):
            self.tenant_id = self.system("GET", "/tenant/entry")["platformId"]
        else:
            target = tenant or ("voyage" if name == "admin" else name)
            self.tenant_id = self.system("GET", "/tenant/get-by-login-name", params={"loginName": target})["id"]
        self.client.headers["tenant-id"] = str(self.tenant_id)
        auth = self.system("POST", "/auth/login", json={"username": name, "password": password})
        self.client.headers["Authorization"] = "Bearer " + auth["accessToken"]
        self.base = ""

    def system(self, method, path, **kwargs):
        result = self.call(method, "/admin-api/system" + path, **kwargs)
        assert result["code"] == 0, (path, result["code"], result["msg"])
        return result["data"]

    def call(self, method, path, status=200, **kwargs):
        response = self.client.request(method, path, **kwargs)
        ok = response.is_success if status == 200 else response.status_code == status
        assert ok, (method, path, response.status_code, response.text[:320])
        if response.is_success and "application/json" in response.headers.get("content-type", ""):
            return response.json()
        return response

    def api(self, method, path, **kwargs):
        return self.call(method, self.base + path, **kwargs)

    def upload(self, kind, filename):
        with (ROOT / "examples" / filename).open("rb") as f:
            return self.api("POST", "/materials", data={"shop": "us", "kind": kind}, files={"file": (filename, f, "text/csv")})

    def task(self, **options):
        form = {"requestId": str(uuid4()), "goal": "核查美国旅行收纳用品", "shop": "us", "wanted": 3,
                "quoteId": None, "evidenceId": None, "usePage": False, "manualReview": False}
        return self.api("POST", "/tasks", json={**form, **options})

    def wait(self, task, status, seconds=35):
        until = time.monotonic() + seconds
        while time.monotonic() < until:
            result = self.api("GET", "/tasks/" + task)
            if result["status"] == status:
                return result
            if result["status"] in {"FAILED", "CANCELLED", "PAUSED"} and result["status"] != status:
                raise AssertionError((status, result["status"], result["message"]))
            time.sleep(0.25)
        raise AssertionError((status, result["status"], result["message"]))


def subscription(name, **changes):
    return {"name": name, "packageId": "pilot", "active": True, "quota": 20, "concurrency": 2,
            "memberLimit": 5, "expiresAt": None, **changes}


def provision(platform, code):
    name = code + "-" + SUFFIX
    platform.call("POST", "/api/platform/workspaces", json={"id": name, "subscription": subscription(name),
                  "admin": {"login": name, "password": PASSWORD, "role": "ADMIN"}})
    u = User(name, PASSWORD)
    u.base = "/api/w/" + name
    return u, name


async def verify_viewer(ticket):
    uri = BASE.replace("http://", "ws://").replace("https://", "wss://") + "/live"
    async with websockets.connect(uri, proxy=None, open_timeout=8) as ws:
        await ws.send(json.dumps(ticket))
        frame = json.loads(await asyncio.wait_for(ws.recv(), 8))
        assert frame["mode"] == "view" and len(frame["image"]) > 1000
        await ws.send('{"scroll":"down"}')
        try:
            await ws.recv()
            raise AssertionError("只读会话接受了输入")
        except websockets.ConnectionClosed as closed:
            assert closed.rcvd.code == 1008
    async with websockets.connect(uri, proxy=None) as ws:
        await ws.send(json.dumps(ticket))
        try:
            await ws.recv()
            raise AssertionError("已消费票据被复用")
        except websockets.ConnectionClosed as closed:
            assert closed.rcvd.code == 1008


async def verify_control(ticket):
    uri = BASE.replace("http://", "ws://").replace("https://", "wss://") + "/live"
    async with websockets.connect(uri, proxy=None) as ws:
        await ws.send(json.dumps(ticket))
        assert json.loads(await asyncio.wait_for(ws.recv(), 8))["mode"] == "control"
        await ws.send('{"scroll":"down"}')
        assert "image" in json.loads(await asyncio.wait_for(ws.recv(), 8))


def main():
    platform = User("platform", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"))
    a, aid = provision(platform, "qa-a")
    b, bid = provision(platform, "qa-b")
    a.call("GET", "/api/platform/packages", status=403)
    platform.call("GET", a.base + "/overview", status=403)
    a.call("GET", b.base + "/overview", status=403)
    aq, ae = a.upload("QUOTE", "quotes.csv")["id"], a.upload("EVIDENCE", "evidence.csv")["id"]
    bq = b.upload("QUOTE", "quotes.csv")["id"]
    assert bq != aq and a.upload("QUOTE", "quotes.csv")["duplicate"]
    b.api("GET", "/materials/" + aq + "/file", status=404)
    wait = a.task()
    assert wait["status"] == "WAITING_INPUT"
    a.api("POST", "/tasks/" + wait["id"] + "/inputs", json={"quoteId":aq, "evidenceId":ae})
    result = a.wait(wait["id"], "DELIVERED")
    assert len(result["report"]["items"]) == 2 and result["report"]["gaps"]
    bag = next(i for i in result["report"]["items"] if i["candidate"]["sku"] == "TR-080")
    assert bag["candidate"]["forecast"]["profitLow"] == 4 and bag["candidate"]["forecast"]["maxAd"] == 6
    assert bag["candidate"]["evidence"][0]["batch"] == ae and bag["quoteBatch"] == aq
    assert len(a.api("GET", "/products")) == 2 and not b.api("GET", "/products")
    b.api("GET", "/tasks/" + wait["id"], status=404)
    assert bag["candidate"]["investment"]["totalLow"] == bag["candidate"]["investment"]["totalHigh"] == 1900
    req = str(uuid4())
    single = a.task(requestId=req, quoteId=aq, evidenceId=ae, capitalLimit=1700, budgetCurrency="USD")
    assert a.task(requestId=req, quoteId=aq, evidenceId=ae)["id"] == single["id"]
    chosen = a.wait(single["id"], "DELIVERED")["report"]["items"]
    assert [i["candidate"]["investment"]["status"] for i in chosen] == ["预算内", "超出预算"]
    assert a.api("GET", "/overview")["usage"]["billed"] == 2 and len(a.api("GET", "/products")) == 2
    print("通过：两个企业隔离、资料去重、资料补充、候选不足、成本复算、创建与商品去重", flush=True)

    reader = "reader-" + SUFFIX
    b.api("POST", "/members", json={"login": reader,"password": PASSWORD,"role":"VIEWER"})
    ro = User(reader, PASSWORD, tenant=bid)
    ro.base = b.base
    task = b.task(quoteId=bq, usePage=True, manualReview=True)
    path = "/tasks/" + task["id"]
    b.wait(task["id"], "WAITING_REVIEW")
    ro.api("POST", path + "/takeover", status=403)
    a.call("POST", b.base + path + "/browser-ticket", status=403)
    ticket = ro.api("POST", path + "/browser-ticket")
    asyncio.run(verify_viewer(ticket))
    b.api("POST", path + "/takeover")
    asyncio.run(verify_control(b.api("POST",path + "/browser-ticket?control=true")))
    b.api("POST", path + "/return")
    report = b.wait(task["id"], "DELIVERED")["report"]
    assert len(report["items"]) == 3
    gap = next(i for i in report["items"] if i["candidate"]["sku"]=="TR-126")
    assert gap["candidate"]["forecast"]["profitLow"] is None and gap["candidate"]["forecast"]["missing"]
    print("通过：真实 Chromium 采集、WebSocket 查看与独占接管、旧票据失效、交还复核及缺失运费", flush=True)

    a.upload("SALES", "orders.csv")
    assert a.upload("SALES", "orders.csv")["duplicate"]
    diag = "/diagnosis?shop=us&from=2026-10-01&to=2026-10-31"
    before = a.api("GET", diag)[0]
    assert before["orders"] == 2 and before["profit"] == 8
    # Use the database clock on both sides of the cutoff. The material is inserted
    # before its order revisions, and the host can be ahead of the Docker VM.
    refund_id = a.upload("SALES", "refund.csv")["id"]
    imported = next(m["created_at"] for m in a.api("GET", "/overview")["materials"] if m["id"] == refund_id)
    asof = (datetime.fromisoformat(imported) - timedelta(microseconds=1)).isoformat()
    after = a.api("GET", diag)[0]
    assert after["orders"] == 2 and after["profit"] == 0 and after["sales"] == 47
    assert a.api("GET", diag, params={"asOf": asof,"shop":"us","from":"2026-10-01","to":"2026-10-31"})[0]["profit"] == 8
    product = "/products/" + bag["productId"]
    latest=next(p for p in a.api("GET","/products") if p["id"]==bag["productId"])
    proposal={"sourceTask":latest["task_id"],"price":"32","ad":"4","target":"3"}
    pricing=a.api("PUT",product+"/pricing",json=proposal)
    assert pricing["forecast"]["profitLow"]==7 and pricing["forecast"]["maxAd"]==8
    a.api("PUT", product + "/draft", json={"title":"Packing cubes","description":"Set of six","checks":"核实拉链寿命"})
    # A due date is the shop's calendar date, even while UTC is already on the next day.
    us = next(shop for shop in a.api("GET", "/overview")["shops"] if shop["id"] == "us")
    a.api("POST", product + "/reviews", json={"dueOn":datetime.now(ZoneInfo(us["time_zone"])).date().isoformat(),"criteria":"复核贡献利润"})
    for _ in range(30):
        product_data = next(p for p in a.api("GET","/products") if p["id"] == bag["productId"])
        if product_data["reviews"][0]["result"]:
            break
        time.sleep(0.2)
    assert product_data["reviews"][0]["result"], "店铺当日到期复查尚未生成结果"
    assert product_data["draft"]["title"] == "Packing cubes" and product_data["reviews"][0]["result"]["prediction"]["pricing"]["forecast"]["profitLow"]==7
    assert not b.api("GET", diag)
    # Two distinct SKUs on one order count as one order and two lines of cost.
    multisku = (ROOT / "examples/orders.csv").read_text().replace("SAMPLE-01","MULTI").replace("SAMPLE-02","MULTI")
    b.api("POST","/materials",data={"shop":"us","kind":"SALES"},files={"file":("multi.csv",multisku,"text/csv")})
    grouped=b.api("GET",diag)[0]
    assert grouped["orders"]==1 and grouped["units"]==2 and grouped["profit"]==8 and grouped["perUnitProfit"]==4
    a.api("PUT","/access/daily/us",json={"enabled":True})
    for _ in range(30):
        daily=a.api("GET","/shops/us/daily")
        if daily:
            break
        time.sleep(0.2)
    assert len(daily)==1 and not b.api("GET","/shops/us/daily")
    print("通过：订单修订、防重复退款、按获知时间回放、每日诊断、内部刊登草案、到期复查", flush=True)

    # A member keeps the company membership while their authorized shops change.
    a.api("POST", "/shops", json={"id":"uk", "name":"英国站", "market":"GB", "timeZone":"Europe/London"})
    limited = "scoped-" + SUFFIX
    a.api("POST", "/members", json={"login":limited, "password":PASSWORD, "role":"OPERATOR", "shopIds":["uk"]})
    scoped = User(limited, PASSWORD, tenant=aid)
    scoped.base = a.base
    hidden = scoped.api("GET", "/overview")
    assert [sh["id"] for sh in hidden["shops"]]==["uk"] and not hidden["tasks"] and not hidden["materials"]
    assert not scoped.api("GET", "/products")
    scoped.api("PUT", product + "/draft", json={"title":"x","description":"y","checks":""}, status=404)
    scoped.api("GET", "/tasks/" + wait["id"] + "/events", status=404)
    scoped.api("GET", "/materials/" + aq + "/file", status=404)
    scoped.api("GET", diag, status=404)
    scoped.api("GET", "/shops/us/briefs", status=404)
    scoped.api("POST", product + "/listing", json={"sourceTask":latest["task_id"], "language":"en", "expectedVersion":1}, status=404)
    ro.api("POST", "/shops/us/briefs", status=403)
    ro.api("PUT", "/products/"+report["items"][0]["productId"]+"/listing",json={
           "sourceTask":task["id"],"language":"en","expectedVersion":0},status=403)
    a.upload("OBSERVATION", "observations.csv")
    brief=a.api("POST", "/shops/us/briefs?day=2026-10-21")["versions"][0]
    assert len(brief["payload"]["actions"]) <= 3
    action=next(i for i in brief["payload"]["actions"] if i["kind"]=="STOCK")
    assert "80 件" in action["finding"] and action["sources"][0]["line"]==2
    assert not b.api("GET", "/shops/us/briefs?day=2026-10-21")["versions"]
    scoped.api("GET", "/materials/"+action["sources"][0]["batch"]+"/file",status=404)
    scoped.api("PUT", "/shops/us/briefs/"+brief["id"]+"/actions/0",json={"version":0,"status":"APPROVED","owner":limited,
               "proposal":"核对在途","criteria":"补货前库存足够","reviewOn":"2026-10-23"},status=404)
    scoped.api("POST", "/tasks", json={"requestId":str(uuid4()),"goal":"核对","shop":"us","wanted":1,
               "quoteId":aq,"evidenceId":ae,"usePage":False,"manualReview":False}, status=404)
    position=brief["payload"]["actions"].index(action)
    decision_path=f"/shops/us/briefs/{brief['id']}/actions/{position}"
    decision={"version":0,"status":"APPROVED","owner":aid,"proposal":"核对现有在途","criteria":"库存覆盖到货窗口","reviewOn":"2026-10-23"}
    a.api("PUT",decision_path,json=decision)
    a.api("PUT",decision_path,json=decision,status=409)
    # Change a financial input while preserving the stock observation. Its approved decision carries over.
    late=(ROOT/"examples/orders.csv").read_text().splitlines()
    revised=late[-1].replace("2026-10-22T08:00:00Z","2026-10-24T08:00:00Z").replace(",25,7,",",23,7,")
    a.api("POST","/materials",data={"shop":"us","kind":"SALES"},files={"file":("late.csv",late[0]+"\n"+revised,"text/csv")})
    history=a.api("POST","/shops/us/briefs?day=2026-10-21")["versions"]
    assert history[0]["id"]!=brief["id"] and history[1]["id"]==brief["id"]
    assert history[0]["history"][0]["decision"]["status"]=="APPROVED"
    assert history[0]["payload"]["current"][0]["profit"]==history[1]["payload"]["current"][0]["profit"]-2
    revised_profit=after["profit"]-2
    a.api("PUT",decision_path,json={**decision,"version":1},status=409)
    scoped.api("PUT", "/members/" + limited + "/shops", json={"shops":["us"]}, status=403)
    a.api("PUT", "/members/" + limited + "/shops", json={"shops":["us"]})
    assigned = scoped.task(quoteId=aq, usePage=True, manualReview=True)
    assigned_path = "/tasks/" + assigned["id"]
    scoped.wait(assigned["id"], "WAITING_REVIEW")
    a.api("PUT", "/members/" + limited + "/shops", json={"shops":["uk"]})
    a.wait(assigned["id"], "PAUSED")
    scoped.api("POST", assigned_path + "/browser-ticket", status=404)
    scoped.api("GET", assigned_path, status=404)
    a.api("PUT", "/members/" + limited + "/shops", json={"shops":[]})
    assert scoped.api("GET", "/overview")["shops"]==[]
    print("通过：同企业多店铺、成员授权变更、在途浏览器暂停、资料与商品及事件流隔离", flush=True)

    # Simultaneous submissions compete for the last credit in one workspace.
    now_billed = a.api("GET", "/overview")["usage"]["billed"]
    platform.call("PUT", "/api/platform/workspaces/"+aid, json=subscription(aid, quota=now_billed+1, concurrency=1))
    with ThreadPoolExecutor(max_workers=5) as pool:
        submissions = list(pool.map(lambda _: a.task(quoteId=aq,evidenceId=ae), range(5)))
    accepted = [t for t in submissions if t["status"]!="PAUSED"]
    assert len(accepted)==1
    a.wait(accepted[0]["id"], "DELIVERED")
    assert a.api("GET","/overview")["usage"]["billed"]==now_billed+1
    meter = next(row for row in platform.call("GET", "/api/platform/usage") if row["id"]==aid)
    assert meter["delivered"]==now_billed+1 and meter["reserved"]==0
    assert set(meter)=={"id","name","quota","delivered","reserved","failed","manual_tasks","browser_seconds","model_input","model_output"}
    scoped.call("GET", "/api/platform/usage", status=403)
    print("通过：MySQL 并发提交 5 项任务，最后一个名额只预留和结算一次", flush=True)

    paused=b.task(quoteId=bq,usePage=True,manualReview=True)
    b.wait(paused["id"],"WAITING_REVIEW")
    b.api("PUT","/access/shops/us",json={"enabled":False})
    b.wait(paused["id"],"PAUSED")
    assert b.api("GET","/overview")["usage"]["reserved"]==0
    b.api("PUT","/access/shops/us",json={"enabled":True})
    be=b.upload("EVIDENCE","evidence.csv")["id"]
    b.api("POST","/tasks/"+paused["id"]+"/inputs",json={"quoteId":bq,"evidenceId":be,"usePage":False})
    assert len(b.wait(paused["id"],"DELIVERED")["report"]["items"])==2
    platform.call("PUT","/api/platform/workspaces/"+bid,json=subscription(bid,quota=2))
    assert b.task(quoteId=bq,evidenceId=be)["status"]=="PAUSED"
    platform.call("PUT","/api/platform/workspaces/"+aid,json=subscription(aid,packageId="analysis"))
    a.api("GET","/products",status=403)
    a.api("GET","/materials/"+aq+"/file",status=403)
    assert a.api("GET",diag)[0]["profit"]==revised_profit
    platform.call("PUT","/api/platform/workspaces/"+aid,json=subscription(aid,expiresAt="2020-01-01T00:00:00Z"))
    a.api("GET","/overview",status=401)  # Expiry revokes the tenant's token pair.
    audit=platform.call("GET","/api/platform/audit")
    assert any(row["tenant"]==bid and row["actor"]==aid for row in audit)
    assert any(row["tenant"]==aid and row["reason"]=="更新企业订阅与额度" for row in audit)
    print("通过：在途撤权、转用上传资料、额度耗尽暂停、套餐降级、原资料链接失效和租户到期", flush=True)


if __name__ == "__main__":
    main()
