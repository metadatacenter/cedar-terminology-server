import json
import unittest

from neighbor_cases import harvest, siblings, source_names
from neighbor_evaluation import paired, verify_controls


def field(name, ident, acronyms):
    return {"schema:name": name, "@id": ident,
            "_valueConstraints": {"ontologies": [{"acronym": a} for a in acronyms]}}


class NeighborTest(unittest.TestCase):
    def test_peers_exclude_target_copies_nested_elements_and_duplicate_sources(self):
        doc = {"properties": {
            "target": field("target", "ID", ["SELF"]),
            "renamed": field("renamed", "ID", ["SAMEID"]),
            "duplicate": field("target", "ID2", ["SAMENAME"]),
            "peer": {"items": field("peer", "P", ["A", "A"])},
            "other": field("other", "X", ["A", "B"]),
            "note": {"_ui": {"inputType": "textfield"}, "schema:name": "note"},
            "nested": {"properties": {"field": field("deep", "Z", ["DEEP"])}}}}
        name, peers, votes = next(s for s in siblings(doc) if s[0] == "target")
        self.assertEqual(peers, {"peer", "other", "note"})
        self.assertEqual(votes, {"A": 2, "B": 1})

    def test_sources_exclude_term_identifiers(self):
        vc = {"classes": [{"source": "Name (abc)"}, {"uri": "https://example.org/NONE"}],
              "branches": [{"source": "https://example.org/xyz"}, {"uri": "https://example.org/OTHER"}],
              "ontologies": [{"uri": "https://example.org/abc"}]}
        self.assertEqual(source_names(vc), {"ABC", "XYZ"})

    def test_duplicate_templates_only_contribute_shared_clues(self):
        class Snapshot:
            def artifacts(self, kinds):
                self.kinds = kinds
                for name in ("first", "second"):
                    yield {}, json.dumps({"schema:name": "example", "properties": {
                        "self": field("target", "T", ["BAD"]),
                        "other": field(name, "U", [name]), "same": field("same", "S", ["ABC"])}})
        snapshot = Snapshot()
        result = harvest(snapshot, {"example": {"target"}})
        self.assertEqual(snapshot.kinds, ["template"])
        self.assertEqual(result["target", "example"], (["same"], ["ABC"]))

    def test_comparison_is_relative_to_saved_context_order(self):
        case = {"kind": "recorded", "ranks": [2]}
        base = [1, 3, 4, 5, 6, 2]
        trial = [1, 3, 4, 5, 2, 6]
        self.assertEqual(paired(base, trial, case)["gain5"], 1)
        self.assertEqual(paired(trial, base, case)["loss5"], 1)
        for invalid in ([3, 1, 4, 5, 6, 2], [1, 1, 4, 5, 6, 2]):
            with self.assertRaises(ValueError):
                paired(base, invalid, case)

    def test_control_cannot_swap_cohorts(self):
        keys = [{"kind": "authored"}, {"kind": "recorded"}]
        verify_controls([{"swaps": [0]}, {"swaps": [1]}], keys, 1)
        with self.assertRaises(ValueError):
            verify_controls([{"swaps": [1]}, {"swaps": [0]}], keys, 1)

    def test_matched_permutation_preserves_number_of_repeated_sources(self):
        keys = [{"kind": "recorded"}]*2
        items = [{"sources": ["A", "A"], "swaps": [1]}, {"sources": ["B", "C"], "swaps": [0]}]
        with self.assertRaises(ValueError):
            verify_controls(items, keys, 1, match_counts=True)
        items[1]["sources"] = ["B", "B"]
        verify_controls(items, keys, 1, match_counts=True)

    def test_label_group_is_not_an_exact_iri_match(self):
        from neighbor_coverage import defining_hits
        member = {"iri": "target", "source": "A", "defining": True}
        alternative = dict(member, iri="different", source="B")
        imported = dict(member, source="B", defining=False)
        groups = {2: [member, alternative, imported], 5: [alternative], 7: [imported]}
        self.assertEqual(defining_hits({"target"}, {"B"}, groups), (set(), {2}))
        self.assertEqual(defining_hits({"target"}, {"A"}, groups), ({2}, {2}))
