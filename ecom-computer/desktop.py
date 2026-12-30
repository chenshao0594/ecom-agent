"""Human-only seller authorization. No research screenshots, traces, recordings or agent calls."""
import asyncio
import base64
import hashlib
import html
import logging
import os
import re
import secrets
from contextlib import suppress
from pathlib import Path
from tempfile import TemporaryDirectory
from time import monotonic
from urllib.parse import parse_qs, urlsplit
from uuid import UUID

import httpx
from fastapi import APIRouter, WebSocket
from pydantic import BaseModel, ConfigDict, Field

from isolation import environment, saturated
from rfb import probe, relay, terminate

log = logging.getLogger("uvicorn.error")
router = APIRouter()
PRIVATE_WORKSPACE = os.getenv("SELLER_PRIVATE_WORKSPACE", "")
SLOT = os.getenv("SELLER_DESKTOP_SLOT", "")
if SLOT and (not PRIVATE_WORKSPACE or not re.fullmatch("[a-f0-9]{16}", SLOT)):
    raise ValueError("专用桌面缺少有效绑定")
PREFIX = f"/private-desktop-{SLOT}/" if SLOT else "/private-desktop/" if PRIVATE_WORKSPACE else "/desktop/"
desks = {}
SELLER = ("tiktokshop.com", "tiktok-shops.com", "tiktokglobalshop.com", "tiktok.com")
ASSETS = SELLER + ("tiktokcdn.com", "tiktokcdn-us.com", "tiktokv.com", "byteoversea.com",
                   "ibytedtos.com", "byteimg.com", "ttwstatic.com", "bytedance.com", "bytedance.net")
WAITING = """<meta charset=utf-8><style>body{font:22px sans-serif;background:#132d3a;color:white;
display:grid;place-content:center;text-align:center;margin:0;height:100vh}em{font-style:normal;color:#83daca}
</style><em>受保护的独立桌面</em><h1>等待管理员接管</h1><p>接管后将关闭全部旁观连接，再打开卖家登录页。</p>"""


class Access(BaseModel):
    model_config = ConfigDict(extra="forbid")
    tenant: str = Field(pattern=r"^[a-zA-Z0-9_-]{1,64}$")
    id: UUID
    run: UUID
    ticket: UUID


async def post(app, path, body=None):
    url = os.environ["SERVER_URL"] + "/internal/computer/desktop/" + path
    response = await app.state.client.post(url, json=body, timeout=25 if path.endswith("/complete") else 4,
                                           headers={"Authorization": "Bearer " + os.environ["SELLER_DESKTOP_KEY"]})
    response.raise_for_status()
    return response.json() if response.content else {}


def allowed(host, domains):
    return any(host == name or host.endswith("." + name) for name in domains)


def callback_result(url, target, nonce, method="GET"):
    parts = urlsplit(url)
    if parts._replace(query="", fragment="").geturl() != target:
        return None
    query = parse_qs(parts.query, keep_blank_values=True)
    # Keep platform errors, descriptions and account information out of events and audit logs.
    if method != "GET" or parts.fragment or query.get("state") != [nonce]:
        return "invalid", None
    if "code" not in query:
        if query.get("error") == ["access_denied"]:
            return "denied", None
        if query.get("error") in (["unauthorized_client"], ["invalid_scope"], ["unsupported_response_type"]):
            return "configuration", None
        if query.get("error") in (["temporarily_unavailable"], ["server_error"]):
            return "unavailable", None
    codes = query.get("code", [])
    if "error" in query or len(codes) != 1 or not codes[0].strip() or len(codes[0]) > 4096:
        return "invalid", None
    return "ready", codes[0]


async def protect(page, job, callback):
    # CDP pauses every redirect hop, including a 302 to the registered HTTPS callback.
    cdp = await page.context.new_cdp_session(page)
    root = (await cdp.send("Page.getFrameTree"))["frameTree"]["frame"]["id"]
    demo = job["demo"]
    if demo:
        fixture = (Path(__file__).parent / "login.html").read_text()
        for name, field in (("MARKET", "market"), ("SHOP", "remote"), ("STATE", "nonce")):
            fixture = fixture.replace("{{" + name + "}}", html.escape(job[field]))

    def response_received(response):
        if callback.done() or response.status < 400 or response.request.resource_type != "document":
            return
        if response.frame != page.main_frame:
            return
        # HTML errors can contain interactive challenges. Leave these for the operator.
        kind = response.headers.get("content-type", "").partition(";")[0].strip().lower()
        if kind in ("application/json", "text/plain", "application/problem+json"):
            reason = {403: "restricted", 451: "restricted", 429: "throttled"}.get(response.status, "unavailable")
            callback.set_result((reason, None))

    async def request(event):
        req = event["request"]
        rid = {"requestId": event["requestId"]}
        url = req["url"]
        top = event["frameId"] == root and event["resourceType"] == "Document"
        result = callback_result(url, job["callback"], job["nonce"], req["method"]) if top else None
        if result is not None:
            if not callback.done():
                callback.set_result(result)
        elif not callback.done():
            parts = urlsplit(url)
            if demo and top and url == job["url"]:
                await cdp.send("Fetch.fulfillRequest", {**rid, "responseCode": 200,
                    "responseHeaders": [{"name": "Content-Type", "value": "text/html; charset=utf-8"},
                                        {"name": "Cache-Control", "value": "no-store"}],
                    "body": base64.b64encode(fixture.encode()).decode()})
                return
            if (not demo and parts.scheme == "https" and parts.port in (None, 443) and parts.username is None
                    and allowed(parts.hostname or "", SELLER if top else ASSETS)):
                await cdp.send("Fetch.continueRequest", rid)
                return
            if top and not demo:
                callback.set_result(("unsupported", None))
        await cdp.send("Fetch.failRequest", {**rid, "errorReason": "Aborted"})

    async def dispatch(event):
        try:
            await request(event)
        except Exception:
            if not callback.done():
                callback.set_result(("blocked", None))

    if not demo:
        page.on("response", response_received)
    cdp.on("Fetch.requestPaused", dispatch)
    await cdp.send("Fetch.enable", {"patterns": [{"urlPattern": "*"}]})
    try:
        await page.goto(job["url"], wait_until="commit", timeout=25000)
    except Exception:
        if not callback.done():
            if demo:
                raise
            callback.set_result(("unavailable", None))


class Desk:
    def __init__(self, app, job, display):
        self.app, self.job, self.display = app, job, display
        self.streams = set()
        self.permission = None
        self.manual = asyncio.Event()
        self.env = None

    async def send(self, event, body=None):
        path = "/".join((self.job["tenant"], self.job["id"], self.job["run"], event))
        return await post(self.app, path, body)

    async def disconnect(self):
        self.manual.clear()
        self.permission = None
        streams = list(self.streams)
        for task in streams:
            task.cancel()
        await asyncio.gather(*streams, return_exceptions=True)

    async def scope(self):
        # Only the read-only heartbeat can enter recovery, never credentials or authorization exchange.
        for delay in (0, 0.5, 1, 2, 4):
            if delay:
                await asyncio.sleep(delay)
            try:
                reply = await asyncio.wait_for(self.send("recover" if delay else "scope"), 4)
            except (asyncio.TimeoutError, httpx.TransportError, httpx.HTTPStatusError) as exc:
                if not delay:
                    await self.disconnect()
                if isinstance(exc, httpx.HTTPStatusError):
                    status = exc.response.status_code
                    if status < 500 and status not in (408, 429):
                        raise
                continue
            state = reply["state"]
            if delay and state == "WAITING":
                self.permission = "VIEW"
            return state
        raise RuntimeError("Desktop authorization unavailable")

    async def run(self):
        try:
            with TemporaryDirectory(prefix="seller-") as home:
                event, code = await self.desktop(home)
            # The browser profile and X authority are gone before handback or credential exchange.
            await self.send(event)
            if event != "ready":
                return
            while await self.scope() == "READY":
                await asyncio.sleep(0.5)
            await self.send("complete", {"state": self.job["nonce"], "code": code})
        except asyncio.CancelledError:
            with suppress(httpx.HTTPError):
                await self.send("blocked")
            raise
        except Exception as error:
            if not isinstance(error, httpx.HTTPStatusError) or error.response.status_code not in (403, 404, 409):
                log.warning("Seller desktop interrupted (%s)", type(error).__name__)
            with suppress(httpx.HTTPError):
                await self.send("blocked")
        finally:
            desks.pop(self.job["run"], None)

    async def desktop(self, home, *, startup=False):
        display = ":" + str(self.display)
        auth = home + "/.Xauthority"
        self.env = environment(home, display)
        Path(auth).touch(mode=0o600)
        cookie = await asyncio.create_subprocess_exec("xauth", "-f", auth, "add", display, ".",
                                                      secrets.token_hex(16), env=self.env)
        try:
            if await asyncio.wait_for(cookie.wait(), 3):
                raise RuntimeError("X authorization unavailable")
        finally:
            await terminate(cookie)
        x11 = await asyncio.create_subprocess_exec("Xvfb", display, "-screen", "0", "1024x720x24",
                                                   "-nolisten", "tcp", "-auth", auth, env=self.env)
        context = navigation = None
        try:
            for _ in range(100):
                if x11.returncode is not None:
                    raise RuntimeError("X display unavailable")
                if Path(f"/tmp/.X11-unix/X{self.display}").is_socket():
                    break
                await asyncio.sleep(0.04)
            else:
                raise RuntimeError("X display startup timed out")
            context = await self.app.state.pw.chromium.launch_persistent_context(
                home + "/browser", headless=False, env=self.env, no_viewport=True,
                chromium_sandbox=self.app.state.sandbox,
                args=["--kiosk", "--window-position=0,0", "--window-size=1024,720", "--disable-extensions",
                      "--disable-save-password-bubble", "--disable-session-crashed-bubble", "--no-first-run",
                      "--disable-background-networking", "--disable-sync", "--no-default-browser-check"],
                locale=self.job["region"]["locale"], timezone_id=self.job["region"]["zone"],
                accept_downloads=False, service_workers="block")
            page = context.pages[0]
            context.on("page", lambda popup: asyncio.create_task(popup.close()))
            await context.route_web_socket("**/*", lambda ws: ws.close())
            page.on("filechooser", lambda chooser: asyncio.create_task(chooser.set_files([])))
            page.on("download", lambda download: asyncio.create_task(download.cancel()))
            await page.set_content(WAITING)
            if startup:
                await asyncio.wait_for(probe(self.env), 6)
                return
            self.permission = "VIEW"
            await self.send("opened")
            callback = asyncio.get_running_loop().create_future()
            while True:
                if page.is_closed() or x11.returncode is not None:
                    raise RuntimeError("desktop unavailable")
                state = await self.scope()
                if state == "MANUAL" and navigation is None:
                    # All view-only RFB processes must exit BEFORE navigating to a sign-in page.
                    await self.disconnect()
                    navigation = asyncio.create_task(protect(page, self.job, callback))
                if state == "SUSPENDED" and self.permission:
                    await self.disconnect()
                if navigation and navigation.done() and not callback.done():
                    navigation.result()
                    if state == "MANUAL":
                        self.permission = "CONTROL"
                        self.manual.set()
                if callback.done():
                    await self.disconnect()
                    break
                await asyncio.sleep(0.4)
        finally:
            await self.disconnect()
            if navigation:
                navigation.cancel()
                await asyncio.gather(navigation, return_exceptions=True)
            if context:
                with suppress(Exception):
                    await context.close()
            await terminate(x11)
        return callback.result()


async def startup_check(app):
    desk = Desk(app, {"region": {"locale": "en-US", "zone": "UTC"}}, 81)
    with TemporaryDirectory(prefix="seller-probe-") as home:
        await desk.desktop(home, startup=True)


async def worker(app, research):
    try:
        while True:
            async with app.state.allocation:
                if len(desks) < 2 and len(desks) + len(research) < 4:
                    try:
                        job = await post(app, "claim", saturated(research, desks))
                        app.state.last_claim = monotonic()
                        if job and (not PRIVATE_WORKSPACE or job["tenant"].lower() == PRIVATE_WORKSPACE.lower()):
                            display = next(i for i in (81, 82) if all(d.display != i for d in desks.values()))
                            desk = Desk(app, job, display)
                            desks[job["run"]] = desk
                            desk.task = asyncio.create_task(desk.run())
                    except httpx.HTTPError:
                        pass
            await asyncio.sleep(1)
    finally:
        tasks = [d.task for d in desks.values()]
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


@router.websocket(PREFIX + "{channel}")
async def connect(ws: WebSocket, channel: str):
    host = ws.headers.get("host", "")
    origin = ws.headers.get("origin", "")
    sid = ws.cookies.get("ECOM_DESKTOP")
    secure = origin == "https://" + host
    if len(channel) != 24 or not sid or not (secure or (origin == "http://" + host and urlsplit(origin).hostname in ("localhost", "127.0.0.1", "::1"))):
        await ws.close(code=1008)
        return
    await ws.accept()
    try:
        ref = Access.model_validate_json(await asyncio.wait_for(ws.receive_text(), 5))
        desk = desks.get(str(ref.run))
        if (not desk or desk.job["tenant"] != ref.tenant or desk.job["id"] != str(ref.id)
                or (not secure and not desk.job["demo"])):
            return
        auth = {"ticket": str(ref.ticket), "session": hashlib.sha256(sid.encode()).hexdigest()}
        mode = (await desk.send("ticket", {**auth, "connect": True}))["permission"]
        if mode == "CONTROL":
            await asyncio.wait_for(desk.manual.wait(), 28)
        if desk.permission != mode:
            return

        async def authorize():
            grant = await desk.send("ticket", {**auth, "connect": False})
            if desk.permission != mode or grant["permission"] != mode:
                raise ValueError("revoked")

        await authorize()
        task = asyncio.create_task(relay(ws, desk.env, mode == "VIEW", authorize))
        desk.streams.add(task)
        try:
            await asyncio.gather(task, return_exceptions=True)
        finally:
            desk.streams.discard(task)
    except Exception:
        pass  # No session identifiers, input bytes or callback URLs in logs.
    finally:
        with suppress(Exception):
            await ws.close()
