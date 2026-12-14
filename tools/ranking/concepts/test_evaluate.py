#!/usr/bin/env python3
"""Comprehensive unit and integration tests for evaluate.py and corpus.jsonl.

Uses Python 3.11+ stdlib only and zero hardcoded absolute paths.
"""

from __future__ import annotations

import csv
import io
import json
import math
import random
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

import evaluate as ev

ROOT = Path(__file__).resolve().parent
REAL_CORPUS = ROOT / "corpus.jsonl"
SYNTH_CORPUS = ROOT / "fixtures" / "synthetic_corpus.jsonl"
SYNTH_REPLAY = ROOT / "fixtures" / "synthetic_replay.jsonl"


def _write_jsonl(path: Path, rows: list[dict | str]) -> Path:
    lines = [r if isinstance(r, str) else json.dumps(r, ensure_ascii=False) for r in rows]
    path.write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")
    return path


class TestNormalizationAndValidation(unittest.TestCase):
    def test_normalize_label_trim_and_case_only(self) -> None:
        self.assertEqual(ev.normalize_label("  Melanoma\t\n "), "melanoma")
        self.assertEqual(ev.normalize_label("TNF-Alpha"), "tnf-alpha")
        # Internal spaces and punctuation are preserved verbatim (trim-only!)
        self.assertNotEqual(ev.normalize_label("T-cell"), ev.normalize_label("T cell"))
        self.assertNotEqual(ev.normalize_label("type  2 diabetes"), ev.normalize_label("type 2 diabetes"))

    def test_replay_exact_keys_strict(self) -> None:
        corpus = ev.load_corpus(SYNTH_CORPUS)
        corpus_by_id = {q.id: q for q in corpus}
        with tempfile.TemporaryDirectory() as td:
            # Extra key rejected
            p_extra = _write_jsonl(
                Path(td) / "extra.jsonl",
                [{"id": "dev-disease-melanoma", "query": "melanoma", "baseline": [], "candidate": [], "extra": 1}],
            )
            with self.assertRaisesRegex(ev.ValidationError, "EXACTLY"):
                ev.load_replay(p_extra, corpus_by_id, allow_partial_replay=True)

            # Missing key rejected
            p_miss = _write_jsonl(
                Path(td) / "miss.jsonl",
                [{"id": "dev-disease-melanoma", "query": "melanoma", "baseline": []}],
            )
            with self.assertRaisesRegex(ev.ValidationError, "EXACTLY"):
                ev.load_replay(p_miss, corpus_by_id, allow_partial_replay=True)

    def test_replay_rejects_duplicates_set_mismatch_and_over_cap(self) -> None:
        corpus = ev.load_corpus(SYNTH_CORPUS)
        corpus_by_id = {q.id: q for q in corpus}
        with tempfile.TemporaryDirectory() as td:
            # Duplicate normalized label in baseline
            p_dup = _write_jsonl(
                Path(td) / "dup.jsonl",
                [{"id": "dev-disease-melanoma", "query": "melanoma", "baseline": ["Melanoma", " melanoma "], "candidate": ["Melanoma", "melanoma"]}],
            )
            with self.assertRaisesRegex(ev.ValidationError, "duplicate label"):
                ev.load_replay(p_dup, corpus_by_id, allow_partial_replay=True)

            # Candidate set != baseline set
            p_set = _write_jsonl(
                Path(td) / "set.jsonl",
                [{"id": "dev-disease-melanoma", "query": "melanoma", "baseline": ["Melanoma", "A"], "candidate": ["Melanoma", "B"]}],
            )
            with self.assertRaisesRegex(ev.ValidationError, "exact same normalized label set"):
                ev.load_replay(p_set, corpus_by_id, allow_partial_replay=True)

            # Exceeding top-100 cap rejected by default
            labels_101 = [f"Label {i}" for i in range(101)]
            p_cap = _write_jsonl(
                Path(td) / "cap.jsonl",
                [{"id": "dev-disease-melanoma", "query": "melanoma", "baseline": labels_101, "candidate": list(reversed(labels_101))}],
            )
            with self.assertRaisesRegex(ev.ValidationError, "exceeding max 100"):
                ev.load_replay(p_cap, corpus_by_id, allow_partial_replay=True)
            # Passes when max_labels=0 (uncapped)
            loaded = ev.load_replay(p_cap, corpus_by_id, max_labels=0, allow_partial_replay=True)
            self.assertEqual(len(loaded["dev-disease-melanoma"].baseline), 101)

    def test_replay_rejects_unknown_id_query_mismatch_blank_lines_and_partial_by_default(self) -> None:
        corpus = ev.load_corpus(SYNTH_CORPUS)
        corpus_by_id = {q.id: q for q in corpus}
        with tempfile.TemporaryDirectory() as td:
            # Unknown ID
            p_unk = _write_jsonl(
                Path(td) / "unk.jsonl",
                [{"id": "does-not-exist", "query": "melanoma", "baseline": [], "candidate": []}],
            )
            with self.assertRaisesRegex(ev.ValidationError, "does not exist in corpus"):
                ev.load_replay(p_unk, corpus_by_id, allow_partial_replay=True)

            # Query string mismatch
            p_qmis = _write_jsonl(
                Path(td) / "qmis.jsonl",
                [{"id": "dev-disease-melanoma", "query": "Melanoma", "baseline": [], "candidate": []}],
            )
            with self.assertRaisesRegex(ev.ValidationError, "query mismatch"):
                ev.load_replay(p_qmis, corpus_by_id, allow_partial_replay=True)

            # Partial replay rejected by default
            p_part = _write_jsonl(
                Path(td) / "part.jsonl",
                [{"id": "dev-disease-melanoma", "query": "melanoma", "baseline": [], "candidate": []}],
            )
            with self.assertRaisesRegex(ev.ValidationError, "missing .* corpus queries"):
                ev.load_replay(p_part, corpus_by_id, split_filter="dev", allow_partial_replay=False)

            # Empty line in JSONL rejected
            p_blank = Path(td) / "blank.jsonl"
            p_blank.write_text(
                json.dumps({"id": "dev-disease-melanoma", "query": "melanoma", "baseline": [], "candidate": []})
                + "\n\n",
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ev.ValidationError, "empty line"):
                ev.load_replay(p_blank, corpus_by_id, allow_partial_replay=True)

            # Non-string / empty string label rejected
            p_badlbl = _write_jsonl(
                Path(td) / "badlbl.jsonl",
                [{"id": "dev-disease-melanoma", "query": "melanoma", "baseline": ["   "], "candidate": ["   "]}],
            )
            with self.assertRaisesRegex(ev.ValidationError, "non-empty string"):
                ev.load_replay(p_badlbl, corpus_by_id, allow_partial_replay=True)

    def test_corpus_validation_catches_invalid_split_overlaps_and_cycles(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            # Invalid split
            p_split = _write_jsonl(
                Path(td) / "bad_split.jsonl",
                [{"id": "q1", "query": "melanoma", "category": "disease", "split": "val"}],
            )
            with self.assertRaisesRegex(ev.ValidationError, "split must be one of"):
                ev.load_corpus(p_split)

            # Preferred & undesirable overlap
            p_ov = _write_jsonl(
                Path(td) / "ov.jsonl",
                [{
                    "id": "q1", "query": "melanoma", "category": "disease", "split": "dev",
                    "preferred_labels": ["Melanoma"], "undesirable_labels": [" melanoma "],
                }],
            )
            with self.assertRaisesRegex(ev.ValidationError, "overlap"):
                ev.load_corpus(p_ov)

            # Preference 3-cycle A > B > C > A
            p_cyc = _write_jsonl(
                Path(td) / "cyc.jsonl",
                [{
                    "id": "q1", "query": "x", "category": "disease", "split": "dev",
                    "preferences": [
                        {"preferred": "A", "dispreferred": "B", "reason": "r1"},
                        {"preferred": "B", "dispreferred": "C", "reason": "r2"},
                        {"preferred": "C", "dispreferred": "a", "reason": "r3"},
                    ],
                }],
            )
            with self.assertRaisesRegex(ev.ValidationError, "cycle"):
                ev.load_corpus(p_cyc)

            # Topic family leakage caught by check_corpus_hygiene
            p_leak = _write_jsonl(
                Path(td) / "leak.jsonl",
                [
                    {"id": "q1", "query": "melanoma", "category": "disease", "split": "dev", "topic_family": "skin"},
                    {"id": "q2", "query": "nevus", "category": "disease", "split": "test", "topic_family": "skin"},
                ],
            )
            hyg = ev.check_corpus_hygiene(ev.load_corpus(p_leak))
            self.assertFalse(hyg["valid_hygiene"])
            self.assertEqual(hyg["topic_family_overlap"], ["skin"])


class TestSyntheticEvaluationAndNoFalseCredit(unittest.TestCase):
    def setUp(self) -> None:
        self.corpus = ev.load_corpus(SYNTH_CORPUS)
        self.replay = ev.load_replay(SYNTH_REPLAY, {q.id: q for q in self.corpus})
        self.report = ev.evaluate_replay(self.corpus, self.replay, bootstrap_resamples=500, seed=12345)

    def test_coverage_separated_from_ranking_and_no_false_credit(self) -> None:
        cov = self.report["overall"]["coverage"]
        self.assertEqual(cov["corpus_queries_in_slice"], 6)
        self.assertEqual(cov["replayed_queries"], 6)
        self.assertEqual(cov["empty_queries"], 1)
        self.assertEqual(cov["non_empty_queries"], 5)

        # Total pairs in synthetic corpus: melanoma(3) + glycolysis(1) + heart_attack(1) + lung(2) + kidney(1) + empty(1) = 9
        # Evaluable pairs (both labels present): melanoma(3) + glycolysis(1) + lung(2) + kidney(1) = 7
        # heart_attack pair is preferred_only (1); empty pair is neither_present (1) -> NEVER counted as wins!
        self.assertEqual(cov["pairs_total"], 9)
        self.assertEqual(cov["pairs_both_present"], 7)
        self.assertEqual(cov["pairs_preferred_only"], 1)
        self.assertEqual(cov["pairs_dispreferred_only"], 0)
        self.assertEqual(cov["pairs_neither_present"], 1)
        self.assertAlmostEqual(cov["pairs_evaluable_coverage"], 7 / 9)

        # Check exact pairwise wins on the 7 evaluable pairs:
        # Baseline: melanoma 1/3, glycolysis 1/1, lung 1/2, kidney 0/1 -> 3/7
        # Candidate: melanoma 3/3, glycolysis 0/1, lung 1/2, kidney 1/1 -> 5/7
        base_pw = self.report["overall"]["baseline"]["pairwise"]
        cand_pw = self.report["overall"]["candidate"]["pairwise"]
        self.assertEqual(base_pw["pairs_evaluable"], 7)
        self.assertEqual(base_pw["pairs_wins"], 3)
        self.assertEqual(cand_pw["pairs_wins"], 5)
        self.assertAlmostEqual(base_pw["accuracy_micro"], 3 / 7)
        self.assertAlmostEqual(cand_pw["accuracy_micro"], 5 / 7)
        # Unconditional divides by all 9 pairs (missing pairs get 0 credit)
        self.assertAlmostEqual(cand_pw["accuracy_unconditional"], 5 / 9)

        # Exact-first: 5 judged queries (heart attack has exact_first_label=null -> excluded!),
        # 4 present (empty-pool is absent -> gets 0 in unconditional, excluded from _present!)
        base_ef = self.report["overall"]["baseline"]["exact_first"]
        cand_ef = self.report["overall"]["candidate"]["exact_first"]
        self.assertEqual(base_ef["n_judged"], 5)
        self.assertEqual(base_ef["n_present"], 4)
        # Baseline rank-1 exact hits: melanoma, glycolysis, lung -> 3/5 all, 3/4 present
        # Candidate rank-1 exact hits: melanoma (trimmed lowercase match!), kidney -> 2/5 all, 2/4 present
        self.assertAlmostEqual(base_ef["hit_at_1"], 3 / 5)
        self.assertAlmostEqual(base_ef["hit_at_1_present"], 3 / 4)
        self.assertAlmostEqual(cand_ef["hit_at_1"], 2 / 5)
        self.assertAlmostEqual(cand_ef["hit_at_1_present"], 2 / 4)

    def test_outcomes_melanoma_improvement_pathway_regression_and_mixed(self) -> None:
        self.assertEqual(
            self.report["outcome_counts"],
            {"improved": 2, "regressed": 1, "mixed": 1, "unchanged": 2},
        )
        imp_ids = {r["id"] for r in self.report["improvements"]}
        reg_ids = {r["id"] for r in self.report["regressions"]}
        mix_ids = {r["id"] for r in self.report["mixed"]}
        self.assertEqual(imp_ids, {"dev-disease-melanoma", "test-iri-kidney"})
        self.assertEqual(reg_ids, {"dev-pathway-glycolysis"})
        self.assertEqual(mix_ids, {"test-disease-lung-cancer"})

        # Verify melanoma specific details
        mel = [r for r in self.report["improvements"] if r["id"] == "dev-disease-melanoma"][0]
        self.assertEqual(mel["exact_first_rank_baseline"], 1)
        self.assertEqual(mel["exact_first_rank_candidate"], 1)
        self.assertEqual(len(mel["pairs_fixed"]), 2)
        self.assertEqual(mel["pairs_broken"], [])

        # Verify by_pair_type captures concept_over_pathway fix AND pathway_over_base regression
        pt = self.report["by_pair_type"]
        self.assertEqual(pt["concept_over_pathway"]["fixed"], 1)
        self.assertEqual(pt["concept_over_pathway"]["broken"], 0)
        self.assertEqual(pt["pathway_over_base"]["fixed"], 0)
        self.assertEqual(pt["pathway_over_base"]["broken"], 1)

    def test_empty_query_no_false_credit_isolated(self) -> None:
        # Evaluate ONLY the empty query in isolation
        empty_only_corpus = [q for q in self.corpus if q.id == "test-empty-pool"]
        empty_only_replay = {"test-empty-pool": self.replay["test-empty-pool"]}
        rep = ev.evaluate_replay(empty_only_corpus, empty_only_replay, bootstrap_resamples=100, seed=7)
        b = rep["overall"]["baseline"]
        self.assertEqual(b["preferred"]["mrr"], 0.0)
        self.assertIsNone(b["preferred"]["mrr_present"])
        self.assertEqual(b["relevant"]["ndcg_at_10"], 0.0)
        self.assertIsNone(b["relevant"]["ndcg_at_10_pool"])
        self.assertIsNone(b["pairwise"]["accuracy_micro"])
        self.assertEqual(b["pairwise"]["accuracy_unconditional"], 0.0)
        self.assertEqual(b["intrusions"]["rate_at_5"], 0.0)
        self.assertIsNone(b["intrusions"]["rate_at_5_present"])
        self.assertEqual(rep["overall"]["coverage"]["undesirable_pool_presence_rate"], 0.0)

    def test_paired_uncertainty_reproducibility_and_sign_test(self) -> None:
        rep2 = ev.evaluate_replay(self.corpus, self.replay, bootstrap_resamples=500, seed=12345)
        self.assertEqual(self.report["overall"]["paired_uncertainty"], rep2["overall"]["paired_uncertainty"])

        # Exact analytical two-sided binomial sign test: 6 wins, 0 losses -> 2 * (1/2)^6 = 0.03125
        self.assertAlmostEqual(ev._exact_sign_test_p_value(6, 0), 0.03125)
        self.assertAlmostEqual(ev._exact_sign_test_p_value(3, 3), 1.0)
        self.assertIsNone(ev._exact_sign_test_p_value(0, 0))

    def test_blinded_review_export_modes_and_no_leakage(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            out_pairs = Path(td) / "pairs"
            res_p = ev.export_blinded_review(self.corpus, out_pairs, mode="pairs", seed=99)
            self.assertEqual(res_p["exported_items"], 9)
            packet_text = (out_pairs / "blinded_pairs_review.jsonl").read_text(encoding="utf-8")
            key_lines = [
                json.loads(l)
                for l in (out_pairs / "blinded_pairs_key.jsonl").read_text(encoding="utf-8").splitlines()
            ]
            self.assertEqual(len(key_lines), 9)
            # Packet MUST NOT leak ground-truth hypothesis direction or reasons
            self.assertNotIn("machine_hypothesis_winner", packet_text)
            self.assertNotIn("dispreferred", packet_text)
            self.assertNotIn("pair_type", packet_text)
            for line in packet_text.splitlines():
                self.assertEqual("", json.loads(line)["intent_summary"])
            # CSV has matching rows
            with (out_pairs / "blinded_pairs_review.csv").open(encoding="utf-8") as f:
                csv_rows = list(csv.DictReader(f))
            self.assertEqual(len(csv_rows), 9)

            # Side-by-side mode
            out_ab = Path(td) / "ab"
            res_ab = ev.export_blinded_review(
                self.corpus, out_ab, replay_by_id=self.replay, mode="side-by-side", top_k=5, seed=99
            )
            # 4 queries changed order in top-5: melanoma, glycolysis, lung, kidney
            self.assertEqual(res_ab["exported_items"], 4)
            ab_text = (out_ab / "blinded_ab_review.jsonl").read_text(encoding="utf-8")
            self.assertNotIn("baseline", ab_text)
            self.assertNotIn("candidate", ab_text)
            ab_md = (out_ab / "blinded_ab_review.md").read_text(encoding="utf-8")
            self.assertIn("List A", ab_md)
            self.assertIn("List B", ab_md)
            ab_keys = [
                json.loads(l)
                for l in (out_ab / "blinded_ab_key.jsonl").read_text(encoding="utf-8").splitlines()
            ]
            for k in ab_keys:
                self.assertEqual({k["list_a_system"], k["list_b_system"]}, {"baseline", "candidate"})


class TestCliAndRealCorpusIntegrity(unittest.TestCase):
    def test_cli_direct_and_subcommands(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            out_json = Path(td) / "report.json"
            out_md = Path(td) / "report.md"
            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = ev.main([
                    "--corpus", str(SYNTH_CORPUS),
                    "--replay", str(SYNTH_REPLAY),
                    "--bootstrap", "200",
                    "--seed", "42",
                    "--out", str(out_json),
                    "--markdown", str(out_md),
                ])
            self.assertEqual(rc, 0)
            self.assertTrue(out_json.is_file())
            self.assertTrue(out_md.is_file())
            data = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertIn("provisional machine-authored hypothesis", data["metadata"]["provisional_warning"])

            # Invalid replay exits with code 2
            err = io.StringIO()
            with redirect_stderr(err):
                rc_bad = ev.main(["validate-replay", "--corpus", str(SYNTH_CORPUS), "--replay", str(SYNTH_CORPUS)])
            self.assertEqual(rc_bad, 2)
            self.assertIn("VALIDATION ERROR", err.getvalue())

    def test_real_corpus_meets_all_requirements(self) -> None:
        corpus = ev.load_corpus(REAL_CORPUS)
        self.assertGreaterEqual(len(corpus), 200)
        self.assertLessEqual(len(corpus), 300)

        hyg = ev.check_corpus_hygiene(corpus)
        self.assertTrue(hyg["valid_hygiene"], f"Corpus hygiene issues: {hyg['issues']}")
        self.assertEqual(hyg["topic_family_overlap"], [])
        self.assertEqual(hyg["trivial_exact_self_only_queries"], 0)
        self.assertGreaterEqual(hyg["total_preference_pairs"], 400)

        # Every row explicitly labeled provisional machine hypothesis (NOT expert gold)
        for q in corpus:
            self.assertEqual(q.judgment_status, "provisional_machine_hypothesis")

        # Required melanoma dev row
        mel = [q for q in corpus if q.query.lower() == "melanoma"]
        self.assertEqual(len(mel), 1)
        m = mel[0]
        self.assertEqual(m.split, "dev")
        self.assertEqual(ev.normalize_label(m.exact_first_label or ""), "melanoma")
        pair_set = {(p.preferred_norm, p.dispreferred_norm) for p in m.preferences}
        self.assertIn(("malignant melanoma", "melanoma pathway"), pair_set)
        self.assertIn(
            ("malignant melanoma", "nci ctep sdc melanoma sub-category terminology"),
            pair_set,
        )

        # End-to-end synthetic replay over the FULL real corpus (reversed-bad baseline vs ideal candidate)
        with tempfile.TemporaryDirectory() as td:
            replay_rows = []
            for q in corpus:
                ideal: list[str] = []
                seen: set[str] = set()
                for lbl in (
                    ([q.exact_first_label] if q.exact_first_label else [])
                    + list(q.preferred_labels)
                    + list(q.acceptable_labels)
                    + [p.preferred for p in q.preferences]
                    + list(q.undesirable_labels)
                    + [p.dispreferred for p in q.preferences]
                ):
                    n = ev.normalize_label(lbl)
                    if n not in seen:
                        seen.add(n)
                        ideal.append(lbl)
                replay_rows.append(
                    {
                        "id": q.id,
                        "query": q.query,
                        "baseline": list(reversed(ideal)),
                        "candidate": ideal,
                    }
                )
            p_rep = _write_jsonl(Path(td) / "full_replay.jsonl", replay_rows)
            loaded = ev.load_replay(p_rep, {q.id: q for q in corpus})
            rep = ev.evaluate_replay(corpus, loaded, bootstrap_resamples=200, seed=42)
            # Candidate (ideal topological order) should achieve 1.0 exact_first, 1.0 preferred MRR, 1.0 pairwise!
            cand_ov = rep["overall"]["candidate"]
            self.assertAlmostEqual(cand_ov["exact_first"]["hit_at_1"], 1.0)
            self.assertAlmostEqual(cand_ov["preferred"]["mrr"], 1.0)
            self.assertAlmostEqual(cand_ov["pairwise"]["accuracy_micro"], 1.0)
            self.assertGreater(rep["overall"]["delta"]["pairwise"]["accuracy_micro"], 0.8)


if __name__ == "__main__":
    unittest.main()
