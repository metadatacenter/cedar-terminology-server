import io
import unittest

from agreement import compare, grades, utility
from audit_store import definition_key
from benchmark import metrics, ordering, paired, rank
from definition_coverage import annotations
from historical import exclude
from independence import evidence, partition
from review import cases, requests
from ownership import claims, classify
from repeat import verify
from release_review import summarize
import narrowing


class ReplayTests(unittest.TestCase):
    def test_definition(self):
        self.assertLess(definition_key("dc:description", "en-GB", "x"),
                        definition_key("IAO:0000115", "", "x"))
        xml = b"""<rdf xmlns:r="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                      xmlns:p="http://purl.obolibrary.org/obo/">
          <c r:about="x"><p:IAO_0000115>one</p:IAO_0000115><p:IAO_0000115>two</p:IAO_0000115></c>
          <c r:about="y"><p:IAO_0000115>other</p:IAO_0000115></c>
          <c r:about="z"><comment>definition</comment></c></rdf>"""
        result = annotations(io.BytesIO(xml), {"x", "z"})
        self.assertEqual(result["direct_definitions"], 1)
        self.assertEqual(sum(result["predicates"].values()), 2)

    def test_legacy_fragment_requires_unique_base(self):
        xml = b"""<rdf xmlns:r="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                  xmlns:p="http://www.w3.org/ns/prov#">
          <c r:about="#X"><p:definition>term</p:definition><p:isDefinedBy>source</p:isDefinedBy></c>
          <c r:about="#Y"><p:definition>other</p:definition></c></rdf>"""
        live = {"file:/legacy.owl#X"}
        result = annotations(io.BytesIO(xml), live)
        self.assertEqual(result["direct_definitions"], 1)
        self.assertEqual(sum(result["predicates"].values()), 1)
        live.add("file:/other.owl#X")
        self.assertEqual(annotations(io.BytesIO(xml), live)["direct_definitions"], 0)

    def test_eligible(self):
        self.assertEqual(exclude(None, "class"), "missing IRI")
        self.assertEqual(exclude(("café", 1, 0), "class"), "outside label policy")
        self.assertEqual(exclude(("heart", 0, 0), "branch"), "leaf")
        self.assertEqual(exclude(("heart", 1, 1), "class"), "obsolete")
        self.assertIsNone(exclude(("heart", 0, 0), "class"))

    def test_rows_are_not_distinct_sources(self):
        hits = [dict(acronym=a, iri=i, has_def=False, obsolete=False, best_match=0, descendant_count=0)
                for a, i in [("A", "x"), ("A", "y"), ("A", "z"), ("B", "z")]]
        order = ordering(hits, {"A": .9, "B": .1}, {"A": False, "B": False}, {}, False, "v1", set())
        self.assertEqual(rank(order, ("B", "z")), 4)
        self.assertEqual(rank(order, ("X", "z")), 0)
        self.assertEqual(metrics([1, 4, 0])["top3"], 1)

    def test_release_review_counts_missing_rows_and_repeated_sources(self):
        rows = [dict(query="same", source="A", old=2, new=0,
                     leaders={"old": ["A", "A", "B"], "new": []}),
                dict(query="other", source="B", old=4, new=1,
                     leaders={"old": ["B"], "new": ["B"]})]
        result = summarize(rows, ["old", "new"])
        self.assertEqual(result["losses"], rows[:1])
        self.assertEqual(result["scores"]["old"]["mean_distinct_top3"], 1.5)
        self.assertEqual(result["scores"]["old"]["first_hhi"], .5)
        self.assertEqual(result["scores"]["new"]["source_macro_top3"], .5)
        self.assertEqual(result["incremental"]["new"]["wins"], 1)

    def test_narrowing_checks_identity_in_both_runs(self):
        report = {"class": {"losses": []},
                  "branch": {"losses": [{"query": "term", "target": ["S", "i", "v"]}]}}
        hit = dict(source="S", iri="i", version="v")
        rows = [dict(request=req, results={"branch": [{"hits": [hit.copy()]}]})
                for req, _ in narrowing.cases(report)]
        self.assertIsNone(rows[0]["request"]["sources"][0]["version"])
        self.assertEqual(rows[1]["request"]["sources"][0]["version"], {"id": "v"})
        self.assertEqual(narrowing.check(report, rows), {1: 2})
        for bad in (rows[:1], rows[::-1], rows + rows):
            with self.assertRaises(ValueError):
                narrowing.check(report, bad)
        rows[1]["results"]["branch"][0]["hits"].append(dict(hit, version="other"))
        with self.assertRaisesRegex(ValueError, "release"):
            narrowing.check(report, rows)
        rows[1]["results"]["branch"][0]["hits"] = [dict(hit, iri="other")]
        with self.assertRaisesRegex(ValueError, "missing"):
            narrowing.check(report, rows)

    def test_paired(self):
        result = paired([dict(query="same", a=0, b=1), dict(query="same", a=2, b=7)], "a", "b", 20)
        self.assertEqual((result["wins"], result["losses"], result["ci95_pp"]), (1, 1, [0, 0]))

    def test_ownership(self):
        root = "http://purl.obolibrary.org/obo/"
        tree = claims([dict(acronym="NND_CH", prefixes=[root]),
                       dict(acronym="A", prefixes=["https://shared/"]),
                       dict(acronym="B", prefixes=["https://shared/"])])
        self.assertEqual(classify(tree, "PSIMOD", root + "MOD_1"), "owner")
        self.assertEqual(classify(tree, "GO-PLUS", root + "MOD_1"), "import")
        self.assertEqual(classify(tree, "GO-PLUS", root + "XYZ_1"), "unknown")
        self.assertEqual(classify(tree, "C", "https://shared/1"), "ambiguous")

    def test_replay_drift(self):
        query = {"query": "heart"}
        row = dict(request=query, results={"class": ["a", "b"]}, ms=2)
        run = [row] * 6
        self.assertEqual(verify(run, run, [query]*6)["timed"], 1)
        with self.assertRaises(ValueError):
            verify(run, run[:-1], [query]*6)
        with self.assertRaises(ValueError):
            verify(run, [dict(row, results={"class": ["b", "a"]})]*6, [query]*6)

    def test_bank(self):
        bank = list(cases())
        self.assertEqual(len(bank), len({t["id"] for t in bank}))
        self.assertGreaterEqual(len(bank), 500)
        self.assertEqual(len(list(requests())), 2*len({t["query"] for t in bank}))

    def test_grades(self):
        row = dict(id="x", candidates=[dict(source="A", grade=3), dict(source="B", grade=1)],
                   acceptableIRIs=[], preferredSources=["A"], field="f", query="q", scope="s", panel="ontology",
                   noResultCorrect=None)
        a = grades([row])
        row["candidates"].reverse()
        self.assertEqual(compare(a, grades([row]))["quadraticKappa"], 1)
        row["candidates"][0]["grade"] = 2
        self.assertEqual(compare(a, grades([row]))["adjudicate"], ["x"])
        row["candidates"][0]["grade"] = None
        with self.assertRaises(ValueError):
            grades([row])
        self.assertEqual(utility(["A"], {"A": 3, "B": 3})["retained5"], .5)
        self.assertEqual(utility([], {"A": 3})["ndcg5"], 0)


class IndependenceTests(unittest.TestCase):
    def setUp(self):
        self.cutoff = "2026-10-01T00:00:00Z"
        self.train = dict(id="a", project="P", duplicateGroup="x", elements=["e"], family="T",
                          at="2026-09-01T00:00:00Z", split="train")
        self.test = dict(id="b", project="Q", duplicateGroup="y", elements=["f"], family="U",
                         at="2026-11-01T00:00:00Z", split="test", iri="answer", field="target")

    def test_project_family_copy_and_element(self):
        for key in ("project", "family", "duplicateGroup", "elements"):
            with self.subTest(key=key), self.assertRaises(ValueError):
                partition([{**self.train, key: self.test[key]}, self.test], self.cutoff, ["Q"])
        with self.assertRaises(ValueError):
            partition([{**self.train, "project": None}, self.test], self.cutoff, ["Q"])

    def test_leakage(self):
        split = partition([self.train, self.test], self.cutoff, ["Q"])
        obs = dict(case="a", at=self.train["at"], field="other", iri="different")
        self.assertEqual(evidence(self.test, [obs], split, self.cutoff), 1)
        for change in [dict(at=self.cutoff), dict(iri="answer"), dict(field="target"), dict(case="b")]:
            with self.assertRaises(ValueError):
                evidence(self.test, [{**obs, **change}], split, self.cutoff)


if __name__ == "__main__":
    unittest.main()
