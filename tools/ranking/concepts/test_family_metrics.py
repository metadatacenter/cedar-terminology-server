"""Synthetic unit tests for family_metrics.py (Python 3.11+ stdlib only)."""

from __future__ import annotations

import json
import random
import unittest

import family_metrics as fm


def _row(
    rid: str,
    family: str,
    group: str,
    target: str,
    baseline: str,
    predicted: str,
    controls: list[str] | None = None,
) -> dict:
    return {
        "id": rid,
        "family": family,
        "group": group,
        "target": target,
        "baseline": baseline,
        "predicted": predicted,
        "controls": [] if controls is None else list(controls),
    }


class TestValidationAndEdgeCohorts(unittest.TestCase):
    def test_rejects_malformed_inputs_and_duplicate_ids(self) -> None:
        valid = _row("r1", "fam1", "g1", "DOID", "NCIT", "DOID", ["NCIT"])
        # Duplicate id (including trimmed whitespace duplicate)
        with self.assertRaisesRegex(ValueError, "duplicate id"):
            fm.summarize([valid, _row(" r1 ", "fam2", "g1", "DOID", "NCIT", "DOID")])
        # Missing key
        bad_missing = dict(valid)
        del bad_missing["controls"]
        with self.assertRaisesRegex(ValueError, "missing required keys"):
            fm.summarize([bad_missing])
        # Blank string field
        with self.assertRaisesRegex(ValueError, "non-empty string"):
            fm.summarize([_row("r1", "  ", "g1", "DOID", "NCIT", "DOID")])
        # Malformed controls
        with self.assertRaisesRegex(ValueError, "must be a list"):
            fm.summarize([{**valid, "controls": "NCIT"}])
        with self.assertRaisesRegex(ValueError, "controls\\[0\\]"):
            fm.summarize([{**valid, "controls": [""]}])
        # Non-iterable / dict rows and bad seed/draws
        with self.assertRaises(ValueError):
            fm.summarize({"id": "r1"})  # type: ignore[arg-type]
        with self.assertRaises(ValueError):
            fm.summarize([valid], draws=-1)
        with self.assertRaises(ValueError):
            fm.summarize([valid], seed=True)  # type: ignore[arg-type]

    def test_empty_and_single_family_cohorts_are_safe_and_json_clean(self) -> None:
        empty = fm.summarize([], seed=7, draws=200)
        json.dumps(empty, allow_nan=False)
        self.assertEqual(empty["counts"]["rows"], 0)
        self.assertIsNone(empty["overall"]["micro"]["delta"])
        self.assertIsNone(empty["overall"]["leave_one_family_out"]["micro_delta_min"])
        self.assertIsNone(empty["controls"]["support_rate"])
        self.assertIsNone(empty["lofo_popularity"]["coverage"]["other_family_rate"])

        one = fm.summarize([_row("only1", "fam_solo", "grp1", "CL", "NCIT", "CL", [])], seed=7, draws=200)
        json.dumps(one, allow_nan=False)
        self.assertEqual(one["counts"]["rows"], 1)
        self.assertEqual(one["counts"]["families"], 1)
        self.assertAlmostEqual(one["overall"]["micro"]["delta"], 1.0)
        self.assertEqual(one["overall"]["micro"]["ci95_delta"], {"low": 1.0, "high": 1.0})
        self.assertIsNone(one["overall"]["leave_one_family_out"]["micro_delta_min"])
        self.assertEqual(one["controls"]["supported_rows"], 0)
        self.assertIsNone(one["controls"]["real_vs_donor"]["micro"]["delta"])
        self.assertEqual(one["lofo_popularity"]["coverage"]["rows_with_other_family"], 0)
        # Single-family LOFO falls back to baseline (0.0) while real got 1.0
        self.assertAlmostEqual(one["lofo_popularity"]["all"]["popularity_vs_baseline"]["micro"]["delta"], 0.0)
        self.assertAlmostEqual(one["lofo_popularity"]["all"]["real_vs_popularity"]["micro"]["delta"], 1.0)


class TestOverallControlsAndLofoPopularity(unittest.TestCase):
    def test_micro_vs_equal_family_and_lofo_range(self) -> None:
        # Family A: 4 wins (0->4, fam delta +1.0)
        # Family B: 1 loss (1->0, fam delta -1.0)
        # Family C: 1 tie  (1->1, fam delta  0.0)
        rows = [
            _row("a1", "FAM_A", "g1", "DOID", "NCIT", "DOID"),
            _row("a2", "FAM_A", "g2", "DOID", "NCIT", "DOID"),
            _row("a3", "FAM_A", "g3", "DOID", "NCIT", "DOID"),
            _row("a4", "FAM_A", "g4", "DOID", "NCIT", "DOID"),
            _row("b1", "FAM_B", "g1", "NCIT", "NCIT", "DOID"),
            _row("c1", "FAM_C", "g2", "MONDO", "MONDO", "MONDO"),
        ]
        res = fm.summarize(rows, seed=11, draws=500)
        ov = res["overall"]

        # Micro: base=2/6, pred=5/6, delta=+3/6=+0.5
        self.assertAlmostEqual(ov["micro"]["baseline_top1"], 2 / 6)
        self.assertAlmostEqual(ov["micro"]["predicted_top1"], 5 / 6)
        self.assertAlmostEqual(ov["micro"]["delta"], 0.5)
        self.assertEqual(ov["micro"]["paired_rows"], {"wins": 4, "losses": 1, "ties": 1})

        # Equal-family: base=(0+1+1)/3=2/3, pred=(1+0+1)/3=2/3, delta=0.0
        self.assertAlmostEqual(ov["equal_family"]["baseline_top1"], 2 / 3)
        self.assertAlmostEqual(ov["equal_family"]["predicted_top1"], 2 / 3)
        self.assertAlmostEqual(ov["equal_family"]["delta"], 0.0)
        self.assertEqual(ov["equal_family"]["family_outcomes"], {"wins": 1, "losses": 1, "ties": 1})

        # Exact LOFO ranges: drop A -> (-0.5, -0.5); drop B -> (+0.8, +0.5); drop C -> (+0.6, 0.0)
        lofo = ov["leave_one_family_out"]
        self.assertAlmostEqual(lofo["micro_delta_min"], -0.5)
        self.assertAlmostEqual(lofo["micro_delta_max"], 0.8)
        self.assertAlmostEqual(lofo["equal_family_delta_min"], -0.5)
        self.assertAlmostEqual(lofo["equal_family_delta_max"], 0.5)

    def test_supported_controls_duplicate_weighting_and_distinguishability(self) -> None:
        rows = [
            # Supported row 1: real hits DOID (1.0); controls ["DOID", "DOID", "NCIT"] -> donor acc 2/3, 1/3 differ
            _row("s1", "F1", "g1", "doid", "ncit", "DOID", ["DOID", "doid", "NCIT"]),
            # Supported row 2: real hits UBERON (1.0); controls ["NCIT", "MESH"] -> donor acc 0.0, 2/2 differ
            _row("s2", "F2", "g1", "UBERON", "NCIT", "UBERON", ["NCIT", "MESH"]),
            # Supported row 3: real hits MESH (0.0); controls ["MESH"] -> donor acc 0.0, 0/1 differ (indistinguishable)
            _row("s3", "F2", "g2", "CHEBI", "MESH", "MESH", ["MESH"]),
            # Unsupported row 4: controls=[] -> MUST be excluded from controls evaluation!
            _row("u4", "F3", "g3", "CL", "CL", "CL", []),
        ]
        res = fm.summarize(rows, seed=99, draws=300)
        ctrl = res["controls"]
        self.assertEqual(ctrl["supported_rows"], 3)
        self.assertEqual(ctrl["unsupported_rows"], 1)
        self.assertAlmostEqual(ctrl["support_rate"], 3 / 4)
        self.assertEqual(ctrl["supported_families"], 2)
        self.assertEqual(ctrl["distinguishable_rows"], 2)
        self.assertAlmostEqual(ctrl["distinguishable_row_rate"], 2 / 3)
        self.assertEqual(ctrl["all_controls_differ_rows"], 1)
        self.assertAlmostEqual(ctrl["expected_distinguishable_rate"], (1 / 3 + 1.0 + 0.0) / 3)
        self.assertEqual(ctrl["control_predictions_total"], 6)
        self.assertEqual(ctrl["control_predictions_differing"], 3)

        rvd = ctrl["real_vs_donor"]
        # Micro on supported: real = (1+1+0)/3 = 2/3, donor = (2/3 + 0 + 0)/3 = 2/9, diff = 4/9
        self.assertAlmostEqual(rvd["micro"]["real_top1"], 2 / 3)
        self.assertAlmostEqual(rvd["micro"]["expected_donor_top1"], 2 / 9)
        self.assertAlmostEqual(rvd["micro"]["delta"], 4 / 9)
        self.assertEqual(rvd["micro"]["paired_rows"], {"wins": 2, "losses": 0, "ties": 1})
        # Equal-family on supported: F1 diff = 1/3, F2 diff = (1.0 + 0.0)/2 = 0.5 -> mean = 5/12
        self.assertAlmostEqual(rvd["equal_family"]["delta"], 5 / 12)
        self.assertIsNotNone(rvd["equal_family"]["ci95_delta"])

    def test_lofo_popularity_exact_fraction_split_ties_and_switched_groups(self) -> None:
        # Group G1:
        # - F1 has 3 rows: two target A, one target B -> distinct targets {A, B} -> 1/2 vote A, 1/2 vote B!
        # - F2 has 1 row: target A -> 1 vote A
        # - F3 has 1 row: target B -> 1 vote B
        # LOFO results on G1:
        # - F1 rows see F2(A=1) + F3(B=1) -> exact tie -> fallback baseline!
        # - F2 row sees F1(A=1/2, B=1/2) + F3(B=1) -> B=3/2 > A=1/2 -> pop='B' != target 'A' -> SWITCHED!
        # - F3 row sees F1(A=1/2, B=1/2) + F2(A=1) -> A=3/2 > B=1/2 -> pop='A' != target 'B' -> SWITCHED!
        # Group G_FRAC_TIE (tests exact 1/3 + 1/3 + 1/3 == 1/2 + 1/2 Fraction tie!):
        # - T1, T2, T3 each have distinct targets {X, Z1, Z2} (1/3 to X each -> sum X = 1)
        # - T4, T5 each have distinct targets {Y, W1} (1/2 to Y each -> sum Y = 1)
        # - T6 targets X: sees X=1, Y=1 -> EXACT TIE -> fallback baseline (not float-broken)!
        rows = [
            _row("g1_f1_1", "F1", "G1", "A", "BASE", "A"),
            _row("g1_f1_2", "F1", "G1", "A", "BASE", "A"),
            _row("g1_f1_3", "F1", "G1", "B", "BASE", "B"),
            _row("g1_f2_1", "F2", "G1", "A", "BASE", "A"),
            _row("g1_f3_1", "F3", "G1", "B", "BASE", "B"),
            # Exact 3-way vs 2-way fraction tie group
            _row("ft_t1a", "T1", "G_TIE", "X", "B0", "X"),
            _row("ft_t1b", "T1", "G_TIE", "Z1", "B0", "Z1"),
            _row("ft_t1c", "T1", "G_TIE", "Z2", "B0", "Z2"),
            _row("ft_t2a", "T2", "G_TIE", "X", "B0", "X"),
            _row("ft_t2b", "T2", "G_TIE", "Z3", "B0", "Z3"),
            _row("ft_t2c", "T2", "G_TIE", "Z4", "B0", "Z4"),
            _row("ft_t3a", "T3", "G_TIE", "X", "B0", "X"),
            _row("ft_t3b", "T3", "G_TIE", "Z5", "B0", "Z5"),
            _row("ft_t3c", "T3", "G_TIE", "Z6", "B0", "Z6"),
            _row("ft_t4a", "T4", "G_TIE", "Y", "B0", "Y"),
            _row("ft_t4b", "T4", "G_TIE", "W1", "B0", "W1"),
            _row("ft_t5a", "T5", "G_TIE", "Y", "B0", "Y"),
            _row("ft_t5b", "T5", "G_TIE", "W2", "B0", "W2"),
            _row("ft_t6", "T6", "G_TIE", "X", "B0", "X"),
        ]
        # Verify G1 alone first for crisp exact counts
        res_g1 = fm.summarize(rows[:5], seed=42, draws=200)
        cov = res_g1["lofo_popularity"]["coverage"]
        self.assertEqual(cov["rows_with_other_family"], 5)
        self.assertEqual(cov["rows_with_unique_winner"], 2)  # F2 and F3
        self.assertEqual(cov["rows_tied_fallback"], 3)       # all 3 rows of F1 tied (1 vs 1)

        sw = res_g1["lofo_popularity"]["switched"]
        self.assertEqual(sw["rows"], 2)
        self.assertEqual(sw["families"], 2)
        self.assertEqual(sw["groups"], 1)
        self.assertAlmostEqual(sw["real_vs_popularity"]["micro"]["popularity_top1"], 0.0)
        self.assertAlmostEqual(sw["real_vs_popularity"]["micro"]["real_top1"], 1.0)
        self.assertAlmostEqual(sw["real_vs_popularity"]["micro"]["delta"], 1.0)

        # Verify exact Fraction tie on T6 in G_TIE: T6 gets tied fallback (NOT unique winner)
        res_tie = fm.summarize(rows[5:], seed=42, draws=0)
        # In G_TIE: T1/T2/T3 see X=2/3, Y=1 -> winner Y (9 rows); T4/T5 see X=1, Y=1/2 -> winner X (4 rows);
        # T6 sees X=1, Y=1 -> EXACT TIE (1 row)!
        self.assertEqual(res_tie["lofo_popularity"]["coverage"]["rows_tied_fallback"], 1)
        self.assertEqual(res_tie["lofo_popularity"]["coverage"]["rows_with_unique_winner"], 13)

    def test_input_order_invariance_and_no_raw_ids_in_output(self) -> None:
        rows = [
            _row("SECRET_ID_1", "SECRET_FAM_ALPHA", "SECRET_GRP_Q1", "DOID", "NCIT", "DOID", ["NCIT", "MONDO"]),
            _row("SECRET_ID_2", "SECRET_FAM_BETA", "SECRET_GRP_Q1", "MONDO", "NCIT", "MONDO", ["DOID"]),
            _row("SECRET_ID_3", "SECRET_FAM_GAMMA", "SECRET_GRP_Q1", "DOID", "DOID", "DOID", ["MONDO", "DOID"]),
            _row("SECRET_ID_4", "SECRET_FAM_ALPHA", "SECRET_GRP_Q2", "CL", "NCIT", "NCIT", []),
        ]
        baseline_out = fm.summarize(rows, seed=123, draws=400)
        serialized = json.dumps(baseline_out, sort_keys=True, allow_nan=False)

        # No raw IDs, family names, group names, or source names in aggregate output
        for secret in ("SECRET_ID_", "SECRET_FAM_", "SECRET_GRP_", "DOID", "MONDO", "NCIT"):
            self.assertNotIn(secret, serialized)

        # Bit-for-bit identical under reversed and randomly shuffled input orders
        self.assertEqual(baseline_out, fm.summarize(list(reversed(rows)), seed=123, draws=400))
        rng = random.Random(77)
        for _ in range(5):
            shuffled = list(rows)
            rng.shuffle(shuffled)
            self.assertEqual(baseline_out, fm.summarize(shuffled, seed=123, draws=400))


if __name__ == "__main__":
    unittest.main()
