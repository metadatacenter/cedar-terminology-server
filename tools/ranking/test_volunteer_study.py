import sqlite3
import tempfile
import unittest
from pathlib import Path

from volunteer_study import counters, report, save


class StudyTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.db = Path(tmp.name) / "study" / "counts.sqlite"

    def record(self, **counts):
        save(dict(mode="interactive", sample=counts), self.db)

    def test_empty_or_declined_does_not_create_database(self):
        save(dict(mode="interactive", sample=None), self.db)
        self.assertIsNone(report(self.db)["first"]["net_pp"])
        self.assertFalse(self.db.exists())

    def test_block_automated_runs(self):
        for mode in ("scripted", "fresh-scripted", "rehearsal"):
            with self.assertRaises(ValueError):
                save(dict(mode=mode, sample=dict(applied_fields=1)), self.db)
        self.assertFalse(self.db.exists())

    def test_pooled_counts_exclude_removed_and_cancelled(self):
        self.record(applied_fields=1, applied_first=1, first_gain=1, retained_first_4_5=1)
        self.record(applied_fields=1, applied_first=1, first_loss=1, retained_first_top3=1)
        self.record(applied_fields=1, removed_first=1, initial_control_top3=1)
        self.record(cancelled_fields=1, initial_control_4_5=1)
        self.record(excluded=1)
        result = report(self.db)
        self.assertEqual((result["applied_fields"], result["cancelled"], result["excluded"]), (3,1,1))
        self.assertEqual(result["first"], dict(retained=2, removed=1, control_top3=1, shadow_top3=1,
                                                within_reach=1, beyond_fifth=0, gains=1, losses=1, net_pp=0))

    def test_reason_tracks_retained_exposure_only(self):
        self.record(applied_fields=1, applied_switch_present=1, retained_switch_obscured=1,
                    switch_pick_prior_visible=1, removed_switch_present=1, reported_preference=1)
        self.record(applied_fields=1, applied_switch_absent=1, retained_switch_absent=1, reported_skipped=1)
        self.record(applied_fields=1, applied_switch_present=1, prior_removed=1)
        result = report(self.db)
        self.assertEqual(result["prior_removed"], 1)
        self.assertNotIn("visible", result["reasons_by_exposure"])
        self.assertEqual(result["reasons_by_exposure"]["obscured"]["preference"], 1)
        self.assertEqual(result["reasons_by_exposure"]["absent"]["skipped"], 1)

    def test_invalid_or_ambiguous_counts_rejected(self):
        for bad in [dict(applied_first=1), dict(first_gain=1), dict(reported_meaning=1),
                    dict(applied_switch_absent=1), dict(applied_switch_present=2, retained_switch_visible=2,
                                                         reported_position=1), dict(query="secret")]:
            with self.assertRaises(ValueError):
                counters(dict(applied_fields=1, **bad))

    def test_no_arbitrary_keys_persist(self):
        self.record(applied_fields=1, private_field_name=12345)
        db = sqlite3.connect(self.db)
        self.addCleanup(db.close)
        self.assertEqual(db.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall(), [("totals",)])
        self.assertFalse(any(k == "private_field_name" or v == 12345 for k,v in db.execute("SELECT * FROM totals")))
