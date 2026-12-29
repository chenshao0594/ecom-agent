from unittest import TestCase
from unittest.mock import Mock, patch
from uuid import NAMESPACE_URL, uuid5

from infra.demo import demo_batch, token_demo


@patch("infra.demo.time.sleep", return_value=None)
class DemoBatches(TestCase):
    def test_token_demo_skips_custom_or_paid_policies_and_non_demo_services(self, _):
        for demo, revision, engine in [(True, 1, "LIVE"), (True, 2, "RULES"), (True, 1, "REPLAY"), (False, 0, "RULES")]:
            merchant = Mock(tenant="voyage")
            platform = Mock()
            platform.request.return_value = {"demo": demo, "cards": [{"engine": engine, "revision": revision}]}
            with patch("builtins.print"):
                token_demo(merchant, platform)
            platform.request.assert_called_once_with("/api/platform/usage/voyage/research")
            merchant.api.assert_not_called()
            merchant.upload.assert_not_called()

    def test_stopped_settlement_uses_stable_replacement_and_keeps_the_same_book(self, _):
        merchant = Mock()
        done = {"batch": {"state": "SUCCEEDED"}, "totals": []}
        merchant.api.side_effect = [
            {"id": "old"}, {"batch": {"state": "STOPPED"}},
            {"id": "new"}, {"batch": {"state": "QUEUED"}}, done,
        ]
        payload = {"bookId": "book", "day": "2026-01-01"}
        self.assertEqual(("new", done), demo_batch(merchant, "/settlements", payload, "settlement", "run", "结算"))
        calls = merchant.api.call_args_list
        for index, key in [(0, "settlement-v1/run"), (2, "settlement-retry/old")]:
            self.assertEqual(("/settlements", "POST", {**payload, "requestId": str(uuid5(NAMESPACE_URL, key))}),
                             calls[index].args)

    def test_sync_waits_for_incomplete_window_before_starting_replacement(self, _):
        merchant = Mock()
        done = {"state": "SUCCEEDED", "since_sec": 10}
        merchant.api.side_effect = [
            {"id": "late"}, {"state": "RUNNING", "since_sec": 11}, {"state": "SUCCEEDED", "since_sec": 11},
            {"id": "failed"}, {"state": "FAILED"}, {"id": "covered"}, done,
        ]
        self.assertEqual(("covered", done), demo_batch(merchant, "/runs", {"from": "2026-01-01"}, "tiktok-sync",
                                                        "store/day", "同步", start=10))
        self.assertEqual(("/runs/late",), merchant.api.call_args_list[2].args)

    def test_current_failure_is_reported_without_starting_another_job(self, _):
        merchant = Mock()
        merchant.api.side_effect = [
            {"id": "running"}, {"state": "RUNNING"}, {"state": "FAILED", "message": "店铺已停用"},
        ]
        with self.assertRaisesRegex(RuntimeError, "店铺已停用"):
            demo_batch(merchant, "/runs", {}, "tiktok-sync", "store/day", "同步", start=10)
        self.assertEqual(3, merchant.api.call_count)
