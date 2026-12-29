import importlib.util
from pathlib import Path
from unittest import TestCase
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("selection_agent", Path(__file__).parents[1] / "ecom-agent/main.py")
agent = importlib.util.module_from_spec(spec)
spec.loader.exec_module(agent)


class SelectionBenchmark(TestCase):
    def test_fixed_labels(self):
        run = agent.benchmark()
        self.assertEqual((8, 8), (len(run["rows"]), run["passed"]))

    def test_bad_ranking_is_detected(self):
        with patch.object(agent, "rules", return_value=[]):
            self.assertEqual(0, agent.benchmark()["passed"])
