import sqlite3
import unittest

from field_evidence import normalize, property_kind, walk
from field_replay import evaluate
from field_signals import FieldSignals, ancestor, consensus, lexical, separate


def field(creator, **kwargs):
    row = dict(name="age unit", label="age unit", kind="external", prop="urn:unit",
               structure=creator, family=[creator], authors=[creator], creator=creator,
               choices=[dict(source="UO", iri="urn:year")], scopes=[])
    return {**row, **kwargs}


class FieldTests(unittest.TestCase):
    def test_nested_array_uses_own_context_and_label(self):
        child = {"schema:name": "AgeUnit", "pav:createdBy": "author",
                 "_valueConstraints": {"classes": [{"source": "Units (UO)", "uri": "urn:day"}]}}
        def container(iri, node):
            return {"properties": {"unit": {"items": node},
                                   "@context": {"properties": {"unit": {"enum": [iri]}}}}}
        nested = container("urn:unit", child)
        nested["_ui"] = {"propertyLabels": {"unit": "Unit of time"}}
        row, = walk(container("urn:outer", nested), set(), set())
        self.assertEqual((row["prop"], row["name"], row["label"]), ("urn:unit", "age unit", "unit of time"))
        self.assertEqual(row["choices"][0]["source"], "UO")
        self.assertEqual(normalize("Age_unit"), row["name"])
        self.assertEqual(property_kind("https://schema.metadatacenter.net/x"), "cedar")
        self.assertEqual(property_kind("https://metadatacenter.org.example/x"), "external")

    def test_exclude_related_artifacts_and_label_candidates(self):
        case = field("a")
        for attr in ("family", "structure", "authors"):
            self.assertFalse(separate(case, field("b", **{attr: case[attr]}), set()))
        self.assertFalse(separate(case, field("b"), {"urn:year"}))
        self.assertFalse(separate(field(None), field("b"), set()))
        self.assertTrue(separate(case, field("b"), set()))

    def test_voting_counts_creators_once(self):
        a, b = field("a"), field("b")
        self.assertIsNone(consensus([a] * 30))
        self.assertIsNone(consensus([a, b, field("b", choices=[dict(source="HL7")])]))
        self.assertIsNone(consensus([a, field("c", choices=[], scopes=["UO"])]))
        self.assertEqual(consensus([a, field("c", choices=[], scopes=["UO"])], with_scope=True), "UO")
        signals = FieldSignals([a,b], {"urn:unit": {"A","B"}})
        hints, _ = signals.infer(field("d"), {"urn:week"}, {"UO"})
        self.assertEqual(hints["combined"], "UO")
        self.assertIsNone(hints["indexed"])
        self.assertIsNone(signals.infer(field("d"), {"urn:year"}, {"UO"})[0]["combined"])

    def test_lexical_ties_query_and_duplicate_sources_abstain(self):
        hits = [dict(sourceAcronym=a, termLabel="unit", definition=d) for a,d in
                (("X","unit"), ("Y","age"), ("Z","age"))]
        def hint():
            return lexical(field("a"), {"query":"unit"},
                           {"results":{"class":{"collection": hits}}}, {})["name_definition"]
        self.assertIsNone(hint())
        hits.pop()
        self.assertEqual(hint(), "Y")
        hits[1]["sourceAcronym"] = "X"
        self.assertIsNone(hint())
        hits.pop()
        self.assertIsNone(hint())

    def test_ancestor_requires_active_proper_descendant(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.executescript("""
            CREATE TABLE concept(id,iri,obsolete);
            CREATE TABLE closure(ancestor_id,descendant_id);
            INSERT INTO concept VALUES(1,'unit',0),(2,'year',0),(3,'old',1);
            INSERT INTO closure VALUES(1,1),(1,2),(1,3);
        """)
        self.assertTrue(ancestor(db, "unit", "year"))
        self.assertFalse(ancestor(db, "unit", "unit"))
        self.assertFalse(ancestor(db, "year", "unit"))
        self.assertFalse(ancestor(db, "unit", "old"))

    def test_inferred_source_cannot_override_pin_or_mixed_history(self):
        record = dict(request=dict(query="week", types=["class"]), response=dict(query="week"))
        hints = dict(combined="UO", class_ancestor="UO", name_definition="UO", name_parent="UO")
        for prior in ([dict(source="UO", iri="a", version="pin")],
                      [dict(source="UO", iri="a"), dict(source="X", iri="b")], []):
            record["request"]["sources"] = [] if prior else [{"sourceAcronym":"UO"}]
            self.assertTrue(all(i is None for i in evaluate(prior, record, hints, None).values()))
