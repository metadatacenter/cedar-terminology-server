import unittest

from evaluate import PreferencePair
from semantic_evaluation import compare


class SemanticEvaluationTest(unittest.TestCase):
    def test_scores_only_observed_alternatives_and_tracks_both_directions(self):
        prefs = [PreferencePair(x, y, "example") for x, y in
                 [("term", "b"), ("b", "A"), ("C", "d"), ("X", "c")]]
        counts, flips = compare(["Term", "a", "b", "c", "d"], ["Term", "b", "a", "d", "c"], prefs)
        self.assertEqual(counts["involves_first"], 1)
        self.assertEqual(counts["pairs"], 2)
        self.assertEqual(counts["unavailable"], 1)
        self.assertEqual(counts["macro_sum"], 0)
        self.assertEqual([f["change"] for f in flips], ["corrected", "broken"])

    def test_zero_coverage_and_permutations(self):
        counts, flips = compare([], [], [])
        self.assertEqual(counts["pairs"], 0)
        self.assertEqual(flips, [])
        for other in (["a"], ["b", "a"], ["a", "a"]):
            with self.assertRaises(ValueError):
                compare(["a", "b"], other, [])
