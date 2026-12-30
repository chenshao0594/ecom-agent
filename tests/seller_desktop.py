"""Drive the local synthetic seller through the actual noVNC client and real isolated X display."""
import asyncio
import json
import os
import time
from uuid import uuid4

import websockets
from playwright.sync_api import expect, sync_playwright
from controlled_actions import invite
from pilot import BASE, PASSWORD, User, provision, setting
from workspace_ui import sign_in

PATH = "/shops/us/tiktok/login"


def wait(user, state):
    until = time.monotonic() + 30
    row = {"state": "NOT_STARTED", "message": ""}
    while time.monotonic() < until:
        jobs = user.api("GET", PATH)["jobs"]
        if not jobs:
            time.sleep(0.2)
            continue
        row = jobs[0]
        if row["state"] == state:
            return row
        if row["finished_at"]:
            break
        time.sleep(0.3)
    raise AssertionError((state, row["state"], row["message"]))


async def authorize_socket(actor, ticket, accepted):
    uri = BASE.replace("http://", "ws://").replace("https://", "wss://") + ticket["path"]
    headers = {"Cookie": "ECOM_DESKTOP=" + actor.client.cookies["ECOM_DESKTOP"]}
    ws = await websockets.connect(uri, origin=BASE, additional_headers=headers, proxy=None, open_timeout=8)
    await ws.send(json.dumps({k: ticket[k] for k in ("tenant", "id", "run", "ticket")}))
    try:
        frame = await asyncio.wait_for(ws.recv(), 8)
    except websockets.ConnectionClosed:
        assert not accepted
        return None
    assert accepted and frame == b"RFB 003.008\n"
    return ws


async def permissions(owner, tenant):
    viewer = invite(owner, "desk-reader", "VIEWER")
    other = invite(owner, "desk-admin", "ADMIN")
    form = {"requestId": str(uuid4()), "mode": "DEMO"}
    viewer.api("GET", PATH + "/readiness", status=403)
    health = owner.api("GET", PATH + "/readiness")
    assert set(health) == {"state", "sandbox", "dedicated"} and not health["dedicated"] and isinstance(health["sandbox"], bool)
    assert health["state"] in ("READY", "BUSY")
    viewer.api("POST", PATH, json=form, status=403)
    result = owner.api("POST", PATH, json=form)
    assert owner.api("POST", PATH, json=form) == result
    entry = PATH + "/" + result["id"]
    wait(owner, "WAITING")
    assert viewer.api("GET", PATH)["jobs"][0]["owned"] == 0
    viewer.api("POST", entry + "/takeover", status=403)
    other.api("POST", entry + "/takeover", status=403)
    ticket = viewer.api("POST", entry + "/ticket")
    assert ticket["permission"] == "VIEW"
    await authorize_socket(other, ticket, False)
    view = await authorize_socket(viewer, ticket, True)
    await authorize_socket(viewer, ticket, False)
    owner.api("POST", entry + "/takeover")
    await asyncio.wait_for(view.wait_closed(), 6)
    viewer.api("POST", entry + "/ticket", status=403)
    other.api("POST", entry + "/ticket", status=403)
    owner.api("POST", entry + "/return", status=409)
    control = owner.api("POST", entry + "/ticket")
    assert control["permission"] == "CONTROL"
    active = await authorize_socket(owner, control, True)
    owner.api("POST", entry + "/pause")
    await asyncio.wait_for(active.wait_closed(), 7)
    wait(other, "SUSPENDED")
    owner.api("POST", entry + "/resume")
    await authorize_socket(owner, control, False)
    resumed = await authorize_socket(owner, owner.api("POST", entry + "/ticket"), True)
    owner.system("POST", "/auth/logout")
    await asyncio.wait_for(resumed.wait_closed(), 7)
    wait(other, "STOPPED")
    other.api("POST", PATH, json={"requestId": str(uuid4()), "mode": "DEMO"})
    fresh = wait(other, "WAITING")
    assert fresh["id"] != result["id"]
    other.api("PUT", "/access/shops/us", json={"enabled": False})
    wait(other, "STOPPED")
    other.api("PUT", "/access/shops/us", json={"enabled": True})
    other.api("POST", PATH, json={"requestId": str(uuid4()), "mode": "DEMO"})
    fresh = wait(other, "WAITING")
    other.api("POST", PATH + "/" + fresh["id"] + "/stop")
    wait(other, "STOPPED")
    print("通过会话绑定、只读权限、票据单次使用、强制断开、退出登录、撤权和主动清理")


def exercise_ui(user, tenant, second):
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        context = browser.new_context(viewport={"width": 1440, "height": 1000}, locale="zh-CN")
        page = context.new_page()
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.goto(BASE)
        sign_in(page, tenant, PASSWORD)
        expect(page.get_by_role("heading", name="运营工作台", exact=True)).to_be_visible()
        another = page.context.new_page()
        another.goto(BASE)
        sign_in(another, second, PASSWORD)
        expect(another.get_by_role("heading", name="运营工作台", exact=True)).to_be_visible()
        paths = {c["path"] for c in page.context.cookies() if c["name"] == "ECOM_DESKTOP"}
        assert len(paths) == 2 and all(path.startswith("/desktop/") for path in paths)
        another.get_by_role("button", name="切换企业").click()
        expect(another.get_by_label("企业简称", exact=True)).to_have_value("")
        assert len([c for c in page.context.cookies() if c["name"] == "ECOM_DESKTOP"]) == 1
        another.close()
        # The first request fails before any job exists. The panel must recover without a reload.
        interrupted = []
        def fail_once(route):
            interrupted.append(True)
            route.fulfill(status=503, json={"message": "模拟暂不可用"})
        page.route("**/shops/us/tiktok/login", fail_once, times=1)
        page.get_by_role("link", name="平台同步与对账", exact=True).click()
        area = page.get_by_role("region", name="店铺登录")
        def click(name):
            area.get_by_role("button", name=name, exact=True).click(timeout=15000)

        def connected(mode, field_y=None):
            expect(area.locator(".desktop-title")).to_have_text("noVNC · " + mode + " · 已连接", timeout=18000)
            canvas = area.locator("canvas")
            expect(canvas).to_be_visible()
            expect(canvas).to_have_attribute("width", "1024")
            # noVNC connects before X11 has painted the first frame. Click the actual form field.
            page.wait_for_function("""() => {
              const c = document.querySelector('.desktop-screen canvas')
              return c && c.getContext('2d').getImageData(500,350,1,1).data[1] > 20
            }""", timeout=10000)
            if field_y:
                box = canvas.bounding_box()
                canvas.click(position={"x": box["width"] / 2, "y": box["height"] * field_y / 720})

        click("检查桌面环境")
        expect(area).to_contain_text("桌面已就绪")
        expect(area).to_contain_text("Chromium 沙箱")
        click("登录店铺")
        assert interrupted, "未注入首次状态读取失败"
        expect(area.get_by_role("alert")).to_have_count(0)
        wait(user, "WAITING")
        expect(area).to_contain_text("桌面语言 en-US · America/Los_Angeles")
        expect(area).to_contain_text("到期 · 剩余")
        click("仅查看现场")
        connected("只读现场")
        click("接管登录")
        connected("独占接管", 362)
        page.keyboard.type("admin", delay=65)
        page.keyboard.press("Tab")
        page.keyboard.type("admin0594", delay=65)
        page.keyboard.press("Enter")
        page.wait_for_timeout(650)
        page.keyboard.type("111111", delay=55)
        page.keyboard.press("Enter")
        page.wait_for_timeout(700)
        assert user.api("GET", PATH)["jobs"][0]["state"] == "MANUAL"
        click("断开桌面")
        click("重新连接桌面")
        connected("独占接管", 392)
        page.keyboard.type("059400", delay=65)
        page.keyboard.press("Enter")
        wait(user, "READY")
        click("交还并核验")
        row = wait(user, "AUTHORIZED")
        assert row["connection_id"]
        expect(area.locator("canvas")).to_have_count(0)
        page.get_by_role("button", name="立即同步", exact=True).click()
        expect(page.get_by_text("已完成", exact=False).first).to_be_visible(timeout=30000)
        page.get_by_role("link", name="任务中心", exact=True).first.click()
        usage = page.get_by_role("region", name="操作用量")
        usage.get_by_label("操作类型").select_option("logins")
        entry = usage.get_by_role("button", name="店铺登录").first
        expect(entry).to_contain_text("0 Token")
        expect(entry).to_contain_text("耗时")
        entry.click()
        selected = page.get_by_role("region", name="所选登录记录")
        expect(selected).to_contain_text(row["id"][:8])
        expect(selected).to_contain_text("已核验")
        page.reload()
        expect(selected).to_contain_text(row["id"][:8])
        assert not errors, errors
        page.context.close()
        browser.close()
        print("通过 noVNC 实际完成只读查看、独占接管、验证码错误重试、断线重连、交还核验与同步")


if __name__ == "__main__":
    platform = User("platform", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"))
    merchant, name = provision(platform, "desk")
    _, second = provision(platform, "desk2")
    exercise_ui(merchant, name, second)
    asyncio.run(permissions(merchant, name))
