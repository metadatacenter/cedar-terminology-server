from collections import Counter
import unittest

from source_cases import identify
from source_evaluation import measure, ranks


def row(source, iri, **kwargs):
    return dict(source=source, iri=iri, version="v1", obsolete=False, imported=False, match="termLabel") | kwargs


class WithinSourceTest(unittest.TestCase):
    def test_authored_requires_exact_pair_and_release_if_present(self):
        group = [row("A", "shared"), row("B", "shared"), row("B", "stable")]
        stats = Counter()
        choices = [("shared", "B", ""), ("shared", "C", ""), ("stable", "B", "v0")]
        self.assertEqual(identify("authored", choices, group, stats), [1])
        self.assertEqual(stats["source_missing"], 1)
        self.assertEqual(stats["release_or_duplicate"], 1)

    def test_single_source_or_ambiguous_iri_gives_no_credit(self):
        stats = Counter()
        answer = [("shared", "", "")]
        self.assertFalse(identify("recorded", answer, [row("A", "shared"), row("A", "x")], stats))
        self.assertFalse(identify("recorded", answer, [row("A", "shared"), row("B", "shared")], stats))
        self.assertEqual(stats["single"], 1)
        self.assertEqual(stats["ambiguous"], 1)
        self.assertEqual(identify("recorded", answer, [row("A", "shared"), row("B", "y")], stats), [0])

    def test_multiple_rows_per_source_and_guardrails(self):
        group = [row("X", "x"), row("X", "y"), row("Y", "z"), row("Z", "q", imported=True)]
        before = ranks(group, [0, 1, 2, 3], 2)
        self.assertEqual(before, (2, 3))
        self.assertEqual(measure(before, ranks(group, [2, 0, 1, 3], 2))["gain"], 1)
        self.assertEqual(ranks(group, [0, 1, 2, 3], 1), (1, 2))
        for order in ([0, 1, 1, 3], [1, 0, 2, 3], [0, 1, 3, 2]):
            with self.assertRaises(ValueError):
                ranks(group, order, 2)

    def test_cross_template_control_drops_original_and_preserves_query_context(self):
        import random
        from source_cases import alternative_profiles
        items = [dict(field="target", template="self", sources=["A", "A"], neighbors=[], swaps=[0])]
        profiles = {("authored", 2, 1): {"self": {((), ("A", "A"))}, "other": {(("name",), ("B", "B"))}}}
        alternative_profiles(items, [{"kind": "authored"}], profiles, 3, random.Random(1))
        self.assertEqual(items[0]["swaps"], [1, 1, 1])
        self.assertEqual(items[1]["sources"], ("B", "B"))
        self.assertEqual((items[1]["field"], items[1]["template"]), ("", ""))
        self.assertEqual((items[0]["field"], items[0]["template"]), ("target", "self"))

    def test_unavailable_donor_never_changes_source_votes(self):
        import random
        from source_cases import alternative_profiles
        items = [dict(field="target", template="self", sources=["A"], neighbors=[], swaps=[5])]
        profiles = {("recorded", 1, 0): {"self": {((), ("A",))}}}
        alternative_profiles(items, [{"kind": "recorded"}], profiles, 3, random.Random(1))
        self.assertEqual(items[0]["swaps"], [0, 0, 0])
