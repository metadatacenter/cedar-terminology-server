"""Small release fixtures for alias, relationship and confidence-order guardrails."""
import sqlite3
import unittest

from confidence_evaluation import verify_order
from preference_signals import mappings, resolve_alias


class SignalsTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.executescript("""
            CREATE TABLE term(term_id INTEGER PRIMARY KEY, acronym, iri, obsolete);
            CREATE TABLE name(name_id INTEGER PRIMARY KEY, term_id, property, value, lang);
            CREATE VIRTUAL TABLE name_fts USING fts5(value, ont);
            CREATE TABLE concept(id INTEGER PRIMARY KEY, iri, obsolete);
            CREATE TABLE relation(subject_id, predicate, object_id);
            INSERT INTO term VALUES(1,'A','new',0),(2,'A','other',0),(3,'A','gone',1),(4,'B','foreign',0);
            INSERT INTO concept SELECT term_id,iri,obsolete FROM term;
        """)

    def alias(self, tid, prop="skos:altLabel", lang="en-GB", label="Old  Name"):
        key = self.db.execute("INSERT INTO name VALUES(NULL,?,?,?,?)", (tid, prop, label, lang)).lastrowid
        self.db.execute("INSERT INTO name_fts(rowid,value,ont) VALUES(?,?,?)",
                        (key, label, "o42" if tid == 4 else "o41"))

    def test_unique_active_alias_across_whole_source(self):
        self.alias(1)
        self.alias(1, "oboInOwl:hasExactSynonym")
        self.alias(3)
        self.alias(4)
        self.assertEqual(resolve_alias(self.db, "A", "old name"), "new")
        self.alias(2, "skos:prefLabel")
        self.assertIsNone(resolve_alias(self.db, "A", "old name"))

    def test_exclude_non_exact_language_and_partial_name(self):
        self.alias(1, lang="fr")
        self.alias(1, "oboInOwl:hasBroadSynonym")
        self.alias(1, label="old name extended")
        self.assertIsNone(resolve_alias(self.db, "A", "old name"))

    def test_direct_equivalence_in_both_directions_only(self):
        self.db.executescript("""
            INSERT INTO relation VALUES(3,'rdfs:subClassOf',4),(3,'skos:closeMatch',4),
              (1,'owl:sameAs',3),(3,'skos:exactMatch',2),(2,'owl:equivalentClass',4);
        """)
        self.assertEqual(mappings(self.db, "gone"), {"new", "other"})
        self.assertEqual(mappings(self.db, "new"), set())
        self.db.execute("DROP TABLE relation")
        self.assertEqual(mappings(self.db, "gone"), set())

    def test_guarded_order(self):
        group = [dict(source=s, iri=s, defining=True, obsolete=False, identifier=False,
                      version="v", match="label") for s in "ABCDEF"]
        result = dict(order=[1, 0, 2, 3, 4, 5], confidence="HIGH", reason="promoted-agreed")
        verify_order(group, result)
        for bad in (dict(confidence="NONE"), dict(reason="conflict"), dict(order=[5, 0, 1, 2, 3, 4]),
                    dict(order=[1, 0, 2, 3, 5, 4])):
            with self.assertRaises(ValueError):
                verify_order(group, result | bad)
        for bad in (dict(identifier=True), dict(iri=""), dict(obsolete=True), dict(defining=False)):
            with self.assertRaises(ValueError):
                verify_order([group[0] | bad, *group[1:]], result)
