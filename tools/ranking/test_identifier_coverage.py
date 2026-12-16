from collections import Counter
import copy
import sqlite3
import unittest

from identifier_coverage import Sample, samples, survey


def result(case):
    source = dict(sourceSystem="bioportal", sourceAcronym=case.source)
    block = dict(source, served="local", version=dict(id=case.version))
    pages = {}
    for kind, prefix in (("class", "term"), ("branch", "termBase")):
        hit = dict(source, type=kind, matchType="identifier", obsolete=False, hasChildren=case.branch)
        hit[prefix + "Label"] = case.label
        hit[prefix + "Iri"] = case.iri
        rows = [hit] if case.branch or kind == "class" else []
        pages[kind] = dict(currentOffset=0, totalCount=len(rows), distinctLabelCount=len(rows), collection=rows)
    return dict(request=case.request(), response=dict(query=case.iri, sources=[block], results=pages))


class IdentifierCoverage(unittest.TestCase):
    def test_exclusions_are_explicit_and_a_blank_node_cannot_stand_for_a_source(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.executescript("""
            CREATE TABLE version_tag(acronym, version_id, tag);
            CREATE TABLE indexed_snapshot(acronym, version_id);
            CREATE TABLE term(acronym, iri, pref_label, has_children, obsolete, term_id INTEGER PRIMARY KEY);
            INSERT INTO version_tag VALUES ('A','v','latest'),('B','v','latest'),('C','v','latest');
            INSERT INTO indexed_snapshot VALUES ('A','v'), ('B','old'), ('C','v');
            INSERT INTO term VALUES ('A','_:local','Anonymous',0,0,1), ('A','urn:term','Live',1,0,2),
                ('A','urn:other','Another',0,0,3), ('C','relative','Local',0,0,4), ('C','urn:old','Old',0,1,5);
        """)
        counts = Counter()
        cases = list(samples(db, db, counts))
        self.assertEqual([Sample("A", "v", "urn:term", "Live", True)], cases)
        self.assertEqual(dict(indexed=3, unaligned=1, blankNodesPassedOver=1, otherKeysPassedOver=1,
                              noEligibleTerm=1), counts)

    def test_check_requires_both_tabs_and_a_direct_indexed_answer(self):
        cases = [Sample("A", "v", "urn:term", "One", True), Sample("B", "v", "urn:leaf", "Two", False)]
        rows = list(map(result, cases))
        self.assertEqual(dict(verified=2, branches=1, leaves=1), survey(cases, rows, Counter()))
        for bad in (rows[:1], rows[::-1], rows + rows):
            with self.assertRaises(ValueError):
                survey(cases, bad, Counter())
        for mutate in (
            lambda r: r["sources"][0]["version"].update(id="stale"),
            lambda r: r["results"]["class"].pop("distinctLabelCount"),
            lambda r: r["results"]["class"]["collection"][0].update(matchType="termLabel"),
            lambda r: r["results"]["branch"]["collection"].clear(),
            lambda r: r["results"]["branch"]["collection"][0].update(sourceSystem="other"),
        ):
            bad = copy.deepcopy(rows)
            mutate(bad[0]["response"])
            with self.assertRaises(ValueError):
                survey(cases, bad, Counter())
        leaf = rows[1]["response"]["results"]
        leaf["branch"] = dict(leaf["class"], collection=[dict(leaf["class"]["collection"][0],
                              type="branch", termBaseIri="urn:leaf")])
        with self.assertRaises(ValueError):
            survey(cases, rows, Counter())
