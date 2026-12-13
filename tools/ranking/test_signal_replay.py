import json
import sqlite3
import unittest

from annotation_evidence import assess, expand, observations
from signal_replay import boost, context, native, ordered, shuffle_check, unanimous
from telemetry_audit import audit
from usage_evidence import fields, hint, open_choice, values


class ContextTests(unittest.TestCase):
    def test_excludes_mirrors_conflicts_and_incomplete_contexts(self):
        self.assertEqual(hint([("A", "other"), ("B", "target")], "target"), "A")
        self.assertIsNone(hint([("B", "target")], "target"))
        self.assertIsNone(hint([("A", "x"), ("B", "y")], "target"))
        self.assertIsNone(unanimous([("id", "A"), ("other", None)], 1))

    def test_only_first_source_hit_and_same_priority_can_move(self):
        hits = [(a, str(i), "pin") for i, a in enumerate("AXBBCB")]
        facts = [(True, .7), (True, .6), (False, .7), (False, .6), (False, .5)]
        self.assertEqual(context(hits[:5], "B", 2), [0, 0, 2, 0, 0])
        self.assertEqual(ordered(hits, facts, context(hits[:5], "B", 2)), hits)
        self.assertEqual(ordered(hits, facts, context(hits[:5], "C", 2)),
                         [hits[i] for i in (0, 1, 4, 2, 3, 5)])

    def test_third_only_preserves_first_two_and_abstains_across_tiers(self):
        hits = [(a, str(i), "pin") for i, a in enumerate("ABCDE")]
        facts = [(True, .9), (True, .8), (True, .7), (True, .6), (True, .5)]
        scores = context(hits, "E", 2)
        self.assertEqual(ordered(hits, facts, scores, protect_two=True), [hits[i] for i in (0, 1, 4, 2, 3)])
        facts[3:] = [(False, .6), (False, .5)]
        self.assertEqual(ordered(hits, facts, scores, protect_two=True), hits)
        facts[2] = None
        self.assertEqual(ordered(hits, facts, scores, protect_two=True), hits)

    def test_unverified_candidates_and_mismatched_controls_freeze_order(self):
        facts = [(True, .4), (True, .8), None, (True, .3)]
        self.assertEqual(ordered(list("abcd"), facts, [2, 0, 2, 2]), list("abcd"))
        with self.assertRaises(ValueError):
            ordered(list("abcdef"), facts, [0]*4)

    def test_shuffle_preserves_input_and_does_not_manufacture_coverage(self):
        hints = ["A", None]
        result = shuffle_check(hints, [{"A": 1}, {}])
        self.assertEqual(result["observed"], 1)
        self.assertEqual(hints, ["A", None])
        self.assertLess(result["at_least_observed"], result["iterations"])
        with self.assertRaises(ValueError):
            shuffle_check(hints, [{}])

    def test_native_guards_shared_roots(self):
        iri = "http://purl.org/m4m/1000"
        self.assertFalse(native("M4M", iri, {"M4M": {"http://purl.org/m4m/"}}))
        self.assertTrue(native("CL", expand("tissue", "CL:0000001"), {}))

    def test_family_support_is_bounded(self):
        self.assertEqual(boost(1), 0)
        self.assertLess(0, boost(2))
        self.assertLess(boost(2), boost(5))
        self.assertLess(boost(1000000), .12)

    def test_repeated_element_and_instance_paths_align(self):
        vc = {"ontologies": [{"acronym": "A"}]}
        element = {"_valueConstraints": {}, "properties": {"F": {"_valueConstraints": vc}}}
        schema = {"properties": {"E": {"items": element}, "Z": {"_valueConstraints": {}}},
                  "_ui": {"order": ["Z", "E"]}}
        paths = dict(fields(schema))
        self.assertEqual(list(paths), [("Z",), ("E",), ("E", "F")])
        term = {"@id": "concept", "rdfs:label": "label"}
        instance = {"E": [{"F": [term, term]}], "@context": term}
        self.assertEqual(list(values(instance)), [(("E", "F"), "concept")]*2)
        self.assertTrue(open_choice(paths["E", "F"]))
        for k in ("defaultValue", "classes", "valueSets", "actions"):
            self.assertFalse(open_choice({**vc, k: ["x"]}))
        self.assertFalse(open_choice(None))


class ExternalTests(unittest.TestCase):
    def test_namespace_and_field_must_agree(self):
        self.assertEqual(expand("assay", "EFO:0009922"), "http://www.ebi.ac.uk/efo/EFO_0009922")
        self.assertIsNone(expand("disease", "EFO:0009922"))
        self.assertIsNone(expand("go", "GO:abc"))
        self.assertEqual(expand("organism", "NCBITaxon:9606"), "http://purl.obolibrary.org/obo/NCBITaxon_9606")

    def test_collection_splits_multi_values_and_excludes_private_records(self):
        dataset = {"disease": [{"label": "a || b", "ontology_term_id": "MONDO:1 || MONDO:2"}]}
        collection = {"visibility": "PUBLIC", "collection_id": "c", "datasets": [dataset]}
        rows = list(observations("collections", [collection, dict(collection, visibility="PRIVATE")]))
        self.assertEqual([r[-1] for r in rows], ["a", "b"])

    def test_no_go_negations(self):
        self.assertEqual(list(observations("quickgo", {"results": [{"qualifier": "NOT|enables"}]})), [])

    def test_dataset_duplicates_and_label_disagreement(self):
        db = sqlite3.connect(":memory:")
        db.execute("create table term(acronym,iri,pref_label,obsolete)")
        db.execute("create index term_by_iri on term(iri)")
        iri = expand("tissue", "CL:1")
        db.executemany("insert into term values(?,?,?,0)", [("CL", iri, "Cell"), ("OTHER", iri, "C")])
        record = ("tissue", "doi", iri, "cell")
        self.assertEqual(assess(db, [record]*10)["supported"], {})
        self.assertEqual(assess(db, [record, ("tissue", "doi2", iri, "wrong")])["supported"], {})
        result = assess(db, [record, ("tissue", "doi2", iri, "Cell")])
        self.assertEqual(result["supported"], {iri: 2})
        self.assertEqual(result["counts"]["multiple_sources"], 1)


class AuditTests(unittest.TestCase):
    def test_reports_aggregate_only_and_does_not_infer_exposure(self):
        db = sqlite3.connect(":memory:")
        db.execute("""create table picker_selection(id integer primary key, surface, acronym, period,
                    query, term_iri, session_id, formula_version, shown_rank, fold_size, page_offset, narrowed)""")
        self.assertEqual(audit(db)["unrestricted"], 0)
        db.executemany("""insert into picker_selection values(null,'termFold','private','month',
                          'private','private','private','private',?,2,0,?)""", [(0, 0), (1, 0), (2, 1)])
        db.execute("pragma query_only=on")
        output = audit(db)
        self.assertNotIn("private", json.dumps(output))
        self.assertEqual(output["monthly_count_after_dedup"], 1)
        self.assertEqual(output["surfaces"][0]["invalid_position"], 1)
        self.assertFalse(output["usable_for_position_correction"])
