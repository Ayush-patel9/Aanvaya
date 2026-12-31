import unittest

from analysis_engine import INCONCLUSIVE, REGRESSION, STABLE, compare_release, rank_candidates

RULES = {"minimumRequests": 100, "errorRateIncrease": 0.02,
         "latencyRelativeIncrease": 0.25, "latencyAbsoluteIncreaseSeconds": 0.05}


class ReleaseAnalysisTest(unittest.TestCase):
    def compare(self, before, after):
        return compare_release({"rules": RULES, "telemetry": {
            "status": "COLLECTED", "before": before, "after": after,
        }})

    def test_error_regression_uses_matched_rates_and_statistical_threshold(self):
        result = self.compare({"requestCount": 500, "serverErrorRate": 0.02},
                              {"requestCount": 500, "serverErrorRate": 0.20})
        self.assertEqual(result["status"], REGRESSION)
        self.assertEqual(result["absoluteIncrease"], 0.18)
        signal = result["signals"]["serverErrorRate"]
        self.assertGreater(signal["zScore"], signal["criticalZ"])

    def test_latency_at_threshold_and_steady_release(self):
        before = {"requestCount": 100, "serverErrorRate": 0, "p95LatencySeconds": 0.20}
        self.assertEqual(self.compare(before, before)["status"], STABLE)
        self.assertEqual(self.compare(before, {**before, "p95LatencySeconds": 0.25})["status"], REGRESSION)
        self.assertEqual(self.compare(before, {**before, "p95LatencySeconds": 0.249})["status"], STABLE)

    def test_missing_and_insufficient_traffic_stay_inconclusive(self):
        self.assertEqual(self.compare({}, {})["status"], INCONCLUSIVE)
        low = {"requestCount": 99, "serverErrorRate": 0}
        self.assertEqual(self.compare(low, low)["reason"], "Traffic is below the configured minimum")
        sparse = self.compare({"requestCount": 100, "serverErrorRate": 0},
                              {"requestCount": 100, "serverErrorRate": 0.02})
        self.assertEqual(sparse["signals"]["serverErrorRate"]["status"], INCONCLUSIVE)

    def test_rank_preserves_evidence_ties_and_optional_model_order(self):
        candidates = [
            {"operation": name, "signal": "ERROR_SPAN", "baselineTraceCount": 1,
             "releaseTraceCount": count, "modelScore": score}
            for name, count, score in [("z", 4, 0.8), ("a", 4, 0.1), ("b", 2, 0.9)]
        ]
        self.assertEqual(rank_candidates({"candidates": candidates, "useModel": False})["order"], [1, 0, 2])
        self.assertEqual(rank_candidates({"candidates": candidates, "useModel": True})["order"], [2, 0, 1])
        self.assertEqual(rank_candidates({"candidates": [], "useModel": True})["order"], [])
