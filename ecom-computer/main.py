"""Read-only research sessions. Java authorizes each session and each human input."""
import asyncio
import base64
import html
import json
import os
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass, field
from datetime import date
from pathlib import Path
from time import monotonic
from urllib.parse import urlsplit
from uuid import UUID

import desktop
import isolation
from tempfile import TemporaryDirectory
import httpx
from bs4 import BeautifulSoup
from fastapi import APIRouter, FastAPI, HTTPException, WebSocket, WebSocketDisconnect
from playwright.async_api import async_playwright
from pydantic import BaseModel, ConfigDict, Field


class Run(BaseModel):
    model_config = ConfigDict(extra="forbid")
    tenant: str = Field(pattern=r"^[a-zA-Z0-9_-]{1,64}$")
    task: UUID
    run: UUID


class Connection(Run):
    ticket: UUID


@dataclass
class Session:
    ref: Run
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    page: object = None
    worker: asyncio.Task = None


sessions: dict[UUID, Session] = {}
ROLE = os.getenv("BROWSER_ROLE", "research")
if ROLE not in ("research", "seller"):
    raise ValueError("BROWSER_ROLE must be research or seller")
ROOT = Path(__file__).resolve().parent


@asynccontextmanager
async def lifespan(app):
    async with httpx.AsyncClient(timeout=8, follow_redirects=False, trust_env=False) as client, async_playwright() as pw:
        app.state.client = client
        app.state.sandbox = isolation.sandbox_enabled()
        app.state.allocation = asyncio.Lock()
        app.state.pw = pw
        app.state.last_claim = None
        jobs = []
        if ROLE == "seller":
            await asyncio.wait_for(desktop.startup_check(app), 40)
            app.state.worker = asyncio.create_task(desktop.worker(app, sessions))
            jobs.append(app.state.worker)
        else:
            with TemporaryDirectory(prefix="research-probe-") as directory:
                context = await research_context(directory)
                try:
                    page = context.pages[0] if context.pages else await context.new_page()
                    await page.set_content("<main>offline</main>")
                    await page.screenshot(type="jpeg", timeout=3500)
                finally:
                    await context.close()
        try:
            yield
        finally:
            jobs.extend(s.worker for s in sessions.values())
            for job in jobs:
                job.cancel()
            await asyncio.gather(*jobs, return_exceptions=True)


app = FastAPI(title="Ecom 只读调研现场", lifespan=lifespan)
if ROLE == "seller":
    app.include_router(desktop.router)
research = APIRouter()


async def server(ref, action, body=None):
    path = f'{os.environ["SERVER_URL"]}/internal/computer/{ref.tenant}/{ref.task}/{ref.run}/{action}'
    response = await app.state.client.post(path, json=body, headers={"Authorization": "Bearer " + os.environ["COMPUTER_KEY"]})
    response.raise_for_status()
    return response.json() if response.content else {}


async def source_document(key):
    directory = Path(os.environ.get("CATALOG_DIR", ROOT / "catalog")).resolve()
    entry = json.loads((directory / "sources.json").read_text())[key]
    if "file" in entry:
        path = (directory / entry["file"]).resolve()
        if not path.is_relative_to(directory) or path.stat().st_size > 524288:
            raise ValueError("invalid source")
        return path.read_text(), entry["citation"], path
    url = entry["https"]
    parts = urlsplit(url)
    if parts.scheme != "https" or not parts.hostname or parts.username is not None or parts.password is not None:
        raise ValueError("invalid source")
    # The internal API client lives for the entire process. Never share its cookie jar with a
    # research site or carry Set-Cookie state between tenants or manual verification passes.
    async with (httpx.AsyncClient(timeout=8, follow_redirects=False, trust_env=False) as source,
                source.stream("GET", url, headers={"Accept": "text/html"}) as page):
        if page.status_code != 200 or "text/html" not in page.headers.get("content-type", ""):
            raise ValueError("unavailable source")
        raw = bytearray()
        async for chunk in page.aiter_bytes():
            raw.extend(chunk)
            if len(raw) > 524288:
                raise ValueError("source too large")
        # Keep the exact URL only for change detection. Query strings may include signed access.
        return raw.decode("utf-8"), parts._replace(query="", fragment="").geturl(), url


def read_facts(text):
    doc = BeautifulSoup(text, "html.parser")
    shops = doc.select('meta[name="ecom-shop"]')
    markets = doc.select('meta[name="ecom-market"]')
    if len(shops) != 1 or len(markets) != 1:
        raise ValueError("missing or ambiguous identity")
    shop, market = shops[0], markets[0]
    rows = []
    for card in doc.select("article[data-sku][data-spec]")[:30]:
        row = {"sku": card["data-sku"], "spec": card["data-spec"], "sample": card.get("data-sample", "")}
        for key in ("demand", "competitor", "complaint"):
            el = card.select_one(f'[data-field="{key}"]')
            row[key] = el.get_text(" ", strip=True) if el else ""
        if not row["sample"].isascii() or not row["sample"].isdigit() or not 1 <= int(row["sample"]) <= 9999999:
            continue
        if all(isinstance(v, str) and 0 < len(v) <= 1200 for v in row.values()):
            rows.append(row)
    if not rows:
        raise ValueError("no verifiable evidence")
    return shop["content"], market["content"], rows


def reading_view(shop, market, rows, citation):
    # Display only extracted text. Source scripts, links, forms and subresources never enter Chromium.
    esc = html.escape
    cards = []
    for row in rows:
        facts = "".join(f"<p><b>{label}</b>　{esc(row[key])}</p>" for key, label in
                        (("demand", "需求"), ("competitor", "竞品"), ("complaint", "差评")))
        cards.append(f'<article><h2>{esc(row["sku"])} · {esc(row["spec"])}</h2><small>评价样本 {esc(row["sample"])} 条</small>{facts}</article>')
    return f"""<!doctype html><html lang="zh-CN"><meta charset="utf-8">
    <style>body{{max-width:800px;margin:28px auto;font:17px/1.6 sans-serif;color:#1d3043;background:#f6f8fb}}
    article{{background:white;padding:16px 24px;border:1px solid #dce3ed;border-radius:10px;margin:14px 0}}h2{{font-size:20px}}
    small{{color:#526378}}</style><main data-shop="{esc(shop)}" data-market="{esc(market)}">
    <small>{esc(shop)} / {esc(market)} · {date.today().isoformat()}</small><h1>市场资料核对</h1><p>{esc(citation)}</p>
    {''.join(cards)}</main></html>"""


async def research_context(directory):
    return await app.state.pw.chromium.launch_persistent_context(
        directory + "/browser", executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None,
        env=isolation.environment(directory), chromium_sandbox=app.state.sandbox,
        java_script_enabled=False, accept_downloads=False, service_workers="block",
        offline=True, viewport={"width": 920, "height": 650})


async def run_session(session, scope):
    ref = session.ref
    started = monotonic()
    context = None
    home = None
    code = "BROWSER"
    try:
        code = "SOURCE"
        source_key = scope["source"]
        doc, citation, source_id = await source_document(source_key)
        shop, market, rows = read_facts(doc)
        if (shop, market) != (scope["shop"], scope["market"]):
            code = "IDENTITY"
            raise ValueError(code)
        code = "BROWSER"
        home = TemporaryDirectory(prefix="research-")
        context = await research_context(home.name)
        await context.route("**/*", lambda route: route.abort())
        page = context.pages[0] if context.pages else await context.new_page()
        await page.set_content(reading_view(shop, market, rows, citation))
        session.page = page
        await server(ref, "opened")
        while monotonic() - started < 310:
            async with session.lock:
                if page.is_closed():
                    raise RuntimeError("browser session closed")
                scope = await server(ref, "scope")
                if scope["source"] != source_key:
                    code = "CHANGED"
                    raise ValueError(code)
                if scope["status"] == "VERIFYING":
                    code = "SOURCE"
                    latest_doc, latest_citation, latest_id = await source_document(scope["source"])
                    current_shop, current_market, current_rows = read_facts(latest_doc)
                    if (current_shop, current_market) != (shop, market):
                        code = "IDENTITY"
                        raise ValueError(code)
                    if (latest_id, latest_citation, current_rows) != (source_id, citation, rows):
                        code = "CHANGED"
                        raise ValueError(code)
                if scope["status"] == "VERIFYING" or (scope["status"] == "RUNNING" and not scope["review"]):
                    identity = page.locator("main")
                    site = await identity.get_attribute("data-shop"), await identity.get_attribute("data-market")
                    if site != (scope["shop"], scope["market"]):
                        code = "IDENTITY"
                        raise ValueError(code)
                    await server(ref, "capture", {"shop": site[0], "market": site[1], "source": citation, "rows": rows})
                    return
            await asyncio.sleep(0.65)
    except asyncio.CancelledError:
        with suppress(httpx.HTTPError):
            await server(ref, "blocked", {"code": "BROWSER"})
        raise
    except httpx.HTTPStatusError as err:
        if err.response.status_code not in (403, 404, 409):
            with suppress(httpx.HTTPError):
                await server(ref, "blocked", {"code": code})
    except Exception:
        with suppress(httpx.HTTPError):
            await server(ref, "blocked", {"code": code})
    finally:
        try:
            if context:
                with suppress(Exception):
                    await context.close()
        finally:
            sessions.pop(ref.run, None)
            if home:
                home.cleanup()
        with suppress(httpx.HTTPError):
            await server(ref, "usage", {"seconds": max(1, round(monotonic() - started))})


@research.post("/collect", status_code=202)
async def collect(ref: Run):
    try:
        scope = await server(ref, "scope")
    except httpx.HTTPError:
        raise HTTPException(403, "会话授权无效")
    async with app.state.allocation:
        active = sessions.get(ref.run)
        if active and active.ref != ref:
            raise HTTPException(409, "会话标识冲突")
        if active is None:
            if ref.tenant in isolation.saturated(sessions, desktop.desks):
                raise HTTPException(409, "企业并发会话已满")
            if scope["status"] != "RUNNING" or len(sessions) + len(desktop.desks) >= 4:
                raise HTTPException(409, "当前不能分配会话")
            session = Session(ref)
            sessions[ref.run] = session
            session.worker = asyncio.create_task(run_session(session, scope))
    return {"run": ref.run}


@research.websocket("/live")
async def live(ws: WebSocket):
    await ws.accept()
    try:
        raw = await asyncio.wait_for(ws.receive_json(), timeout=5)
        conn = Connection.model_validate(raw)
        ref = Run(**conn.model_dump(exclude={"ticket"}))
        session = sessions.get(ref.run)
        if session is None or session.ref != ref or session.page is None:
            await ws.close(1008)
            return
        ticket = {"ticket": str(conn.ticket), "connect": True}
        await server(ref, "ticket", ticket)
        ticket["connect"] = False
        for _ in range(330):
            async with session.lock:
                await server(ref, "ticket", ticket)
                frame = await session.page.screenshot(type="jpeg", quality=65, timeout=2500)
                # Recheck after a slow capture so revocation during capture discards the frame.
                mode = (await server(ref, "ticket", ticket))["mode"]
            await ws.send_json({"image": base64.b64encode(frame).decode(), "mode": mode})
            try:
                action = await asyncio.wait_for(ws.receive_json(), timeout=1.0)
            except asyncio.TimeoutError:
                continue
            async with session.lock:
                permission = await server(ref, "ticket", ticket)
                if permission["mode"] != "control" or action not in ({"scroll": "up"}, {"scroll": "down"}):
                    await ws.close(1008)
                    return
                await session.page.mouse.wheel(0, 450 if action["scroll"] == "down" else -450)
    except (WebSocketDisconnect, RuntimeError):
        return
    except Exception:
        with suppress(RuntimeError):
            await ws.close(1008)


if ROLE == "research":
    app.include_router(research)


@app.get("/health")
async def health():
    status = {"status": "ok", "role": ROLE, "chromiumSandbox": app.state.sandbox}
    if ROLE == "seller":
        if app.state.worker.done():
            raise HTTPException(503, "卖家桌面调度已停止")
        busy = len(desktop.desks) >= 2
        last = app.state.last_claim
        if desktop.PRIVATE_WORKSPACE:
            status["workspace"] = desktop.PRIVATE_WORKSPACE
        status.update(busy=busy, polling=last is not None and monotonic() - last < 15)
    return status
