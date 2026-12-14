import unittest

from context_evaluation import cluster_delta, measure


class ContextEvaluationTest(unittest.TestCase):
    def test_best_hit_uses_same_target_set_in_both_orders(self):
        key = {"kind": "recorded", "ranks": [6, 7]}
        scores = measure([1, 7, 2, 3, 4, 5, 6], key, 7)
        self.assertEqual(scores["gain5"], 1)
        self.assertEqual(scores["rr_after"], .5)
        self.assertEqual(scores["rr_before"], 1/6)
        self.assertEqual(scores["loss5"], 0)
        self.assertEqual(scores["up"], 1)
        self.assertEqual(measure([1, 3, 4, 5, 6, 2], {"kind": "authored", "ranks": [2]}, 6)["loss5"], 1)

    def test_opposite_intents_and_unjudged_movement(self):
        for a, b, improved in [(2, 3, 0), (3, 2, 1)]:
            result = measure([1, 3, 2], {"kind": "scenario", "ranks": [a, b]}, 3)
            self.assertEqual(result["after"], improved)
            self.assertEqual(result["before"], 1-improved)
        result = measure([1, 3, 2], {"kind": "equipment", "ranks": []}, 3)
        self.assertEqual(result["moved5"], 1)
        self.assertNotIn("hit5_after", result)

    def test_cluster_weights_and_changed_winner(self):
        self.assertEqual(cluster_delta({"a": [1], "b": [-1]*8})["mean"], 0)
        for invalid in ([2, 1, 3], [1, 2, 2], [1, 4], []):
            with self.assertRaises(ValueError):
                measure(invalid, {"kind": "equipment", "ranks": []}, 3)
