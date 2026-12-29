"""Restart services in the named local integration stack and verify durable task recovery."""
import argparse
import os
import subprocess
import time
from datetime import datetime, timedelta
from uuid import uuid4
from zoneinfo import ZoneInfo

import httpx


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("project", help="用于停机测试的独立 Compose 项目")
    args = parser.parse_args()
    compose = ["docker", "compose", "-p", args.project]
    port = subprocess.check_output([*compose, "port", "web", "80"], text=True).strip()
    os.environ["PILOT_URL"] = "http://" + port

    from pilot import PASSWORD, User, provision, setting

    platform = User("platform", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"))
    user, tenant = provision(platform, "qa-restart")
    quote = user.upload("QUOTE", "quotes.csv")["id"]
    evidence = user.upload("EVIDENCE", "evidence.csv")["id"]
    task = user.task(quoteId=quote, usePage=True, manualReview=True)["id"]
    user.wait(task, "WAITING_REVIEW")
    actions = "/shops/us/actions"
    proposal = {"kind": "AD_BUDGET", "mode": "DEMO", "objectId": "9001", "amount": "125", "currency": "USD",
                "requestId": str(uuid4()), "validMinutes": 120, "reason": "重启后核验同一次预算操作"}
    action = actions + "/" + user.api("POST", actions, json=proposal)["id"]
    user.api("POST", action + "/approve", json={"version": 1, "note": "核对广告账号与原预算"})
    user.api("POST", action + "/execute")
    before = user.api("GET", action)
    assert before["state"] == "CONFIRMED" and before["events"][-1]["evidence"]["values"]["amount"] == "125"
    login = "/shops/us/tiktok/login"
    ticket = user.api("POST", login, json={"requestId": str(uuid4()), "mode": "DEMO"})["id"]
    until = time.monotonic() + 25
    while time.monotonic() < until:
        if user.api("GET", login)["jobs"][0]["state"] == "WAITING":
            break
        time.sleep(0.4)
    user.api("POST", login + "/" + ticket + "/takeover")
    subprocess.run([*compose, "restart", "computer"], check=True)
    assert user.api("GET", login)["jobs"][0]["state"] == "MANUAL"
    subprocess.run([*compose, "restart", "seller-desktop"], check=True)
    until = time.monotonic() + 55
    while time.monotonic() < until:
        interrupted = user.api("GET", login)["jobs"][0]
        if interrupted["finished_at"]:
            break
        time.sleep(0.5)
    assert interrupted["id"] == ticket and interrupted["state"] in ("STOPPED", "PAUSED")
    assert interrupted["connection_id"] is None
    user.api("POST", login + "/" + ticket + "/ticket", status=409)
    print("通过登录中断清理，旧接管票据无法续领，未创建未核验的连接")
    stopped = user.wait(task, "PAUSED")
    assert stopped["reserved"] == 0 and "浏览器会话中断" in stopped["message"]
    endpoint = "/shops/us/tiktok"
    start = datetime.now(ZoneInfo("America/Los_Angeles")).date() - timedelta(days=2)
    connection = user.api("PUT", endpoint, json={"mode": "DEMO", "startDate": str(start), "scheduled": False})["id"]
    sync_path = endpoint + "/" + connection
    request = {"requestId": str(uuid4())}
    sync_run = user.api("POST", sync_path + "/runs", json=request)["id"]
    sync_status = sync_path + "/runs/" + sync_run
    until = time.monotonic() + 20
    while time.monotonic() < until:
        partial = user.api("GET", sync_status)
        if partial["pages"] > 0:
            break
        time.sleep(0.1)
    assert 0 < partial["pages"] < 4 and partial["state"] == "RUNNING", partial
    user.api("GET", sync_status + "/orders", status=409)
    subprocess.run([*compose, "restart", "server", "agent", "tiktok-demo"], check=True)
    with httpx.Client(base_url=os.environ["PILOT_URL"], timeout=2, trust_env=False) as client:
        until = time.monotonic() + 60
        while time.monotonic() < until:
            try:
                if client.get("/api/health").status_code == 200:
                    break
            except httpx.RequestError:
                pass
            time.sleep(0.5)
        else:
            raise RuntimeError("服务未在预期时间内恢复")
    user = User(tenant, PASSWORD)
    user.base = "/api/w/" + tenant
    user.api("POST", action + "/execute")
    assert user.api("GET", action)["events"] == before["events"]
    later = user.api("POST", actions, json={**proposal, "amount": "135", "requestId": str(uuid4())})["id"]
    assert user.api("GET", actions + "/" + later)["before_data"]["values"]["amount"] == "125"
    from tiktok_sync import completed as sync_completed
    assert sync_completed(user, sync_path, sync_run, timeout=125)["pages"] == 4
    assert user.api("POST", sync_path + "/runs", json=request)["id"] == sync_run
    assert user.api("GET", sync_status + "/orders")["total"] == 3
    assert user.api("GET", sync_status + "/stock")["total"] == 4
    restored = user.api("GET", "/tasks/" + task)
    assert restored["status"] == "PAUSED" and restored["events"] == stopped["events"]
    user.api("POST", "/tasks/" + task + "/inputs", json={"quoteId": quote, "evidenceId": evidence, "usePage": False})
    completed = user.wait(task, "DELIVERED")
    assert completed["billed"] == 1 and completed["reserved"] == 0 and len(completed["report"]["items"]) == 2
    assert user.api("GET", "/overview")["usage"]["billed"] == 1
    print("通过：浏览器执行器重启后任务暂停并释放额度；Java 与 Agent 重启后恢复原任务且仅结算一次，"
          "TikTok 同步在已提交分页处恢复同一批次，3 笔订单及 4 条分仓库存均完整且唯一；"
          "接收方与应用重启后预算为 125，重复执行沿用原审批及回执")


if __name__ == "__main__":
    main()
