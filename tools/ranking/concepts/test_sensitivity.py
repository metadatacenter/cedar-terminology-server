#!/usr/bin/env python3
"""Adversarial regression and unit tests for sensitivity.py.

Uses Python 3.11+ stdlib only, sibling evaluate.py via PYTHONPATH, and synthetic data only.
"""

from __future__ import annotations

import io
import json
import tempfile
import unittest
from contextlib import redirect_stderr
from pathlib import Path

import evaluate as ev
import sensitivity as sens


def _write_jsonl(path: Path, rows: list[dict | str]) -> Path:
    lines = [r if isinstance(r, str) else json.dumps(r, ensure_ascii=False) for r in rows]
    path.write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")
    return path


def _q(
    qid: str,
    query: str,
    split: str,
    category: str,
    prefs: list[tuple[str, str, str]],
) -> dict:
    return {
        "id": qid,
        "query": query,
        "split": split,
        "category": category,
        "topic_family": f"{split}_tf_{category}",
        "judgment_status": "provisional_machine_hypothesis",
        "preferences": [
            {"preferred": p, "dispreferred": d, "reason": "synthetic", "pair_type": pt}
            for p, d, pt in prefs
        ],
    }


def _r(qid: str, query: str, base: list[str], cand: list[str]) -> dict:
    return {"id": qid, "query": query, "baseline": base, "candidate": cand}


class TestSensitivityValidationReuse(unittest.TestCase):
    def test_output_collision_and_negative_settings(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            corpus = _write_jsonl(root / "c", [_q("q", "term", "dev", "label", [])])
            replay = _write_jsonl(root / "r", [_r("q", "term", [], [])])
            before = corpus.read_bytes(), replay.read_bytes()
            out = str(root / "out")
            for args in (["--out", str(corpus)], ["--out", out, "--markdown", str(replay)],
                         ["--out", out, "--markdown", out], ["--out", out, "--bootstrap", "-1"],
                         ["--out", out, "--max-labels", "-1"]):
                with redirect_stderr(io.StringIO()):
                    self.assertEqual(2, sens.main(["--corpus", str(corpus), "--replay", str(replay), *args]))
            self.assertEqual(before, (corpus.read_bytes(), replay.read_bytes()))
            self.assertFalse(Path(out).exists())

    def test_strict_validation_and_case_trim_normalization(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            cpath = _write_jsonl(
                root / "corpus.jsonl",
                [_q("dev-1", "melanoma", "dev", "disease", [("Malignant melanoma", "Melanoma Pathway", "p")])],
            )
            # Case + trim differences normalize identically
            r_ok = _write_jsonl(
                root / "ok.jsonl",
                [
                    _r(
                        "dev-1",
                        "melanoma",
                        ["Melanoma", "Melanoma Pathway", "Malignant melanoma"],
                        ["  melanoma ", "  malignant melanoma ", "MELANOMA PATHWAY"],
                    )
                ],
            )
            out_json = root / "out.json"
            out_md = root / "out.md"
            rc = sens.main(["--corpus", str(cpath), "--replay", str(r_ok), "--out", str(out_json), "--markdown", str(out_md), "--bootstrap", "100"])
            self.assertEqual(rc, 0)
            rep = json.loads(out_json.read_text(encoding="utf-8"))
            bf = rep["splits"]["all"]["summary"]["below_first"]
            self.assertEqual(bf["pairs"], 1)
            self.assertEqual(bf["corrected"], 1)
            self.assertEqual(bf["micro_accuracy_baseline"], 0.0)
            self.assertEqual(bf["micro_accuracy_candidate"], 1.0)
            self.assertTrue(out_md.is_file())
            self.assertEqual(bf["by_pair_type"]["p"]["corrected"], 1)
            self.assertIsNone(bf["leave_one_query_out"]["minimum"])
            # A swap at 2 and 3 changes the order, but both remain in the top three.
            k3 = bf["crossings_at_k"]["3"]
            self.assertEqual(k3["reversed_touching_top_k"], 1)
            self.assertEqual(k3["unique_queries_with_crossing"], 0)
            self.assertEqual(k3["any_label_crossed_k"], 0)

            # Extra replay key rejected with exit code 2
            r_extra = _write_jsonl(
                root / "extra.jsonl",
                [{"id": "dev-1", "query": "melanoma", "baseline": ["a"], "candidate": ["a"], "scores": [1]}],
            )
            err = io.StringIO()
            with redirect_stderr(err):
                rc_bad = sens.main(["--corpus", str(cpath), "--replay", str(r_extra), "--out", str(root / "bad.json")])
            self.assertEqual(rc_bad, 2)
            self.assertIn("VALIDATION ERROR", err.getvalue())

            # Duplicate JSON key rejected via integrated evaluate.py parser
            r_dupkey = _write_jsonl(
                root / "dupkey.jsonl",
                ['{"id":"dev-1","id":"dev-1","query":"melanoma","baseline":[],"candidate":[]}'],
            )
            err2 = io.StringIO()
            with redirect_stderr(err2):
                rc_dup = sens.main(["--corpus", str(cpath), "--replay", str(r_dupkey), "--out", str(root / "bad2.json")])
            self.assertEqual(rc_dup, 2)
            self.assertIn("duplicate JSON field", err2.getvalue())

            # Internal whitespace / hyphen differences are NOT folded
            r_punct = _write_jsonl(
                root / "punct.jsonl",
                [_r("dev-1", "melanoma", ["T-cell"], ["T cell"])],
            )
            err3 = io.StringIO()
            with redirect_stderr(err3):
                rc_p = sens.main(["--corpus", str(cpath), "--replay", str(r_punct), "--out", str(root / "bad3.json")])
            self.assertEqual(rc_p, 2)
            self.assertIn("exact same normalized label set", err3.getvalue())


class TestAdversarialBelowFirstMechanics(unittest.TestCase):
    def test_rank_one_winner_swap_does_not_create_artificial_below_first_improvement(self) -> None:
        """Promoting a bad below-first label to rank 1 must NOT drop broken pairs from below-first."""
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            cpath = _write_jsonl(
                root / "corpus.jsonl",
                [
                    _q(
                        "dev-swap",
                        "alpha",
                        "dev",
                        "disease",
                        [
                            ("A", "P", "r1_pair"),       # involves baseline rank 1 (A=1, P=2)
                            ("P", "D", "below_pair"),    # BOTH below baseline rank 1 (P=2, D=3)
                            ("P", "Missing", "unavail"), # preferred-only unavailable
                        ],
                    )
                ],
            )
            # Baseline: [A, P, D, X]. Candidate promotes D to rank 1: [D, A, P, X]
            rpath = _write_jsonl(
                root / "replay.jsonl",
                [_r("dev-swap", "alpha", ["A", "P", "D", "X"], ["D", "A", "P", "X"])],
            )
            corpus = ev.load_corpus(cpath)
            replay = ev.load_replay(rpath, {q.id: q for q in corpus})
            rep = sens.analyze_sensitivity(corpus, replay, bootstrap_resamples=0)
            s = rep["splits"]["all"]["summary"]

            # Complete pair accounting
            pa = s["pair_accounting"]
            self.assertEqual(pa["pairs_total"], 3)
            self.assertEqual(pa["pairs_unavailable"], 1)
            self.assertEqual(pa["pairs_preferred_only"], 1)
            self.assertEqual(pa["pairs_evaluable"], 2)
            self.assertEqual(pa["pairs_involving_baseline_rank_1"], 1)
            self.assertEqual(pa["pairs_below_baseline_rank_1"], 1)

            # Rank-1 change tracked separately
            r1 = s["rank_one"]
            self.assertEqual(r1["changed_queries"], 1)
            self.assertEqual(r1["changed_rate"], 1.0)
            self.assertEqual(r1["inversions_involving_baseline_rank_1"], 1)  # {A, D}
            self.assertEqual(r1["judged_pairs_involving_baseline_rank_1"]["pairs"], 1)
            self.assertEqual(r1["judged_pairs_involving_baseline_rank_1"]["unchanged"], 1)

            # Fixed-baseline below-first pair (P > D) stays in below-first and is BROKEN!
            bf = s["below_first"]
            self.assertEqual(bf["pairs"], 1)
            self.assertEqual(bf["baseline_wins"], 1)
            self.assertEqual(bf["candidate_wins"], 0)
            self.assertEqual(bf["broken"], 1)
            self.assertEqual(bf["micro_accuracy_baseline"], 1.0)
            self.assertEqual(bf["micro_accuracy_candidate"], 0.0)

            # Below-first inversions touching top-3 include {P, D} and flag candidate-rank-1 involvement
            inv3 = s["below_first_inversions"]["top_3"]
            self.assertEqual(inv3["total_inversions"], 1)
            self.assertEqual(inv3["judged_inversions"], 1)
            self.assertEqual(inv3["judged_broken"], 1)
            self.assertEqual(inv3["unjudged_inversions"], 0)
            self.assertEqual(inv3["inversions_involving_candidate_rank_1"], 1)

    def test_depth_bands_and_cutoff_crossings_exact_boundaries(self) -> None:
        """Verify fixed-baseline bands (2-5, 6-10, 11+) and crossings at k=3, 5, 10."""
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            # 14 labels: L1..L14 at baseline ranks 1..14
            base = [f"L{i}" for i in range(1, 15)]
            # Swap pairs across exact boundaries:
            # - (L4 > L3): base (4,3) violation in band 2-5 -> cand (3,4) corrected, crosses k=3!
            # - (L5 > L6): base (5,6) win in band 2-5 -> cand (6,5) broken, crosses k=5!
            # - (L12 > L10): base (12,10) violation in band 6-10 (earlier=10) -> cand (10,12) corrected, crosses k=10!
            # - (L14 > L11): base (14,11) violation in band 11+ (earlier=11) -> cand (11,14) corrected, NO k<=10 crossing!
            # - (L1 > L2): involves baseline rank 1 -> excluded from below-first!
            cand = ["L1", "L2", "L4", "L3", "L6", "L5", "L7", "L8", "L9", "L12", "L14", "L10", "L13", "L11"]
            cpath = _write_jsonl(
                root / "corpus.jsonl",
                [
                    _q(
                        "test-bands",
                        "beta",
                        "test",
                        "anatomy",
                        [
                            ("L1", "L2", "r1"),
                            ("L4", "L3", "b25_k3"),
                            ("L5", "L6", "b25_k5"),
                            ("L12", "L10", "b610_k10"),
                            ("L14", "L11", "b11p_deep"),
                        ],
                    )
                ],
            )
            rpath = _write_jsonl(root / "replay.jsonl", [_r("test-bands", "beta", base, cand)])
            corpus = ev.load_corpus(cpath)
            replay = ev.load_replay(rpath, {q.id: q for q in corpus})
            rep = sens.analyze_sensitivity(corpus, replay, bootstrap_resamples=0)
            bf = rep["splits"]["test"]["summary"]["below_first"]
            inv = rep["splits"]["test"]["summary"]["below_first_inversions"]

            # Depth band counts (by fixed earlier baseline rank!)
            self.assertEqual(bf["pairs"], 4)
            self.assertEqual(bf["depth_bands"]["2-5"]["pairs"], 2)
            self.assertEqual(bf["depth_bands"]["2-5"]["corrected"], 1)
            self.assertEqual(bf["depth_bands"]["2-5"]["broken"], 1)
            self.assertEqual(bf["depth_bands"]["6-10"]["pairs"], 1)
            self.assertEqual(bf["depth_bands"]["6-10"]["corrected"], 1)
            self.assertEqual(bf["depth_bands"]["11+"]["pairs"], 1)
            self.assertEqual(bf["depth_bands"]["11+"]["corrected"], 1)

            # Cutoff crossings at k=3, 5, 10
            c3 = bf["crossings_at_k"]["3"]
            self.assertEqual(c3["crossed_boundary_corrected"], 1)  # L4 entered top-3, L3 exited top-3
            self.assertEqual(c3["crossed_boundary_broken"], 0)
            self.assertEqual(c3["reversed_touching_top_k"], 1)

            c5 = bf["crossings_at_k"]["5"]
            self.assertEqual(c5["crossed_boundary_corrected"], 0)
            self.assertEqual(c5["crossed_boundary_broken"], 1)     # L6 entered top-5, L5 exited top-5
            self.assertEqual(c5["reversed_touching_top_k"], 2)     # both (L4,L3) and (L5,L6)

            c10 = bf["crossings_at_k"]["10"]
            self.assertEqual(c10["crossed_boundary_corrected"], 1) # L12 entered top-10, L10 exited top-10
            self.assertEqual(c10["reversed_touching_top_k"], 3)    # (L4,L3), (L5,L6), (L12,L10); NOT (L14,L11)

            # Exact invariant: judged inversions in top_K == reversed_touching_top_k, and all_pool == reversed
            self.assertEqual(inv["top_3"]["judged_inversions"], c3["reversed_touching_top_k"])
            self.assertEqual(inv["top_5"]["judged_inversions"], c5["reversed_touching_top_k"])
            self.assertEqual(inv["top_10"]["judged_inversions"], c10["reversed_touching_top_k"])
            self.assertEqual(inv["all_pool"]["judged_inversions"], bf["reversed"])
            # Unjudged inversions also captured (e.g. L12 inverted over L11, L14 over L13, etc.)
            self.assertGreater(inv["top_10"]["unjudged_inversions"], 0)
            self.assertEqual(
                inv["all_pool"]["total_inversions"],
                inv["all_pool"]["judged_inversions"] + inv["all_pool"]["unjudged_inversions"],
            )

    def test_zero_judged_reversals_with_heavy_unjudged_disagreements(self) -> None:
        """All judged below-first pairs unchanged while top-5 has many unjudged swaps."""
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            cpath = _write_jsonl(
                root / "corpus.jsonl",
                [
                    _q("test-u1", "q1", "test", "cell", [("J1", "J2", "bf")]),
                    _q("test-u2", "q2", "test", "cell", []),
                ],
            )
            # q1 keeps J1 (rank 2) ahead of J2 (rank 6) but reverses U1, U2, U3 at ranks 3,4,5!
            # q2 reverses U4, U5 at ranks 2,3!
            rpath = _write_jsonl(
                root / "replay.jsonl",
                [
                    _r("test-u1", "q1", ["R1", "J1", "U1", "U2", "U3", "J2"], ["R1", "J1", "U3", "U2", "U1", "J2"]),
                    _r("test-u2", "q2", ["R1", "U4", "U5"], ["R1", "U5", "U4"]),
                ],
            )
            corpus = ev.load_corpus(cpath)
            replay = ev.load_replay(rpath, {q.id: q for q in corpus})
            rep = sens.analyze_sensitivity(corpus, replay, bootstrap_resamples=100, seed=7)
            s = rep["splits"]["test"]["summary"]

            self.assertEqual(s["below_first"]["pairs"], 1)
            self.assertEqual(s["below_first"]["reversed"], 0)
            self.assertEqual(s["below_first"]["unchanged"], 1)
            # Inversions touching top-5: q1 has 3 ({U1,U2},{U1,U3},{U2,U3}), q2 has 1 ({U4,U5}) => 4 total, 0 judged
            inv5 = s["below_first_inversions"]["top_5"]
            self.assertEqual(inv5["total_inversions"], 4)
            self.assertEqual(inv5["judged_inversions"], 0)
            self.assertEqual(inv5["unjudged_inversions"], 4)
            self.assertEqual(inv5["judged_share"], 0.0)
            self.assertEqual(inv5["unjudged_share"], 1.0)
            self.assertEqual(inv5["unique_queries_with_inversions"], 2)
            self.assertEqual(inv5["unique_queries_with_judged_inversions"], 0)
            self.assertEqual(inv5["unique_queries_with_unjudged_inversions"], 2)

    def test_micro_vs_macro_and_query_clustered_uncertainty(self) -> None:
        """Query with 4 corrected pairs vs. query with 1 broken pair separates micro (+0.6) from macro (0.0)."""
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            cpath = _write_jsonl(
                root / "corpus.jsonl",
                [
                    _q(
                        "dev-heavy",
                        "heavy",
                        "dev",
                        "chemical",
                        [("P1", "D1", "t"), ("P2", "D2", "t"), ("P3", "D3", "t"), ("P4", "D4", "t")],
                    ),
                    _q("dev-light", "light", "dev", "chemical", [("Q1", "E1", "t")]),
                ],
            )
            rpath = _write_jsonl(
                root / "replay.jsonl",
                [
                    _r(
                        "dev-heavy",
                        "heavy",
                        ["R1", "D1", "P1", "D2", "P2", "D3", "P3", "D4", "P4"],
                        ["R1", "P1", "D1", "P2", "D2", "P3", "D3", "P4", "D4"],
                    ),
                    _r("dev-light", "light", ["R1", "Q1", "E1"], ["R1", "E1", "Q1"]),
                ],
            )
            corpus = ev.load_corpus(cpath)
            replay = ev.load_replay(rpath, {q.id: q for q in corpus})
            rep1 = sens.analyze_sensitivity(corpus, replay, bootstrap_resamples=500, seed=42)
            rep2 = sens.analyze_sensitivity(corpus, replay, bootstrap_resamples=500, seed=42)
            self.assertEqual(rep1, rep2)  # Deterministic!

            bf = rep1["splits"]["dev"]["summary"]["below_first"]
            self.assertAlmostEqual(bf["micro_accuracy_baseline"], 1 / 5)
            self.assertAlmostEqual(bf["micro_accuracy_candidate"], 4 / 5)
            self.assertAlmostEqual(bf["micro_accuracy_delta"], 3 / 5)
            self.assertAlmostEqual(bf["macro_accuracy_baseline"], 0.5)
            self.assertAlmostEqual(bf["macro_accuracy_candidate"], 0.5)
            self.assertAlmostEqual(bf["macro_accuracy_delta"], 0.0)

            influence = bf["leave_one_query_out"]
            self.assertEqual(influence["minimum"]["delta"], -1)
            self.assertEqual(influence["maximum"]["delta"], 1)

            # Query-clustered sign test: 1 improved query, 1 regressed query -> p = 1.0 (NOT 4 vs 1!)
            unc_micro = bf["paired_uncertainty"]["below_first_micro_accuracy"]
            self.assertEqual(unc_micro["improved_queries"], 1)
            self.assertEqual(unc_micro["regressed_queries"], 1)
            self.assertEqual(unc_micro["n_evaluable_pairs"], 5)
            self.assertAlmostEqual(unc_micro["sign_test_p_two_sided"], 1.0)

    def test_empty_pools_missing_labels_and_empty_denominators_no_false_credit(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            cpath = _write_jsonl(
                root / "corpus.jsonl",
                [
                    _q("dev-empty", "empty", "dev", "ambiguity", [("A", "B", "t")]),
                    _q("dev-r1only", "r1only", "dev", "ambiguity", [("X", "Y", "t"), ("X", "Missing", "t")]),
                ],
            )
            rpath = _write_jsonl(
                root / "replay.jsonl",
                [
                    _r("dev-empty", "empty", [], []),
                    _r("dev-r1only", "r1only", ["X", "Y"], ["X", "Y"]),
                ],
            )
            corpus = ev.load_corpus(cpath)
            replay = ev.load_replay(rpath, {q.id: q for q in corpus})
            rep = sens.analyze_sensitivity(corpus, replay, bootstrap_resamples=100, seed=9)

            # Dev split has 0 below-first pairs and 0 inversions -> every ratio MUST be None!
            dev_s = rep["splits"]["dev"]["summary"]
            self.assertEqual(dev_s["queries"]["empty_queries"], 1)
            self.assertEqual(dev_s["pair_accounting"]["pairs_below_baseline_rank_1"], 0)
            self.assertEqual(dev_s["pair_accounting"]["pairs_involving_baseline_rank_1"], 1)
            self.assertEqual(dev_s["pair_accounting"]["pairs_unavailable"], 2)
            self.assertIsNone(dev_s["below_first"]["micro_accuracy_baseline"])
            self.assertIsNone(dev_s["below_first"]["micro_accuracy_candidate"])
            self.assertIsNone(dev_s["below_first"]["macro_accuracy_baseline"])
            self.assertIsNone(dev_s["below_first"]["paired_uncertainty"]["below_first_micro_accuracy"]["delta"])
            self.assertIsNone(dev_s["below_first_inversions"]["top_10"]["judged_share"])

            # Empty test split (0 queries in test) must also stay clean with None denominators
            test_s = rep["splits"]["test"]["summary"]
            self.assertEqual(test_s["queries"]["corpus_queries"], 0)
            self.assertIsNone(test_s["rank_one"]["changed_rate"])
            self.assertIsNone(test_s["pair_accounting"]["evaluable_share"])
            self.assertIsNone(test_s["below_first"]["micro_accuracy_baseline"])

            # Markdown renders cleanly with "n/a" rather than raising on None
            md = sens.format_markdown_report(rep)
            self.assertIn("n/a", md)


if __name__ == "__main__":
    unittest.main()
