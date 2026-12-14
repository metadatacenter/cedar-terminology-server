#!/usr/bin/env python3
"""Offline below-first sensitivity diagnostics for CEDAR between-label concept ranking.

Isolates preference pairs where BOTH labels sit strictly below baseline rank 1
(fixed-baseline partition) while retaining first-rank and unavailable-pair accounting,
depth bands, cutoff crossings, query-clustered paired uncertainty, and full below-first
inversion audits (judged vs. unjudged disagreements touching top K).

Imports sibling `evaluate.py` (via PYTHONPATH or adjacent placement). Python 3.11+ stdlib only.
"""

from __future__ import annotations

import argparse
import json
import random
import sys
from collections import Counter
from pathlib import Path
from typing import Any

import evaluate as ev

DEPTH_BANDS = ("2-5", "6-10", "11+")
CUTOFF_KS = (3, 5, 10)
INVERSION_BUCKETS = ("top_3", "top_5", "top_10", "all_pool")
SAMPLE_UNJUDGED_CAP = 10


def _depth_band(earlier_baseline_rank: int) -> str:
    if earlier_baseline_rank <= 5:
        return "2-5"
    if earlier_baseline_rank <= 10:
        return "6-10"
    return "11+"


def _summarize_pair_group(
    per_query_pairs: list[list[dict[str, Any]]],
) -> dict[str, Any]:
    total = 0
    base_wins = 0
    cand_wins = 0
    corrected = 0
    broken = 0
    unchanged_wins = 0
    unchanged_violations = 0
    macro_base: list[float] = []
    macro_cand: list[float] = []

    for q_pairs in per_query_pairs:
        if not q_pairs:
            continue
        qn = len(q_pairs)
        qb = sum(1 for p in q_pairs if p["baseline_win"])
        qc = sum(1 for p in q_pairs if p["candidate_win"])
        total += qn
        base_wins += qb
        cand_wins += qc
        macro_base.append(qb / qn)
        macro_cand.append(qc / qn)
        for p in q_pairs:
            tr = p["transition"]
            if tr == "corrected":
                corrected += 1
            elif tr == "broken":
                broken += 1
            elif tr == "unchanged_win":
                unchanged_wins += 1
            else:
                unchanged_violations += 1

    reversed_cnt = corrected + broken
    unchanged = unchanged_wins + unchanged_violations
    micro_b = ev._safe_ratio(base_wins, total)
    micro_c = ev._safe_ratio(cand_wins, total)
    mac_b = ev._safe_mean(macro_base)
    mac_c = ev._safe_mean(macro_cand)
    return {
        "pairs": total,
        "n_queries": len(macro_base),
        "baseline_wins": base_wins,
        "baseline_violations": total - base_wins,
        "candidate_wins": cand_wins,
        "candidate_violations": total - cand_wins,
        "corrected": corrected,
        "broken": broken,
        "reversed": reversed_cnt,
        "unchanged": unchanged,
        "unchanged_wins": unchanged_wins,
        "unchanged_violations": unchanged_violations,
        "micro_accuracy_baseline": micro_b,
        "micro_accuracy_candidate": micro_c,
        "micro_accuracy_delta": ev._delta(micro_c, micro_b),
        "macro_accuracy_baseline": mac_b,
        "macro_accuracy_candidate": mac_c,
        "macro_accuracy_delta": ev._delta(mac_c, mac_b),
    }


def _paired_uncertainty_below_first(
    records: list[dict[str, Any]],
    *,
    resamples: int,
    seed: int,
) -> dict[str, Any]:
    if not records or resamples <= 0:
        return {}

    # Resample whole evaluable queries, retaining pair counts as micro weights.
    # Stream the draws so memory use does not grow as queries times resamples.
    clusters = [
        (r["pairs_below_baseline_rank_1"],
         r["below_first_candidate_wins"] - r["below_first_baseline_wins"])
        for r in records if r["pairs_below_baseline_rank_1"]
    ]
    n = len(clusters)
    total = sum(count for count, _ in clusters)
    wins = sum(diff > 0 for _, diff in clusters)
    losses = sum(diff < 0 for _, diff in clusters)
    rng = random.Random(seed)
    micro, macro = [], []
    if n:
        for _ in range(resamples):
            pairs = delta = 0
            mean = 0.0
            for _ in range(n):
                count, diff = rng.choice(clusters)
                pairs += count
                delta += diff
                mean += diff / count
            micro.append(delta / pairs)
            macro.append(mean / n)

    def stats(draws, observed):
        draws.sort()
        return {
            "n_evaluable_queries": n,
            "delta": observed,
            "ci95_low": ev._percentile(draws, 0.025) if draws else None,
            "ci95_high": ev._percentile(draws, 0.975) if draws else None,
            "improved_queries": wins,
            "regressed_queries": losses,
            "tied_queries": n - wins - losses,
            "sign_test_p_two_sided": ev._exact_sign_test_p_value(wins, losses),
        }

    micro_unc = stats(micro, ev._safe_ratio(sum(d for _, d in clusters), total))
    micro_unc["n_evaluable_pairs"] = total
    macro_unc = stats(macro, ev._safe_mean([d / c for c, d in clusters]))
    return {
        "below_first_micro_accuracy": micro_unc,
        "below_first_macro_accuracy": macro_unc,
    }


def _analyze_query(query: ev.CorpusQuery, row: ev.ReplayRow) -> dict[str, Any]:
    base_norms = row.baseline_norms
    cand_norms = row.candidate_norms
    pool_size = len(base_norms)
    order_changed = base_norms != cand_norms

    base_rank: dict[str, int] = {lbl: idx for idx, lbl in enumerate(base_norms, start=1)}
    cand_rank: dict[str, int] = {lbl: idx for idx, lbl in enumerate(cand_norms, start=1)}
    base_display: dict[str, str] = {norm: raw for norm, raw in zip(base_norms, row.baseline)}

    rank_1_changed = pool_size > 0 and base_norms[0] != cand_norms[0]
    base_r1 = row.baseline[0] if pool_size > 0 else None
    cand_r1 = row.candidate[0] if pool_size > 0 else None
    base_r1_in_cand = cand_rank[base_norms[0]] if pool_size > 0 else None
    cand_r1_in_base = base_rank[cand_norms[0]] if pool_size > 0 else None
    inversions_involving_base_r1 = (base_r1_in_cand - 1) if base_r1_in_cand is not None else 0

    pref_only = 0
    dispref_only = 0
    neither = 0
    rank1_pairs: list[dict[str, Any]] = []
    below_pairs: list[dict[str, Any]] = []

    # Map unordered judged label pairs -> preference transition for inversion attribution
    judged_below_map: dict[frozenset[str], str] = {}

    for pair in query.preferences:
        bp = base_rank.get(pair.preferred_norm)
        bd = base_rank.get(pair.dispreferred_norm)
        if bp is None and bd is None:
            neither += 1
            continue
        if bp is not None and bd is None:
            pref_only += 1
            continue
        if bp is None and bd is not None:
            dispref_only += 1
            continue

        cp = cand_rank[pair.preferred_norm]
        cd = cand_rank[pair.dispreferred_norm]
        b_win = bp < bd
        c_win = cp < cd
        if not b_win and c_win:
            transition = "corrected"
        elif b_win and not c_win:
            transition = "broken"
        elif b_win and c_win:
            transition = "unchanged_win"
        else:
            transition = "unchanged_violation"

        early_base = min(bp, bd)
        detail = {
            "preferred": pair.preferred,
            "dispreferred": pair.dispreferred,
            "pair_type": pair.pair_type,
            "reason": pair.reason,
            "baseline_preferred_rank": bp,
            "baseline_dispreferred_rank": bd,
            "candidate_preferred_rank": cp,
            "candidate_dispreferred_rank": cd,
            "baseline_win": b_win,
            "candidate_win": c_win,
            "transition": transition,
        }
        if early_base == 1:
            rank1_pairs.append(detail)
        else:
            detail["depth_band"] = _depth_band(early_base)
            below_pairs.append(detail)
            judged_below_map[frozenset((pair.preferred_norm, pair.dispreferred_norm))] = transition

    # Enumerate ALL fixed-baseline below-first pair inversions: 2 <= b(u) < b(v) and c(u) > c(v)
    inv_buckets: dict[str, dict[str, int]] = {
        key: {
            "total": 0,
            "judged": 0,
            "judged_corrected": 0,
            "judged_broken": 0,
            "unjudged": 0,
            "involves_candidate_rank_1": 0,
        }
        for key in INVERSION_BUCKETS
    }
    unjudged_top10_samples: list[tuple[int, int, int, dict[str, Any]]] = []
    cand_r1_norm = cand_norms[0] if pool_size > 0 else None

    if order_changed and pool_size >= 3:
        for i in range(1, pool_size):
            u = base_norms[i]
            bu = i + 1
            cu = cand_rank[u]
            for j in range(i + 1, pool_size):
                v = base_norms[j]
                bv = j + 1
                cv = cand_rank[v]
                if cu <= cv:
                    continue
                # Inversion: u ranked ahead of v in baseline (2 <= bu < bv), v ranks ahead of u in candidate (cv < cu)
                touch_min = min(bu, cv)
                pair_key = frozenset((u, v))
                judged_tr = judged_below_map.get(pair_key)
                is_judged = judged_tr is not None
                hits_cand_r1 = (v == cand_r1_norm) or (u == cand_r1_norm)

                target_keys = ["all_pool"]
                for k in CUTOFF_KS:
                    if touch_min <= k:
                        target_keys.append(f"top_{k}")

                for bk in target_keys:
                    b = inv_buckets[bk]
                    b["total"] += 1
                    if is_judged:
                        b["judged"] += 1
                        if judged_tr == "corrected":
                            b["judged_corrected"] += 1
                        elif judged_tr == "broken":
                            b["judged_broken"] += 1
                    else:
                        b["unjudged"] += 1
                    if hits_cand_r1:
                        b["involves_candidate_rank_1"] += 1

                if not is_judged and touch_min <= 10:
                    unjudged_top10_samples.append(
                        (
                            touch_min,
                            bu,
                            bv,
                            {
                                "baseline_earlier": base_display[u],
                                "baseline_later": base_display[v],
                                "baseline_ranks": [bu, bv],
                                "candidate_ranks": [cu, cv],
                                "involves_candidate_rank_1": hits_cand_r1,
                            },
                        )
                    )

    unjudged_top10_samples.sort(key=lambda item: (item[0], item[1], item[2]))
    sample_unjudged = [item[3] for item in unjudged_top10_samples[:SAMPLE_UNJUDGED_CAP]]

    bf_total = len(below_pairs)
    bf_base_wins = sum(1 for p in below_pairs if p["baseline_win"])
    bf_cand_wins = sum(1 for p in below_pairs if p["candidate_win"])
    bf_corrected = sum(1 for p in below_pairs if p["transition"] == "corrected")
    bf_broken = sum(1 for p in below_pairs if p["transition"] == "broken")
    bf_acc_b = ev._safe_ratio(bf_base_wins, bf_total)
    bf_acc_c = ev._safe_ratio(bf_cand_wins, bf_total)
    band_counts = Counter(p["depth_band"] for p in below_pairs)

    return {
        "id": query.id,
        "query": query.query,
        "split": query.split,
        "category": query.category,
        "topic_family": query.topic_family,
        "pool_size": pool_size,
        "is_empty": pool_size == 0,
        "order_changed": order_changed,
        "rank_1_changed": rank_1_changed,
        "baseline_rank_1": base_r1,
        "candidate_rank_1": cand_r1,
        "baseline_rank_1_in_candidate": base_r1_in_cand,
        "candidate_rank_1_in_baseline": cand_r1_in_base,
        "inversions_involving_baseline_rank_1": inversions_involving_base_r1,
        "pairs_total": len(query.preferences),
        "pairs_evaluable": len(rank1_pairs) + bf_total,
        "pairs_unavailable": pref_only + dispref_only + neither,
        "pairs_preferred_only": pref_only,
        "pairs_dispreferred_only": dispref_only,
        "pairs_neither_present": neither,
        "pairs_involving_baseline_rank_1": len(rank1_pairs),
        "pairs_below_baseline_rank_1": bf_total,
        "below_first_baseline_wins": bf_base_wins,
        "below_first_candidate_wins": bf_cand_wins,
        "below_first_corrected": bf_corrected,
        "below_first_broken": bf_broken,
        "below_first_unchanged": bf_total - bf_corrected - bf_broken,
        "below_first_accuracy_baseline": bf_acc_b,
        "below_first_accuracy_candidate": bf_acc_c,
        "below_first_accuracy_delta": ev._delta(bf_acc_c, bf_acc_b),
        "below_first_depth_bands": {b: band_counts.get(b, 0) for b in DEPTH_BANDS},
        "below_first_inversions_touching_top": inv_buckets,
        "below_first_pair_details": below_pairs,
        "sample_unjudged_inversions_top_10": sample_unjudged,
        "_rank1_pairs": rank1_pairs,
        "_below_pairs": below_pairs,
    }


def _summarize_crossings(records: list[dict[str, Any]]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for k in CUTOFF_KS:
        strad_b = strad_c = 0
        rev_touch = corr_touch = brok_touch = 0
        cross_corr = cross_brok = 0
        pref_in = pref_out = dispref_in = dispref_out = 0
        any_lbl_cross = 0
        q_with_cross = 0
        for r in records:
            q_hit = False
            for p in r["_below_pairs"]:
                bp, bd = p["baseline_preferred_rank"], p["baseline_dispreferred_rank"]
                cp, cd = p["candidate_preferred_rank"], p["candidate_dispreferred_rank"]
                if min(bp, bd) <= k < max(bp, bd):
                    strad_b += 1
                if min(cp, cd) <= k < max(cp, cd):
                    strad_c += 1
                tr = p["transition"]
                touch_min = min(bp, bd, cp, cd)
                if tr in ("corrected", "broken") and touch_min <= k:
                    rev_touch += 1
                    if tr == "corrected":
                        corr_touch += 1
                    else:
                        brok_touch += 1
                if bd <= k < bp and cp <= k < cd:
                    cross_corr += 1
                if bp <= k < bd and cd <= k < cp:
                    cross_brok += 1
                p_in = bp > k and cp <= k
                p_out = bp <= k and cp > k
                d_in = bd > k and cd <= k
                d_out = bd <= k and cd > k
                pref_in += int(p_in)
                pref_out += int(p_out)
                dispref_in += int(d_in)
                dispref_out += int(d_out)
                if p_in or p_out or d_in or d_out:
                    any_lbl_cross += 1
                    q_hit = True
            if q_hit:
                q_with_cross += 1
        out[str(k)] = {
            "straddling_baseline": strad_b,
            "straddling_candidate": strad_c,
            "reversed_touching_top_k": rev_touch,
            "corrected_touching_top_k": corr_touch,
            "broken_touching_top_k": brok_touch,
            "crossed_boundary_corrected": cross_corr,
            "crossed_boundary_broken": cross_brok,
            "preferred_entered_top_k": pref_in,
            "preferred_exited_top_k": pref_out,
            "dispreferred_entered_top_k": dispref_in,
            "dispreferred_exited_top_k": dispref_out,
            "any_label_crossed_k": any_lbl_cross,
            "unique_queries_with_crossing": q_with_cross,
        }
    return out


def _summarize_inversions(records: list[dict[str, Any]]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for bk in INVERSION_BUCKETS:
        total = judged = j_corr = j_brok = unjudged = cand_r1 = 0
        q_any = q_judged = q_unjudged = 0
        for r in records:
            b = r["below_first_inversions_touching_top"][bk]
            total += b["total"]
            judged += b["judged"]
            j_corr += b["judged_corrected"]
            j_brok += b["judged_broken"]
            unjudged += b["unjudged"]
            cand_r1 += b["involves_candidate_rank_1"]
            if b["total"] > 0:
                q_any += 1
            if b["judged"] > 0:
                q_judged += 1
            if b["unjudged"] > 0:
                q_unjudged += 1
        out[bk] = {
            "total_inversions": total,
            "judged_inversions": judged,
            "judged_corrected": j_corr,
            "judged_broken": j_brok,
            "unjudged_inversions": unjudged,
            "judged_share": ev._safe_ratio(judged, total),
            "unjudged_share": ev._safe_ratio(unjudged, total),
            "unique_queries_with_inversions": q_any,
            "unique_queries_with_judged_inversions": q_judged,
            "unique_queries_with_unjudged_inversions": q_unjudged,
            "inversions_involving_candidate_rank_1": cand_r1,
        }
    return out


def _leave_one_out(records: list[dict[str, Any]]) -> dict[str, Any]:
    """Range of paired micro deltas after removing each evaluable query in turn."""
    rows = [r for r in records if r["pairs_below_baseline_rank_1"]]
    pairs = sum(r["pairs_below_baseline_rank_1"] for r in rows)
    net = sum(r["below_first_corrected"] - r["below_first_broken"] for r in rows)
    if len(rows) < 2:
        return {"minimum": None, "maximum": None}

    def omit(row):
        remaining = pairs - row["pairs_below_baseline_rank_1"]
        delta = (net - row["below_first_corrected"] + row["below_first_broken"]) / remaining
        return {"excluded_id": row["id"], "remaining_pairs": remaining, "delta": delta}

    samples = [omit(row) for row in rows]
    return {"minimum": min(samples, key=lambda x: x["delta"]),
            "maximum": max(samples, key=lambda x: x["delta"])}


def _summarize_slice(
    records: list[dict[str, Any]],
    expected_corpus_count: int,
    *,
    bootstrap_resamples: int,
    seed: int,
) -> dict[str, Any]:
    n_rep = len(records)
    n_empty = sum(1 for r in records if r["is_empty"])
    n_non_empty = n_rep - n_empty
    n_changed = sum(1 for r in records if r["order_changed"])

    r1_changed = sum(1 for r in records if r["rank_1_changed"])
    r1_inversions = sum(r["inversions_involving_baseline_rank_1"] for r in records)
    r1_pair_summary = _summarize_pair_group([r["_rank1_pairs"] for r in records])

    pairs_total = sum(r["pairs_total"] for r in records)
    pairs_eval = sum(r["pairs_evaluable"] for r in records)
    pairs_r1 = sum(r["pairs_involving_baseline_rank_1"] for r in records)
    pairs_bf = sum(r["pairs_below_baseline_rank_1"] for r in records)
    pairs_unavail = sum(r["pairs_unavailable"] for r in records)
    pairs_po = sum(r["pairs_preferred_only"] for r in records)
    pairs_do = sum(r["pairs_dispreferred_only"] for r in records)
    pairs_ne = sum(r["pairs_neither_present"] for r in records)

    bf_summary = _summarize_pair_group([r["_below_pairs"] for r in records])
    depth_bands = {
        band: _summarize_pair_group(
            [[p for p in r["_below_pairs"] if p["depth_band"] == band] for r in records]
        )
        for band in DEPTH_BANDS
    }
    bf_summary["depth_bands"] = depth_bands
    # Show sampling strata explicitly. Stable controls can dilute apparent movement.
    types = sorted({p["pair_type"] for r in records for p in r["_below_pairs"]})
    bf_summary["by_pair_type"] = {
        kind: _summarize_pair_group([
            [p for p in r["_below_pairs"] if p["pair_type"] == kind] for r in records
        ]) for kind in types
    }
    bf_summary["leave_one_query_out"] = _leave_one_out(records)
    bf_summary["crossings_at_k"] = _summarize_crossings(records)
    bf_summary["paired_uncertainty"] = _paired_uncertainty_below_first(
        records,
        resamples=bootstrap_resamples,
        seed=seed,
    )

    return {
        "queries": {
            "corpus_queries": expected_corpus_count,
            "replayed_queries": n_rep,
            "missing_from_replay": expected_corpus_count - n_rep,
            "empty_queries": n_empty,
            "non_empty_queries": n_non_empty,
            "order_changed_queries": n_changed,
        },
        "rank_one": {
            "changed_queries": r1_changed,
            "changed_rate": ev._safe_ratio(r1_changed, n_non_empty),
            "inversions_involving_baseline_rank_1": r1_inversions,
            "judged_pairs_involving_baseline_rank_1": r1_pair_summary,
        },
        "pair_accounting": {
            "pairs_total": pairs_total,
            "pairs_evaluable": pairs_eval,
            "pairs_involving_baseline_rank_1": pairs_r1,
            "pairs_below_baseline_rank_1": pairs_bf,
            "pairs_unavailable": pairs_unavail,
            "pairs_preferred_only": pairs_po,
            "pairs_dispreferred_only": pairs_do,
            "pairs_neither_present": pairs_ne,
            "evaluable_share": ev._safe_ratio(pairs_eval, pairs_total),
            "below_first_share_of_evaluable": ev._safe_ratio(pairs_bf, pairs_eval),
            "below_first_share_of_total": ev._safe_ratio(pairs_bf, pairs_total),
        },
        "below_first": bf_summary,
        "below_first_inversions": _summarize_inversions(records),
    }


def analyze_sensitivity(
    corpus: list[ev.CorpusQuery],
    replay_by_id: dict[str, ev.ReplayRow],
    *,
    bootstrap_resamples: int = ev.DEFAULT_BOOTSTRAP_RESAMPLES,
    seed: int = ev.DEFAULT_SEED,
    max_labels: int = ev.DEFAULT_MAX_LABELS,
    allow_partial_replay: bool = False,
) -> dict[str, Any]:
    ordered_corpus = sorted(corpus, key=lambda q: (q.split, q.id))
    status_counts = Counter(q.judgment_status or "unspecified" for q in ordered_corpus)

    records: list[dict[str, Any]] = []
    for q in ordered_corpus:
        row = replay_by_id.get(q.id)
        if row is not None:
            records.append(_analyze_query(q, row))

    splits_out: dict[str, Any] = {}
    for split_offset, split_name in enumerate(("all", "dev", "test")):
        split_corpus = [q for q in ordered_corpus if split_name == "all" or q.split == split_name]
        split_records = [r for r in records if split_name == "all" or r["split"] == split_name]
        expected_by_cat = Counter(q.category for q in split_corpus)

        by_cat: dict[str, Any] = {}
        for cat_idx, cat in enumerate(sorted(expected_by_cat), start=1):
            cat_records = [r for r in split_records if r["category"] == cat]
            by_cat[cat] = _summarize_slice(
                cat_records,
                expected_by_cat[cat],
                bootstrap_resamples=bootstrap_resamples,
                seed=seed + split_offset * 1000 + cat_idx,
            )

        splits_out[split_name] = {
            "summary": _summarize_slice(
                split_records,
                len(split_corpus),
                bootstrap_resamples=bootstrap_resamples,
                seed=seed + split_offset * 1000,
            ),
            "by_category": by_cat,
        }

    provisional_warning = None
    if status_counts.get("provisional_machine_hypothesis", 0) > 0:
        provisional_warning = (
            "Corpus contains provisional machine-authored hypothesis judgments "
            f"({status_counts['provisional_machine_hypothesis']}/{len(ordered_corpus)} queries). "
            "Interpret judged below-first metrics as provisional hypotheses pending independent human review."
        )

    per_query_public = [
        {k: v for k, v in r.items() if not k.startswith("_")}
        for r in records
    ]

    if any(p.pair_type in ("change", "control") for q in corpus for p in q.preferences):
        provisional_warning = ((provisional_warning or "") +
            " This sample includes comparisons selected after replay. "
            "Use it for diagnosis only. It cannot estimate gains on new queries.").strip()

    return {
        "metadata": {
            "seed": seed,
            "bootstrap_resamples": bootstrap_resamples,
            "max_labels": max_labels,
            "allow_partial_replay": allow_partial_replay,
            "normalization": "strip().lower() via evaluate.normalize_label",
            "depth_bands": list(DEPTH_BANDS),
            "cutoffs": list(CUTOFF_KS),
            "judgment_status_counts": dict(sorted(status_counts.items())),
            "provisional_warning": provisional_warning,
        },
        "splits": splits_out,
        "per_query": per_query_public,
    }


def _fmt(val: float | None, digits: int = 4, signed: bool = False) -> str:
    if val is None:
        return "n/a"
    return f"{val:{'+' if signed else ''}.{digits}f}"


def format_markdown_report(report: dict[str, Any]) -> str:
    lines: list[str] = ["# Below-First Concept Ranking Sensitivity Report", ""]
    warn = report["metadata"].get("provisional_warning")
    if warn:
        lines.append(f"> {warn}")
        lines.append("")

    lines.append("BF covers judged comparisons where both labels ranked below the original winner. "
                 "Micro accuracy gives each pair equal weight. Macro accuracy gives each evaluable "
                 "query equal weight. Read corrected and broken counts together.")
    lines.append("")
    lines.append("## Pair accounting and accuracy below first place")
    lines.append("")
    lines.append(
        "| Split | Queries (Empty) | Rank-1 Chg | Pairs Total | Unavail | Eval | Rank-1 Pairs | Below-First | "
        "BF Micro (Base->Cand) | BF Macro (Base->Cand) | Corr/Brok/Unch |"
    )
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for sp in ("all", "dev", "test"):
        s = report["splits"][sp]["summary"]
        q = s["queries"]
        pa = s["pair_accounting"]
        bf = s["below_first"]
        r1 = s["rank_one"]
        lines.append(
            f"| {sp} | {q['replayed_queries']}/{q['corpus_queries']} ({q['empty_queries']}) | "
            f"{r1['changed_queries']} | {pa['pairs_total']} | {pa['pairs_unavailable']} | {pa['pairs_evaluable']} | "
            f"{pa['pairs_involving_baseline_rank_1']} | {pa['pairs_below_baseline_rank_1']} | "
            f"{_fmt(bf['micro_accuracy_baseline'])} -> {_fmt(bf['micro_accuracy_candidate'])} | "
            f"{_fmt(bf['macro_accuracy_baseline'])} -> {_fmt(bf['macro_accuracy_candidate'])} | "
            f"{bf['corrected']}/{bf['broken']}/{bf['unchanged']} |"
        )
    lines.append("")

    for sp in ("all", "dev", "test"):
        s = report["splits"][sp]["summary"]
        bf = s["below_first"]
        inv = s["below_first_inversions"]
        unc = bf.get("paired_uncertainty", {})
        lines.append(f"## Results for `{sp}`")
        lines.append("")
        r1 = s["rank_one"]
        r1p = r1["judged_pairs_involving_baseline_rank_1"]
        lines.append(
            f"- The winner changed on **{r1['changed_queries']}** queries "
            f"({r1['inversions_involving_baseline_rank_1']} inversions involving the original winner). "
            f"Judged pairs involving the original winner = {r1p['pairs']} "
            f"(micro {_fmt(r1p['micro_accuracy_baseline'])} -> {_fmt(r1p['micro_accuracy_candidate'])}, "
            f"corr={r1p['corrected']}, brok={r1p['broken']})."
        )
        if unc:
            mu = unc["below_first_micro_accuracy"]
            ma = unc["below_first_macro_accuracy"]
            lines.append(
                f"- Paired estimates below first place by query give "
                f"micro delta={_fmt(mu['delta'], 4, True)} "
                f"95% CI [{_fmt(mu['ci95_low'], 4, True)}, {_fmt(mu['ci95_high'], 4, True)}] "
                "and "
                f"macro delta={_fmt(ma['delta'], 4, True)} "
                f"95% CI [{_fmt(ma['ci95_low'], 4, True)}, {_fmt(ma['ci95_high'], 4, True)}] "
                f"(query sign test p={_fmt(ma['sign_test_p_two_sided'])})."
            )
        lines.append("")

        influence = bf["leave_one_query_out"]
        if influence["minimum"] is not None:
            lo, hi = influence["minimum"], influence["maximum"]
            lines.append(f"Removing one query at a time gives a micro accuracy change "
                         f"from {_fmt(lo['delta'], 4, True)} to {_fmt(hi['delta'], 4, True)}.")
            lines.append("")

        if bf["by_pair_type"]:
            lines.extend(["### Comparisons below first place by type", "",
                          "| Type | Pairs | Queries | Corrected | Broken | Unchanged |",
                          "|---|---:|---:|---:|---:|---:|"])
            for kind, group in bf["by_pair_type"].items():
                name = kind.replace("|", "\\|").replace("\n", " ")
                lines.append(f"| {name} | {group['pairs']} | {group['n_queries']} | "
                             f"{group['corrected']} | {group['broken']} | {group['unchanged']} |")
            lines.append("")

        lines.append("### Fixed-Baseline Depth Bands (Earlier Baseline Label)")
        lines.append("")
        lines.append("| Band | Pairs | Queries | Micro (Base->Cand) | Macro (Base->Cand) | Corr | Brok | Unch |")
        lines.append("|---|---:|---:|---:|---:|---:|---:|---:|")
        for band in DEPTH_BANDS:
            db = bf["depth_bands"][band]
            lines.append(
                f"| {band} | {db['pairs']} | {db['n_queries']} | "
                f"{_fmt(db['micro_accuracy_baseline'])} -> {_fmt(db['micro_accuracy_candidate'])} | "
                f"{_fmt(db['macro_accuracy_baseline'])} -> {_fmt(db['macro_accuracy_candidate'])} | "
                f"{db['corrected']} | {db['broken']} | {db['unchanged']} |"
            )
        lines.append("")

        lines.append("### Below-First Cutoff Crossings")
        lines.append("")
        lines.append("| Cutoff k | Strad Base | Strad Cand | Rev Touch k (Corr/Brok) | Crossed Boundary (Corr/Brok) | Any Label Crossed | Unique Queries |")
        lines.append("|---:|---:|---:|---:|---:|---:|---:|")
        for k in CUTOFF_KS:
            ck = bf["crossings_at_k"][str(k)]
            lines.append(
                f"| {k} | {ck['straddling_baseline']} | {ck['straddling_candidate']} | "
                f"{ck['reversed_touching_top_k']} ({ck['corrected_touching_top_k']}/{ck['broken_touching_top_k']}) | "
                f"{ck['crossed_boundary_corrected']}/{ck['crossed_boundary_broken']} | "
                f"{ck['any_label_crossed_k']} | {ck['unique_queries_with_crossing']} |"
            )
        lines.append("")

        lines.append("### All Below-First Pair Inversions (Judged vs. Unjudged)")
        lines.append("")
        lines.append("| Scope | Total Inversions | Judged (Corr/Brok) | Unjudged | Judged Share | Unique Queries (All/Judged/Unjudged) | Cand Rank-1 Inv |")
        lines.append("|---|---:|---:|---:|---:|---:|---:|")
        for bk in INVERSION_BUCKETS:
            ib = inv[bk]
            lines.append(
                f"| {bk} | {ib['total_inversions']} | "
                f"{ib['judged_inversions']} ({ib['judged_corrected']}/{ib['judged_broken']}) | "
                f"{ib['unjudged_inversions']} | {_fmt(ib['judged_share'])} | "
                f"{ib['unique_queries_with_inversions']}/{ib['unique_queries_with_judged_inversions']}/{ib['unique_queries_with_unjudged_inversions']} | "
                f"{ib['inversions_involving_candidate_rank_1']} |"
            )
        lines.append("")

        lines.append("### Breakdown by Category")
        lines.append("")
        lines.append("| Category | Q | Eval (R1/BF) | Unavail | BF Micro (Base->Cand) | Corr/Brok | BF Inv@10 (Judged/Unjudged) | R1 Chg |")
        lines.append("|---|---:|---:|---:|---:|---:|---:|---:|")
        for cat, cs in report["splits"][sp]["by_category"].items():
            cpa = cs["pair_accounting"]
            cbf = cs["below_first"]
            ci10 = cs["below_first_inversions"]["top_10"]
            lines.append(
                f"| {cat} | {cs['queries']['replayed_queries']} | "
                f"{cpa['pairs_evaluable']} ({cpa['pairs_involving_baseline_rank_1']}/{cpa['pairs_below_baseline_rank_1']}) | "
                f"{cpa['pairs_unavailable']} | "
                f"{_fmt(cbf['micro_accuracy_baseline'])} -> {_fmt(cbf['micro_accuracy_candidate'])} | "
                f"{cbf['corrected']}/{cbf['broken']} | "
                f"{ci10['total_inversions']} ({ci10['judged_inversions']}/{ci10['unjudged_inversions']}) | "
                f"{cs['rank_one']['changed_queries']} |"
            )
        lines.append("")

    return "\n".join(lines)


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="sensitivity.py",
        description="Offline below-first sensitivity analysis for CEDAR between-label concept ranking.",
    )
    parser.add_argument("--corpus", type=Path, required=True, help="Path to corpus.jsonl")
    parser.add_argument("--replay", type=Path, required=True, help="Path to single replay JSONL")
    parser.add_argument("--out", type=Path, required=True, help="Path to write JSON sensitivity report")
    parser.add_argument("--markdown", type=Path, help="Optional path to write Markdown summary")
    parser.add_argument(
        "--bootstrap",
        type=int,
        default=ev.DEFAULT_BOOTSTRAP_RESAMPLES,
        help=f"Query-clustered paired bootstrap resamples (default: {ev.DEFAULT_BOOTSTRAP_RESAMPLES}; 0 disables)",
    )
    parser.add_argument(
        "--seed",
        type=int,
        default=ev.DEFAULT_SEED,
        help=f"Deterministic RNG seed for paired bootstrap (default: {ev.DEFAULT_SEED})",
    )
    parser.add_argument(
        "--max-labels",
        type=int,
        default=ev.DEFAULT_MAX_LABELS,
        help=f"Max labels allowed per replay list (default: {ev.DEFAULT_MAX_LABELS}; 0 disables)",
    )
    parser.add_argument(
        "--allow-partial-replay",
        action="store_true",
        help="Allow replay missing some corpus queries (tracked explicitly in query counts)",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = _build_parser()
    args = parser.parse_args(argv)
    try:
        if args.bootstrap < 0 or args.max_labels < 0:
            raise ev.ValidationError("bootstrap and max-labels must be nonnegative")
        inputs = (args.corpus, args.replay, Path(__file__), Path(__file__).with_name("SENSITIVITY.md"))
        outputs = [args.out] + ([args.markdown] if args.markdown else [])
        if len({p.resolve() for p in outputs}) != len(outputs):
            raise ev.ValidationError("choose distinct JSON and Markdown report paths")
        for i, path in enumerate(outputs):
            if path.exists() and any(p.exists() and p.samefile(path) for p in (*inputs, *outputs[:i])):
                raise ev.ValidationError("report path would overwrite an input or another output")
        corpus = ev.load_corpus(args.corpus)
        replay = ev.load_replay(
            args.replay,
            {q.id: q for q in corpus},
            split_filter="all",
            max_labels=args.max_labels,
            allow_partial_replay=args.allow_partial_replay,
        )
        report = analyze_sensitivity(
            corpus,
            replay,
            bootstrap_resamples=args.bootstrap,
            seed=args.seed,
            max_labels=args.max_labels,
            allow_partial_replay=args.allow_partial_replay,
        )
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        if args.markdown is not None:
            args.markdown.parent.mkdir(parents=True, exist_ok=True)
            args.markdown.write_text(format_markdown_report(report) + "\n", encoding="utf-8")
        return 0
    except (ev.ValidationError, OSError) as exc:
        print(f"VALIDATION ERROR: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
