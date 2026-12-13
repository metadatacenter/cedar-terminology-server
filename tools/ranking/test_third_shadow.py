import copy
import unittest

from third_shadow import bonus, observe


class ShadowTests(unittest.TestCase):
    def setUp(self):
        self.sources = [dict(sourceAcronym=a, sourceSystem="bioportal", authority="obofoundry",
                             served="local", version={"id": a}) for a in "ABCDEF"]
        self.rows = [dict(termLabel="Week", termIri=a, termType="class", sourceAcronym=a,
                          sourceSystem="bioportal", obsolete=False, matchType="termLabel") for a in "ABCDEF"]
        self.data = dict(request=dict(query="week", types=["class"], limit=25, offset=0),
                         response=dict(query="week", sources=self.sources, results={"class": {"collection": self.rows}}),
                         previous=[dict(source="E", iri="hour")])

    def decision(self, evidence=lambda *_: (True, .5)):
        before = copy.deepcopy(self.data)
        result = observe(self.data, evidence)
        self.assertEqual(before, self.data)
        return result["index"]

    def graduated(self, third, fourth, fifth):
        scores = dict(zip("ABCDE", [1, .99, third, fourth, fifth]))
        return observe(self.data, lambda hit, *_: (True, scores[hit[0]]), "graduated")

    def test_graduated_uses_distinct_earlier_iris(self):
        prefix = self.data["previous"]
        self.assertEqual(bonus(prefix, "graduated"), .06)
        self.assertIsNone(self.graduated(.8, .75, .7)["index"])
        prefix.append(dict(prefix[0]))
        self.assertEqual(bonus(prefix, "graduated"), .06)
        prefix.append(dict(source="E", iri="day"))
        self.assertEqual(bonus(prefix, "graduated"), .12)
        self.assertEqual(self.graduated(.8, .75, .7)["index"], 4)
        prefix.append(dict(source="E", iri="year"))
        self.assertEqual(bonus(prefix, "graduated"), .12)
        prefix.append(dict(source="C", iri="other"))
        self.assertEqual(bonus(prefix, "graduated"), 0)
        self.assertIsNone(self.graduated(.8, .8, .8)["index"])

    def test_small_bonus_only_promotes_if_it_beats_third(self):
        self.assertEqual(self.graduated(.75, .74, .70)["index"], 4)
        for third in (.76, .7602, .85):
            result = self.graduated(third, .74, .70)
            self.assertIsNone(result["index"])
            self.assertEqual(result["reason"], "bonus insufficient")

    def test_graduated_abstains_on_pins_mixed_history_and_scope(self):
        for prefix in ([], [dict(source="E", iri="x", version="pin")],
                       [dict(source="C", iri="x"), dict(source="E", iri="y")]):
            self.data["previous"] = prefix
            self.assertIsNone(self.graduated(.75, .74, .7)["index"])
        self.data["previous"] = [dict(source="E", iri="x")]
        self.data["request"]["sources"] = [{"sourceAcronym": "E"}]
        self.assertEqual(self.graduated(.75, .74, .7)["reason"], "scope")

    def test_graduated_cannot_cross_priority_tiers(self):
        evidence = lambda hit, *_: (hit[0] != "E", .8)
        self.assertIsNone(observe(self.data, evidence, "graduated")["index"])

    def test_only_fourth_and_fifth_are_candidates(self):
        for source, expected in zip("ABCDEF", [None, None, None, 3, 4, None]):
            self.data["previous"][0]["source"] = source
            self.assertEqual(self.decision(), expected)

    def test_intentional_switch_cannot_be_predicted_from_more_history(self):
        self.data["previous"].append(dict(source="E", iri="day"))
        self.assertEqual(self.decision(), 4)
        self.data["previous"].append(dict(source="C", iri="month"))
        self.assertIsNone(self.decision())

    def test_no_context_pins_and_repeats(self):
        for value in ([], [dict(source="E", iri="hour", version="v")], [dict(source="E", iri="B")]):
            self.data["previous"] = value
            self.assertIsNone(self.decision())

    def test_restricted_stale_and_non_term_queries(self):
        original = self.data["request"]
        for changes in (dict(sources=[{"sourceAcronym": "E"}]), dict(types=["branch"]),
                        dict(offset=25), dict(query="year"), dict(lang="en"), dict(includeVersions=True)):
            self.data["request"] = dict(original, **changes)
            self.assertIsNone(self.decision())

    def test_uncertain_identity_and_bad_tier(self):
        for key, value in (("obsolete", True), ("sourceSystem", "other"), ("matchType", "synonym")):
            before = self.rows[3][key]
            self.rows[3][key] = value
            self.assertIsNone(self.decision())
            self.rows[3][key] = before
        self.assertIsNone(self.decision(lambda hit, *_: (hit[0] != "D", .5)))
        self.assertIsNone(self.decision(lambda *_: None))
        self.sources.append(self.sources[-1])
        self.assertIsNone(self.decision())

    def test_evidence_error_never_changes_response(self):
        def broken(*_):
            raise OSError("unavailable catalog")
        self.assertIsNone(self.decision(broken))
        self.assertEqual(observe(self.data, broken)["reason"], "comparison error")
