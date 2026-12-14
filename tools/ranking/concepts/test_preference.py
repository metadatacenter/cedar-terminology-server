"""Synthetic guardrails for family-disjoint preference experiments."""
from pathlib import Path
from tempfile import TemporaryDirectory
import json
import unittest
from unittest.mock import patch

from preference_cases import fold, partition, split, temporal
from preference_evaluation import audit, comparison


def choice(family, seen=True, source="A"):
    return dict(query="term", family=family, seen=seen, choice=["urn:term", source, ""],
                votes=["B"], echo=False, new_author=False)


class PreferenceTest(unittest.TestCase):
    def test_deduplicate_history_and_reject_family_leakage(self):
        history, test = partition([choice("1"), choice("1"), choice("2", False)])
        self.assertEqual(history, [dict(family="1", label="term", source="A", iri="urn:term", version="")])
        self.assertEqual(len(test), 1)
        with self.assertRaisesRegex(ValueError, "Leaked family"):
            partition([choice("1"), choice("1", False, "B")])

    def test_every_family_held_once_and_creators_excluded(self):
        records = [choice(str(i)) for i in range(30)]
        creators = {r["family"]: {str(i % 8)} for i, r in enumerate(records)}
        creators["1"] = {None}
        held = []
        for i in range(5):
            part = list(split(records, i, creators))
            test = {r["family"] for r in part if not r["seen"]}
            held.extend(test)
            forbidden = {a for f in test for a in creators[f]} | {None}
            for r in part:
                f = r["family"]
                self.assertEqual(r["seen"], fold(f) != i)
                if r["seen"]:
                    self.assertFalse(forbidden & creators[f])
        self.assertCountEqual(held, creators.keys())
        with self.assertRaisesRegex(ValueError, "Unknown family"):
            list(split(records, 0, {}))

    def test_later_bridge_does_not_merge_earlier_votes(self):
        def template(key, previous=None):
            doc = {"@id": key, "schema:name": key, "pav:createdBy": key,
                   "properties": {key: {"schema:name": key, "_valueConstraints": {
                       "classes": [{"uri": "urn:term", "prefLabel": "term", "source": "SRC"}]}}}}
            if previous:
                doc.update({"pav:derivedFrom": previous, "pav:previousVersion": "two"})
            return {}, json.dumps(doc)

        with TemporaryDirectory() as tmp, patch("preference_cases.Snapshot") as factory:
            a, b = Path(tmp)/"a", Path(tmp)/"b"
            a.write_text("first")
            b.write_text("later")
            base = dict(deployment="test", server="one")
            factory.return_value.header.side_effect = [
                (dict(base, fetchedAt="2026-01-01T00:00:00Z"), []),
                (dict(base, startedAt="2026-01-02T00:00:00Z"), [])]
            factory.return_value.artifacts.side_effect = [
                [template("one"), template("two")], [template("bridge", "one"), template("new")]]
            rows, meta = temporal(a, b)
            training, held = partition(rows)
            self.assertEqual(len(training), 2)
            self.assertEqual(len(held), 1)
            self.assertEqual(meta["new_families"], 1)

    def test_reverse_chronology_is_rejected_before_training(self):
        with TemporaryDirectory() as tmp, patch("preference_cases.Snapshot") as factory:
            a, b = Path(tmp)/"a", Path(tmp)/"b"
            a.write_text("newer")
            b.write_text("older")
            base = dict(deployment="test", server="one")
            factory.return_value.header.side_effect = [
                (dict(base, fetchedAt="2026-02-01T00:00:00Z"), []),
                (dict(base, startedAt="2026-01-01T00:00:00Z"), [])]
            with self.assertRaisesRegex(ValueError, "chronological order"):
                temporal(a, b)
            factory.return_value.artifacts.assert_not_called()

    def test_audit_rejects_import_crossing_and_unsupported_order(self):
        row = dict(source="A", version="v", identifier=False, match="label", defining=True, obsolete=False)
        group = [row, dict(row, source="B")]
        d = dict(order=[1, 0], reason="promoted", supporters=1, families=1, winner="B")
        audit(group, d, 1, 5)
        with self.assertRaises(ValueError):
            audit(group, d, 2, 5)
        with self.assertRaises(ValueError):
            audit(group, d, 1, 1)
        with self.assertRaises(ValueError):
            audit([dict(row, defining=False), group[1]], d, 1, 5)
        with self.assertRaises(ValueError):
            audit(group, dict(d, order=[1, 1]), 1, 5)

    def test_prior_retrospective_agreement_is_separate_from_prediction(self):
        record = dict(family="f", group="q/1", target="B", first="A", families=0, winner="",
                      supporters=0, reason="no-evidence", new_author=True, baseline=(2, 3),
                      single=(2, 3), confirmed=(2, 3), deep=(2, 3), sibling=(1, 2), combined=(1, 2))
        stats = comparison([record, dict(record, family="g")], draws=0)
        self.assertEqual(stats["previous_coverage"]["retrospective_correct"], 2)
        self.assertEqual(stats["single"]["counts"]["after"], 0)
        self.assertEqual(stats["combined"]["counts"]["after"], 2)
        self.assertEqual(stats["combined"]["counts"]["exact_after"], 0)
        self.assertEqual(stats["leader"]["families"], 0)
