"""Synthetic template-family separation and counterfactual replay tests."""
import unittest

from family_cases import candidates, choices, components, label, signature
from family_evaluation import match


def schema(name, key, field_id):
    return {"schema:name": name, "properties": {key: {"items": {"@id": field_id, "_ui": {}}}}}


class FamilyCasesTest(unittest.TestCase):
    def test_transitive_copies_and_shared_fields_bridge_families(self):
        docs = [schema("One", "A", "F1"), schema("Other", "B", "F1"),
                schema("other", "C", "F2"), schema("Three", "C", "F3"),
                schema("Four", "D", "F4"), schema("Five", "E", "F5")]
        docs[3]["@id"] = "t"
        docs[4]["pav:previousVersion"] = "t"
        map_signatures = [signature(d) for d in docs]
        self.assertEqual(components(map_signatures), [0, 0, 0, 0, 0, 5])
        self.assertEqual(components(map_signatures[::-1]), [0, 1, 1, 1, 1, 1])

    def test_development_exclusion_and_common_votes_only(self):
        row = dict(family="a", query="cell", choice=["uri", "ONLY_TARGET", ""], seen=False, echo=False, votes=["B", "B"])
        result = candidates([row, dict(row, votes=["B", "C"], echo=True), dict(row, seen=True, family="b")])
        self.assertEqual(result, [dict(row, votes=["B"], echo=True)])
        self.assertEqual(row["votes"], ["B", "B"])

    def test_sibling_repeats_reported_and_own_sources_excluded(self):
        def field(name, source):
            item = {"uri": "term", "source": source, "prefLabel": "  T   Cell  "}
            return {"schema:name": name, "_valueConstraints": {"classes": [item]}}
        doc = {"properties": {"a": field("first", "SELF"), "b": field("second", "PEER")}}
        self.assertIn(("t cell", "term", "SELF", "", ("PEER",), True), list(choices(doc)))
        self.assertIsNone(label({"prefLabel": "X"}))

    def test_same_group_controls_exclude_own_family_and_do_not_use_targets(self):
        a = dict(group="Q/1", family="a", votes=("A",), predicted="A", target="Z")
        b = dict(a, family="b", votes=("B", "B"), predicted="B")
        c = dict(a, family="c", group="Q/2")
        d = dict(a, votes=("D",), predicted="D")
        records = [a, b, c, d, dict(b, target="Y")]
        result = list(match(records))
        self.assertEqual(result[0]["controls"], ["B"])
        self.assertEqual(result[2]["controls"], [])
        self.assertEqual(len(result[1]["controls"]), 1)
        self.assertEqual(list(match(records, same_count=True))[0]["controls"], [])
        self.assertEqual(list(match(records[::-1])), result[::-1])

    def test_different_source_labels_and_reference_pools(self):
        from family_evaluation import evaluate
        a = dict(id="one", group="Q/1", family="a", votes=("A",), predicted="A", baseline="B",
                 target="A", new_author=True, echo=True, prior=["B"], cross=["A", "A"],
                 exact_before=False, exact_after=True, rank_before=2, rank_after=1)
        b = dict(a, id="two", family="b", votes=(), predicted="B", target="B", echo=False,
                 prior=[], cross=[], exact_before=True, rank_before=1)
        c = dict(b, id="three", group="Q/2", family="c")
        result = evaluate([a, b, c], draws=0)
        self.assertEqual(result["disagreements"]["counts"]["rows"], 2)
        self.assertEqual(result["disagreements"]["target_in_votes"], 1)
        self.assertEqual(result["expanded"]["control_predictions_total"], 3)
        self.assertEqual(result["cross_query_pool"]["control_predictions_total"], 2)
        self.assertEqual(result["new_creator_no_copy"]["rows"], 2)
        self.assertEqual(result["without_largest_gain_source"]["micro"]["delta"], 0)
        self.assertEqual(result["rank_changes"], {"improved": 1, "worsened": 0})

    def test_plan_rejects_wrong_capture_and_separates_donor_and_target(self):
        import json
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from family_cases import digest, prepare, rows

        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            plan, capture, cases = (root/k for k in ("plan", "capture", "cases"))
            plan.mkdir()
            capture.mkdir()

            def write(path, *records):
                path.write_text("".join(json.dumps(r) + "\n" for r in records))
                return digest(path)

            query = dict(id="Q", query="cell")
            item = dict(family="1", query="cell", choice=["uri", "ONLY_TARGET", ""], votes=["A"],
                        echo=False, seen=False, new_author=True)
            q = write(plan/"queries.jsonl", query)
            c = write(plan/"choices.jsonl", item, dict(item, seen=True, family="2", votes=["B"]))
            group = [dict(iri="other", source="A", obsolete=False), dict(iri="uri", source="ONLY_TARGET", obsolete=False)]
            m = write(capture/"members.jsonl", dict(**query, groups=[group]))
            t = write(capture/"refined-trace.jsonl",
                      dict(**query, candidate=[dict(position=1, group=dict(label="Cell"))]))
            write(capture/"manifest.json", dict(allowlistSha256="scope", corpusSha256=q, membersSha256=m,
                                               evidenceSha256="e", servingContext={}, cases=1))
            meta = dict(queries=q, choices=c, snapshot="s", development_evidence="e", development_trace=t)
            write(plan/"manifest.json", dict(meta, development_trace="other"))
            with self.assertRaisesRegex(ValueError, "development capture"):
                prepare(plan, capture, capture, cases)
            write(plan/"manifest.json", meta)
            prepare(plan, capture, capture, cases)
            data = next(rows(cases/"inputs.jsonl"))
            self.assertNotIn('"ONLY_TARGET"', json.dumps(data))
            self.assertEqual(len(data["tests"]), 1)
            context = data["items"][data["tests"][0]["context"]]
            self.assertEqual(context["sources"], ["A"])
            self.assertEqual([data["items"][i]["sources"] for i in context["swaps"]], [["B"]])
            self.assertEqual(next(rows(cases/"targets.jsonl"))["keys"][0]["indices"], [1])
