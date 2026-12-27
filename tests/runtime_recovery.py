"""Restart services in the named local integration stack and verify durable task recovery."""
import argparse
import os
import subprocess
import time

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
    subprocess.run([*compose, "restart", "computer"], check=True)
    stopped = user.wait(task, "PAUSED")
    assert stopped["reserved"] == 0 and "浏览器会话中断" in stopped["message"]
    subprocess.run([*compose, "restart", "server", "agent"], check=True)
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
    restored = user.api("GET", "/tasks/" + task)
    assert restored["status"] == "PAUSED" and restored["events"] == stopped["events"]
    user.api("POST", "/tasks/" + task + "/inputs", json={"quoteId": quote, "evidenceId": evidence, "usePage": False})
    completed = user.wait(task, "DELIVERED")
    assert completed["billed"] == 1 and completed["reserved"] == 0 and len(completed["report"]["items"]) == 2
    assert user.api("GET", "/overview")["usage"]["billed"] == 1
    print("通过：浏览器执行器重启后任务暂停并释放额度，Java 与 Agent 重启后保留现场记录，恢复同一任务仅结算一次")


if __name__ == "__main__":
    main()
