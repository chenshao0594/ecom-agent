"""Exercise the optional dedicated desktop overlay using two demo shops, without authorizing a sale."""
import asyncio
import hashlib
import sys
from uuid import uuid4
from pilot import User, setting
from seller_desktop import PATH, wait, authorize_socket


async def verify(offline, multi):
    jobs = []
    try:
        for tenant in ("voyage", "forest"):
            dedicated = tenant == "voyage" or multi
            paused = offline and tenant == "voyage"
            actor = User("admin", setting("DEMO_PASSWORD"), tenant=tenant)
            actor.base = "/api/w/" + tenant
            ready = actor.api("GET", PATH + "/readiness")
            assert ready["dedicated"] == dedicated
            assert ready["state"] == ("OFFLINE" if paused else "READY"), ready
            result = actor.api("POST", PATH, json={"mode": "DEMO", "requestId": str(uuid4())})
            jobs.append((actor, PATH + "/" + result["id"], tenant, dedicated, paused))
        for actor, entry, tenant, dedicated, paused in reversed(jobs):
            if paused:
                await asyncio.sleep(3)
                assert actor.api("GET", PATH)["jobs"][0]["state"] == "QUEUED"
                continue
            wait(actor, "WAITING")
            ticket = actor.api("POST", entry + "/ticket")
            prefix = "/private-desktop/" if dedicated else "/desktop/"
            def route(name):
                return "/private-desktop-" + hashlib.sha256(name.encode()).hexdigest()[:16] + "/"
            if multi:
                prefix = route(tenant)
            assert ticket["path"].startswith(prefix)
            assert [c.path for c in actor.client.cookies.jar if c.name == "ECOM_DESKTOP"] == [ticket["path"]]
            wrong = "/desktop/" if dedicated else "/private-desktop/"
            if not offline:
                if multi:
                    wrong = route("forest" if tenant == "voyage" else "voyage")
                await authorize_socket(actor, {**ticket, "path": ticket["path"].replace(prefix, wrong)}, False)
            stream = await authorize_socket(actor, ticket, True)
            await stream.close()
        print("专用服务离线时不回退，另一家企业可用" if offline else "两家企业独立凭证、票据路径、交叉拒绝与 RFB 握手通过")
    finally:
        for actor, entry, *_ in jobs:
            actor.api("POST", entry + "/stop")


if __name__ == "__main__":
    asyncio.run(verify("--offline" in sys.argv, "--multi" in sys.argv))
