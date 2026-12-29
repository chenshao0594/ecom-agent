"""No real site, browser or server is contacted."""
import asyncio
import importlib.util
import json
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch
from uuid import uuid4

import httpx

root = Path(__file__).resolve().parents[1] / "ecom-computer"
sys.path.insert(0, str(root))
spec = importlib.util.spec_from_file_location("research_browser", root / "main.py")
research = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = research
spec.loader.exec_module(research)


class ResearchIsolationTest(unittest.IsolatedAsyncioTestCase):
    async def test_same_host_and_recheck_never_inherit_cookies_or_publish_signed_queries(self):
        seen = []
        def site(request):
            seen.append(request.headers.get("cookie"))
            return httpx.Response(200, text="ok", headers={"content-type": "text/html",
                                                          "set-cookie": "session=private; Path=/; Secure"})

        factory = httpx.AsyncClient
        def client(**kwargs):
            self.assertFalse(kwargs["follow_redirects"])
            self.assertFalse(kwargs["trust_env"])
            return factory(**kwargs, transport=httpx.MockTransport(site))

        with TemporaryDirectory() as directory, patch.dict("os.environ", {"CATALOG_DIR": directory}), \
                patch.object(research.httpx, "AsyncClient", side_effect=client):
            url = "https://samples.invalid/catalog"
            catalog = {"first": {"https": url + "?sig=first#private"}, "second": {"https": url + "?sig=second"}}
            Path(directory, "sources.json").write_text(json.dumps(catalog))
            first = await research.source_document("first")
            second = await research.source_document("second")
            self.assertEqual(first, await research.source_document("first"))
            self.assertEqual(("ok", url), first[:2])
            self.assertEqual(first[:2], second[:2])
            self.assertNotEqual(first[2], second[2])
            self.assertEqual([None, None, None], seen)

    async def test_local_sample_has_one_unambiguous_identity(self):
        with patch.dict("os.environ", {"CATALOG_DIR": str(root / "catalog")}):
            text, _, _ = await research.source_document("travel-us")
        self.assertTrue(research.read_facts(text)[2])
        for marker in ("shop", "market"):
            with self.assertRaisesRegex(ValueError, "ambiguous identity"):
                research.read_facts(text + f'<meta name="ecom-{marker}" content="another">')

    async def test_only_same_tenant_and_task_can_reuse_a_run(self):
        ref = research.Run(tenant="first", task=uuid4(), run=uuid4())
        research.app.state.allocation = asyncio.Lock()
        with patch.dict(research.sessions, {ref.run: research.Session(ref)}), \
                patch.object(research, "server", AsyncMock(return_value={"status": "RUNNING"})):
            self.assertEqual({"run": ref.run}, await research.collect(ref))
            for change in ({"tenant": "other"}, {"task": uuid4()}):
                with self.assertRaises(research.HTTPException) as failure:
                    await research.collect(ref.model_copy(update=change))
                self.assertEqual(409, failure.exception.status_code)
                self.assertEqual(ref, research.sessions[ref.run].ref)

    async def test_revocation_during_screenshot_discards_frame(self):
        ref = research.Run(tenant="first", task=uuid4(), run=uuid4())
        ws = AsyncMock()
        ws.receive_json.return_value = {**ref.model_dump(), "ticket": uuid4()}
        page = SimpleNamespace(screenshot=AsyncMock(return_value=b"private"))
        grant = {"mode": "view"}
        authorize = AsyncMock(side_effect=[grant, grant, research.HTTPException(403)])
        with patch.dict(research.sessions, {ref.run: research.Session(ref, page=page)}), \
                patch.object(research, "server", authorize):
            await research.live(ws)
            page.screenshot.assert_awaited_once()
            ws.send_json.assert_not_awaited()
            ws.close.assert_awaited_once_with(1008)


if __name__ == "__main__":
    unittest.main()
