import importlib.util
from pathlib import Path
from unittest import TestCase
from unittest.mock import AsyncMock, patch
from types import SimpleNamespace
from uuid import uuid4
import asyncio
import json
import tempfile

spec = importlib.util.spec_from_file_location("selection_agent", Path(__file__).parents[1] / "ecom-agent/main.py")
agent = importlib.util.module_from_spec(spec)
spec.loader.exec_module(agent)


class SelectionBenchmark(TestCase):
    def test_imported_labels_score_independently(self):
        source = (Path(__file__).parents[1] / "examples/industry.csv").read_text()
        result = agent.industry(agent.Samples(csv=source))
        self.assertEqual(1, result["passed"])
        self.assertEqual([2], result["rows"][1]["actual"])
        for bad in ("", source.replace("leash", "collar"), source.replace(",1\n", ",2\n"),
                    source.replace("15,3","NaN,3"), source.replace("超出预算,", "预算内,1")):
            with self.assertRaises(ValueError):
                agent.parse_samples(bad)

    def test_custom_model_evaluation_redacts_identifiers_and_scores_in_original_order(self):
        self.credentials()
        source = (Path(__file__).parents[1] / "examples/industry.csv").read_text()
        req = agent.Trial(tenant="a", project="proj_a", run=uuid4(), engine="LIVE", model="fixture", sample=source)
        client = AsyncMock()
        client.chat.completions.create.return_value = SimpleNamespace(
            id="custom", usage=SimpleNamespace(prompt_tokens=100, completion_tokens=10),
            choices=[SimpleNamespace(message=SimpleNamespace(content='{"answers":[[1],[1]]}'))])
        with patch.object(agent, "AsyncOpenAI") as factory:
            factory.return_value.__aenter__.return_value = client
            result = asyncio.run(agent.trial(req))
            prompt = client.chat.completions.create.await_args.kwargs["messages"][0]["content"]
            for field in ["case-1", "宠物用品", "leash", "collar", "expected", "rank"]:
                self.assertNotIn(field, prompt)
            self.assertEqual(2, result["report"]["passed"])
            req.engine = "REPLAY"
            self.assertEqual(1, asyncio.run(agent.trial(req))["report"]["passed"])
            client.chat.completions.create.assert_awaited_once()

    def test_too_large_custom_suite_is_rejected_before_model_invocation(self):
        header = "industry,case_id,sku,price,profit_low,budget,rank"
        rows = [f"T,C{i},S{j},999999999.9999,199999999.9999,预算内,{1 if j == 0 else ''}"
                for i in range(100) for j in range(20)]
        req = agent.Trial(tenant="a", project="proj_a", run=uuid4(), engine="LIVE", model="fixture",
                          sample="\n".join([header] + rows))
        with patch.object(agent, "AsyncOpenAI") as factory:
            self.assertEqual({"rejected": "size"}, asyncio.run(agent.trial(req)))
            factory.assert_not_called()

    def test_fixed_labels(self):
        run = agent.benchmark()
        self.assertEqual((20, 20), (len(run["rows"]), run["passed"]))

        self.assertEqual(7,len(run["groups"]))
        for case in agent.benchmark_cases():
            if "products" in case:
                self.assertEqual(len(case["products"]),len(case["options"]))
        self.assertEqual(2,run["groups"]["厨房工具"]["passed"])

    def test_bad_ranking_is_detected(self):
        with patch.object(agent, "rules", return_value=[]):
            self.assertEqual(0, agent.benchmark()["passed"])

    def test_untrusted_answers(self):
        for bad in (None, [], "x", [[True]]*20, [[1.0]]*20):
            self.assertEqual(0, agent.score_cases(bad)["passed"])
        answers = [case["expected"] for case in agent.benchmark()["rows"]]
        answers[0] = []
        self.assertEqual(19, agent.score_cases(answers)["passed"])

    def credentials(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        path = Path(folder.name) / "keys.json"
        path.write_text(json.dumps({"a":{"project":"proj_a","apiKey":"test-only"}}))
        env = patch.dict("os.environ", {"MODEL_KEYS_DIR":folder.name,"OPENAI_MODEL":"fixture"})
        env.start()
        self.addCleanup(env.stop)
        return path

    def test_project_mismatch_duplicate_or_absent_key_fails_closed(self):
        path = self.credentials()
        self.assertIsNone(agent.project_credentials("b","proj_a"))
        self.assertIsNone(agent.project_credentials("a","proj_b"))
        path.write_text(json.dumps({"a":{"project":"proj_a","apiKey":"k"},"b":{"project":"proj_b","apiKey":"k"}}))
        self.assertIsNone(agent.project_credentials("a","proj_a"))
        path.write_text("unreadable")
        self.assertIsNone(agent.project_credentials("a","proj_a"))

    def test_live_adapter_does_not_send_labels_and_keeps_usage_on_invalid_output(self):
        req = agent.Trial(tenant="a",project="proj_a",run=uuid4(),engine="LIVE",model="fixture")
        client = AsyncMock()
        response = SimpleNamespace(usage=SimpleNamespace(prompt_tokens=150,completion_tokens=47),
                                   id="receipt-1",choices=[SimpleNamespace(message=SimpleNamespace(content="incomplete"))])
        client.chat.completions.create.return_value = response
        self.credentials()
        with patch.object(agent,"AsyncOpenAI") as factory:
            factory.return_value.__aenter__.return_value=client
            result = asyncio.run(agent.trial(req))
            self.assertEqual((150,47,"receipt-1",0),
                (result["input"],result["output"],result["reference"],result["report"]["passed"]))
            factory.assert_called_once_with(api_key="test-only",project="proj_a",timeout=42,max_retries=0)
            client.chat.completions.create.assert_awaited_once()
            prompt = json.dumps(client.chat.completions.create.await_args.kwargs["messages"],ensure_ascii=False)
            self.assertNotIn("expected",prompt)
            self.assertNotIn("利润率优先于利润额",prompt)

    def test_deployment_mismatch_performs_no_request(self):
        req = agent.Trial(tenant="a",project="proj_a",run=uuid4(),engine="LIVE",model="old-version")
        with patch.dict("os.environ", {"OPENAI_MODEL":"new-version"}),patch.object(agent,"AsyncOpenAI") as factory:
            self.assertEqual({"unavailable":True},asyncio.run(agent.trial(req)))
            factory.assert_not_called()
