"""Real response deadline, scheduled escalation, local delivery and recovery in an isolated demo."""
import time
from uuid import uuid4

from pilot import User, provision, setting


def main():
    ops = User("platform", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"))
    alerts = "/api/platform/usage/alerts"
    settings = ops.call("GET", alerts)
    assert settings["demo"] and settings["enabled"], "仅在使用本机模拟接收端的独立项目运行"
    _, tenant = provision(ops, "qa-duty")
    path = "/api/platform/usage/" + tenant + "/research"
    policy = ops.call("POST", path, json={"expectedRevision": 0, "engine": "REPLAY",
                      "inputRate": 1, "outputRate": 2, "monthLimit": 1, "callLimit": 0.1})
    month = ops.call("GET", path)["month"]
    rule={"tenant":tenant,"category":"METER_TEST","enabled":True,"handler":"platform","revision":0,"minutes":1}
    ops.call("POST", alerts + "/duty", json=rule)
    trial = ops.call("POST", path + "/trials", json={"engine": "REPLAY", "revision": policy["revision"],
                     "requestId": str(uuid4()), "simulateMissing": True})

    def delivered(revision):
        until = time.monotonic() + 110
        while time.monotonic() < until:
            view = ops.call("GET", alerts + "?history=true&tenant=" + tenant)
            current = [r for r in view["rows"] if r["is_current"] and r["category"] == "METER_TEST"]
            if current:
                row, = current
                assert row["delivery"] != "FAILED" and row["revision"] <= revision, row
                if row["revision"] == revision and row["delivery"] == "DELIVERED":
                    assert row["status_code"] == 202
                    return row
            time.sleep(1)
        raise AssertionError(view)

    try:
        ops.call("POST", alerts + "/scan")
        first = delivered(1)
        target = alerts + "/" + first["id"]
        assert first["assignee"]=="platform" and first["duty_state"]=="AUTO" and first["duty_revision"]==1
        ops.call("POST", alerts + "/duty", json={**rule,"enabled":False,"revision":1})
        print("已分派，等待实际超时及定时扫描")
        second = delivered(2)
        assert second["escalated_version"] == 1 and second["assignee"] == "platform"
        assert second["duty_state"]=="NOTIFIED" and second["duty_revision"]==1
        assert second["respond_by"] and second["id"] != first["id"]
        ops.call("POST", alerts + "/scan")
        assert delivered(2)["id"] == second["id"]
        follow = {"note": "已接手核账", "version": 1}
        ops.call("POST", target + "/ack", json=follow, status=409)
        ops.call("POST", alerts + "/" + second["id"] + "/ack", json=follow)
    finally:
        ref, inputs, outputs, usd = trial["csv"].splitlines()[1].split(",")
        receipt = {"reference": ref, "input": int(inputs), "output": int(outputs), "usd": usd}
        bill = ops.call("POST", path + "/bills?engine=REPLAY&month=" + month, json={"entries": [receipt]})
        ops.call("POST", path + "/bills/" + bill["id"] + "/recover",
                 json={"local": ref, "provider": ref, "note": "核对模拟账单"})
        ops.call("POST", alerts + "/scan")
    final = delivered(3)
    assert final["amount"] == 0 and not final.get("assignee") and not final.get("escalated_version")
    print("实时时限、自动升级一次、过期事件拒绝确认、模拟核账及恢复三次投递通过")


if __name__ == "__main__":
    main()
