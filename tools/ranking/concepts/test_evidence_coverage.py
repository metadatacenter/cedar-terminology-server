import unittest

from evidence_coverage import coverage


class EvidenceCoverageTest(unittest.TestCase):
    def test_requires_defining_members_and_does_not_count_imports_as_votes(self):
        def member(source, defining, iri, path):
            return dict(source=source, defining=defining, iri=iri, ancestors=path, definition="")

        trace = dict(id="id", query="term", candidate=[
            dict(tier=1, position=1), dict(tier=2, position=3), dict(tier=2, position=2)])
        child = member("A", True, "B", ["P", "A"])
        evidence = dict(id="id", query="term", evidence={
            "1": [member("A", True, "A", [])], "2": [child, child],
            "3": [member("B", False, "B", ["A"])]})
        small = coverage(trace, evidence, 2)
        self.assertEqual(0, small["ancestor_link_groups"])
        self.assertEqual(1, small["any_parent_groups"])
        full = coverage(trace, evidence, 3)
        self.assertEqual(1, full["ancestor_link_groups"])
        self.assertEqual(0, full["parent_link_groups"])
        self.assertEqual(0, full["two_sources_groups"])
        evidence["evidence"]["2"].append(member("B", True, "B", ["P", "A"]))
        alias = coverage(trace, evidence, 3)
        self.assertEqual(1, alias["two_acronyms_groups"])
        self.assertEqual(0, alias["two_sources_groups"])
        trace["candidate"][0]["tier"] = 2
        self.assertEqual(0, coverage(trace, evidence, 3)["ancestor_link_groups"])

    def test_misaligned(self):
        with self.assertRaisesRegex(ValueError, "misaligned"):
            coverage(dict(id="x", query="q", candidate=[]), dict(id="y", query="q", evidence={}), 5)
