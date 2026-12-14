#!/usr/bin/env python3
"""Offline evaluator for CEDAR between-label concept ranking.

Evaluates baseline vs. candidate ordered unique label lists (top-N label groups
reranked over the identical candidate pool) against a biomedical query corpus.

Zero external dependencies: Python 3.11+ standard library only.
No hardcoded paths, no network calls, no database access required at evaluation time.
"""

from __future__ import annotations

import argparse
import csv
import html
import json
import math
import random
import statistics
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Iterable

EXACT_REPLAY_KEYS = frozenset({"id", "query", "baseline", "candidate"})
REQUIRED_CORPUS_KEYS = frozenset({"id", "query", "category", "split"})
VALID_SPLITS = frozenset({"dev", "test"})
DEFAULT_MAX_LABELS = 100
DEFAULT_BOOTSTRAP_RESAMPLES = 2000
DEFAULT_SEED = 20260401
HIT_KS = (1, 3, 5, 10)
INTRUSION_KS = (1, 3, 5, 10)


class ValidationError(ValueError):
    """Raised when corpus or replay inputs violate the strict schema contract."""


def normalize_label(label: str) -> str:
    """Compare labels case-insensitively, trim-only (preserving punctuation/spaces inside)."""
    return label.strip().lower()


def _is_nonempty_str(value: Any) -> bool:
    return type(value) is str and value.strip() != ""


@dataclass(frozen=True)
class PreferencePair:
    preferred: str
    dispreferred: str
    reason: str
    pair_type: str = "unspecified"

    @property
    def preferred_norm(self) -> str:
        return normalize_label(self.preferred)

    @property
    def dispreferred_norm(self) -> str:
        return normalize_label(self.dispreferred)


@dataclass(frozen=True)
class CorpusQuery:
    id: str
    query: str
    category: str
    split: str
    topic_family: str | None = None
    intent_summary: str | None = None
    judgment_status: str | None = None
    judgment_provenance: str | None = None
    exact_first_label: str | None = None
    preferred_labels: tuple[str, ...] = ()
    acceptable_labels: tuple[str, ...] = ()
    undesirable_labels: tuple[str, ...] = ()
    preferences: tuple[PreferencePair, ...] = ()
    notes: str | None = None

    @property
    def exact_first_norm(self) -> str | None:
        return normalize_label(self.exact_first_label) if self.exact_first_label is not None else None

    @property
    def preferred_norms(self) -> frozenset[str]:
        return frozenset(normalize_label(x) for x in self.preferred_labels)

    @property
    def acceptable_norms(self) -> frozenset[str]:
        return frozenset(normalize_label(x) for x in self.acceptable_labels)

    @property
    def relevant_norms(self) -> frozenset[str]:
        return self.preferred_norms | self.acceptable_norms

    @property
    def undesirable_norms(self) -> frozenset[str]:
        return frozenset(normalize_label(x) for x in self.undesirable_labels)


@dataclass(frozen=True)
class ReplayRow:
    id: str
    query: str
    baseline: tuple[str, ...]
    candidate: tuple[str, ...]
    baseline_norms: tuple[str, ...]
    candidate_norms: tuple[str, ...]


def _unique_object(items: list[tuple[str, Any]]) -> dict[str, Any]:
    result = {}
    for key, value in items:
        if key in result:
            raise ValueError(f"duplicate JSON field {key!r}")
        result[key] = value
    return result


def _invalid_number(value: str) -> None:
    raise ValueError(f"invalid JSON number {value}")


def _parse_jsonl_lines(path: Path, label: str) -> list[tuple[int, dict[str, Any]]]:
    if not path.is_file():
        raise ValidationError(f"{label} file not found: {path}")
    try:
        raw = path.read_text(encoding="utf-8")
    except OSError as exc:
        raise ValidationError(f"Unable to read {label} file {path}: {exc}") from exc

    # A Unicode line separator inside a label is data, not a JSONL record boundary.
    lines = raw.removesuffix("\n").split("\n") if raw else []
    if not lines:
        raise ValidationError(f"{label} file is empty: {path}")

    parsed: list[tuple[int, dict[str, Any]]] = []
    for lineno, line in enumerate(lines, start=1):
        if line.strip() == "":
            raise ValidationError(f"{label} {path}:{lineno}: empty line is not allowed in strict JSONL")
        try:
            obj = json.loads(line, object_pairs_hook=_unique_object, parse_constant=_invalid_number)
        except ValueError as exc:
            raise ValidationError(f"{label} {path}:{lineno}: invalid JSON: {exc}") from exc
        if type(obj) is not dict:
            raise ValidationError(f"{label} {path}:{lineno}: expected JSON object, got {type(obj).__name__}")
        parsed.append((lineno, obj))
    return parsed


def _validate_label_list(
    obj: dict[str, Any],
    key: str,
    context: str,
    *,
    required: bool = False,
    max_len: int | None = None,
) -> tuple[str, ...]:
    if key not in obj:
        if required:
            raise ValidationError(f"{context}: missing required field {key!r}")
        return ()
    val = obj[key]
    if type(val) is not list:
        raise ValidationError(f"{context}: field {key!r} must be a list of strings, got {type(val).__name__}")
    if max_len is not None and len(val) > max_len:
        raise ValidationError(f"{context}: field {key!r} has {len(val)} entries, exceeding max {max_len}")
    seen: dict[str, str] = {}
    out: list[str] = []
    for idx, item in enumerate(val):
        if not _is_nonempty_str(item):
            raise ValidationError(f"{context}: field {key!r}[{idx}] must be a non-empty string")
        norm = normalize_label(item)
        if norm in seen:
            raise ValidationError(
                f"{context}: field {key!r} contains duplicate label under case-insensitive trim "
                f"normalization: {item!r} duplicates {seen[norm]!r}"
            )
        seen[norm] = item
        out.append(item)
    return tuple(out)


def _check_preference_dag(pairs: tuple[PreferencePair, ...], context: str) -> None:
    graph: dict[str, set[str]] = defaultdict(set)
    nodes: set[str] = set()
    for p in pairs:
        graph[p.preferred_norm].add(p.dispreferred_norm)
        nodes.add(p.preferred_norm)
        nodes.add(p.dispreferred_norm)

    # 0 = unvisited, 1 = visiting, 2 = done
    state: dict[str, int] = {}

    def dfs(node: str) -> None:
        state[node] = 1
        for nxt in graph.get(node, ()):
            st = state.get(nxt, 0)
            if st == 1:
                raise ValidationError(
                    f"{context}: preference pairs contain a cycle involving {node!r} -> {nxt!r}"
                )
            if st == 0:
                dfs(nxt)
        state[node] = 2

    for node in sorted(nodes):
        if state.get(node, 0) == 0:
            dfs(node)


def load_corpus(path: Path) -> list[CorpusQuery]:
    rows = _parse_jsonl_lines(path, "corpus")
    corpus: list[CorpusQuery] = []
    seen_ids: set[str] = set()

    for lineno, obj in rows:
        ctx = f"corpus {path}:{lineno}"
        missing = sorted(REQUIRED_CORPUS_KEYS - obj.keys())
        if missing:
            raise ValidationError(f"{ctx}: missing required keys {missing}")

        for req_key in ("id", "query", "category", "split"):
            if not _is_nonempty_str(obj[req_key]):
                raise ValidationError(f"{ctx}: required field {req_key!r} must be a non-empty string")

        qid = obj["id"]
        if qid in seen_ids:
            raise ValidationError(f"{ctx}: duplicate query id {qid!r}")
        seen_ids.add(qid)

        split = obj["split"]
        if split not in VALID_SPLITS:
            raise ValidationError(f"{ctx}: split must be one of {sorted(VALID_SPLITS)}, got {split!r}")

        def _opt_str(key: str) -> str | None:
            if key not in obj or obj[key] is None:
                return None
            if not _is_nonempty_str(obj[key]):
                raise ValidationError(f"{ctx}: optional field {key!r} must be a non-empty string or null")
            return obj[key]

        topic_family = _opt_str("topic_family")
        intent_summary = _opt_str("intent_summary")
        judgment_status = _opt_str("judgment_status")
        judgment_provenance = _opt_str("judgment_provenance")
        exact_first = _opt_str("exact_first_label")
        notes = _opt_str("notes")

        preferred = _validate_label_list(obj, "preferred_labels", ctx)
        acceptable = _validate_label_list(obj, "acceptable_labels", ctx)
        undesirable = _validate_label_list(obj, "undesirable_labels", ctx)

        pref_set = {normalize_label(x) for x in preferred}
        acc_set = {normalize_label(x) for x in acceptable}
        und_set = {normalize_label(x) for x in undesirable}

        if pref_set & acc_set:
            raise ValidationError(f"{ctx}: preferred_labels and acceptable_labels overlap: {sorted(pref_set & acc_set)}")
        if pref_set & und_set:
            raise ValidationError(f"{ctx}: preferred_labels and undesirable_labels overlap: {sorted(pref_set & und_set)}")
        if acc_set & und_set:
            raise ValidationError(f"{ctx}: acceptable_labels and undesirable_labels overlap: {sorted(acc_set & und_set)}")

        if exact_first is not None:
            ef_norm = normalize_label(exact_first)
            if ef_norm in und_set:
                raise ValidationError(f"{ctx}: exact_first_label {exact_first!r} cannot also be undesirable")
            if ef_norm in acc_set:
                raise ValidationError(f"{ctx}: exact_first_label {exact_first!r} should be in preferred_labels, not acceptable_labels")
            if preferred and ef_norm not in pref_set:
                raise ValidationError(f"{ctx}: exact_first_label {exact_first!r} must be included in preferred_labels when preferred_labels is set")

        raw_prefs = obj.get("preferences", [])
        if raw_prefs is None:
            raw_prefs = []
        if type(raw_prefs) is not list:
            raise ValidationError(f"{ctx}: field 'preferences' must be a list")

        pairs: list[PreferencePair] = []
        seen_pairs: set[tuple[str, str]] = set()
        for pidx, p in enumerate(raw_prefs):
            pctx = f"{ctx}: preferences[{pidx}]"
            if type(p) is not dict:
                raise ValidationError(f"{pctx}: expected object")
            for k in ("preferred", "dispreferred", "reason"):
                if not _is_nonempty_str(p.get(k)):
                    raise ValidationError(f"{pctx}: field {k!r} must be a non-empty string")
            pair_type = p.get("pair_type", "unspecified")
            if pair_type is None:
                pair_type = "unspecified"
            if not _is_nonempty_str(pair_type):
                raise ValidationError(f"{pctx}: field 'pair_type' must be a non-empty string")

            pair = PreferencePair(
                preferred=p["preferred"],
                dispreferred=p["dispreferred"],
                reason=p["reason"],
                pair_type=pair_type,
            )
            if pair.preferred_norm == pair.dispreferred_norm:
                raise ValidationError(f"{pctx}: preferred and dispreferred normalize to the same label {pair.preferred!r}")
            key = (pair.preferred_norm, pair.dispreferred_norm)
            if key in seen_pairs:
                raise ValidationError(f"{pctx}: duplicate preference pair ({pair.preferred!r} > {pair.dispreferred!r})")
            seen_pairs.add(key)
            if exact_first is not None and pair.dispreferred_norm == normalize_label(exact_first):
                raise ValidationError(
                    f"{pctx}: exact_first_label {exact_first!r} cannot be dispreferred in a preference pair"
                )
            pairs.append(pair)

        pairs_tuple = tuple(pairs)
        _check_preference_dag(pairs_tuple, ctx)

        corpus.append(
            CorpusQuery(
                id=qid,
                query=obj["query"],
                category=obj["category"],
                split=split,
                topic_family=topic_family,
                intent_summary=intent_summary,
                judgment_status=judgment_status,
                judgment_provenance=judgment_provenance,
                exact_first_label=exact_first,
                preferred_labels=preferred,
                acceptable_labels=acceptable,
                undesirable_labels=undesirable,
                preferences=pairs_tuple,
                notes=notes,
            )
        )

    return corpus


def check_corpus_hygiene(corpus: list[CorpusQuery]) -> dict[str, Any]:
    """Check leakage, query uniqueness, split balance, and judgment coverage."""
    issues: list[str] = []
    warnings: list[str] = []

    query_map: dict[str, list[str]] = defaultdict(list)
    split_topics: dict[str, set[str]] = defaultdict(set)
    split_counts = Counter()
    category_split_counts: dict[str, Counter[str]] = defaultdict(Counter)
    status_counts = Counter()
    pair_count = 0
    queries_with_pairs = 0
    queries_with_undesirable = 0
    queries_with_exact_first = 0
    queries_exact_self_only = 0

    for item in corpus:
        split_counts[item.split] += 1
        category_split_counts[item.category][item.split] += 1
        status_counts[item.judgment_status or "unspecified"] += 1
        query_map[normalize_label(item.query)].append(item.id)
        if item.topic_family:
            split_topics[item.split].add(item.topic_family)
        else:
            warnings.append(f"Query {item.id!r} has no topic_family; split leakage cannot be verified automatically.")
        if item.preferences:
            queries_with_pairs += 1
            pair_count += len(item.preferences)
        if item.undesirable_labels:
            queries_with_undesirable += 1
        if item.exact_first_label is not None:
            queries_with_exact_first += 1
        if (
            item.preferred_labels
            and len(item.preferred_labels) == 1
            and normalize_label(item.preferred_labels[0]) == normalize_label(item.query)
            and not item.preferences
            and not item.undesirable_labels
            and not item.acceptable_labels
        ):
            queries_exact_self_only += 1

    duplicate_queries = {q: ids for q, ids in query_map.items() if len(ids) > 1}
    if duplicate_queries:
        issues.append(f"Duplicate normalized queries found: {duplicate_queries}")

    topic_overlap = sorted(split_topics["dev"] & split_topics["test"])
    if topic_overlap:
        issues.append(f"Topic family leakage between dev and test splits: {topic_overlap}")

    if split_counts["dev"] == 0 or split_counts["test"] == 0:
        issues.append(f"Both 'dev' and 'test' splits must be populated; got {dict(split_counts)}")

    if queries_exact_self_only > 0:
        warnings.append(
            f"{queries_exact_self_only} queries have only a trivial exact self-match judgment without pairs or intrusions."
        )

    return {
        "valid_hygiene": len(issues) == 0,
        "issues": issues,
        "warnings": warnings,
        "total_queries": len(corpus),
        "split_counts": dict(sorted(split_counts.items())),
        "dev_topic_families": sorted(split_topics["dev"]),
        "test_topic_families": sorted(split_topics["test"]),
        "topic_family_overlap": topic_overlap,
        "categories": {cat: dict(sorted(cnt.items())) for cat, cnt in sorted(category_split_counts.items())},
        "judgment_status_counts": dict(sorted(status_counts.items())),
        "total_preference_pairs": pair_count,
        "queries_with_preferences": queries_with_pairs,
        "queries_with_undesirable": queries_with_undesirable,
        "queries_with_exact_first": queries_with_exact_first,
        "trivial_exact_self_only_queries": queries_exact_self_only,
    }


def load_replay(
    path: Path,
    corpus_by_id: dict[str, CorpusQuery],
    *,
    split_filter: str = "all",
    max_labels: int = DEFAULT_MAX_LABELS,
    allow_partial_replay: bool = False,
) -> dict[str, ReplayRow]:
    rows = _parse_jsonl_lines(path, "replay")
    replay_by_id: dict[str, ReplayRow] = {}

    for lineno, obj in rows:
        ctx = f"replay {path}:{lineno}"
        keys = frozenset(obj.keys())
        if keys != EXACT_REPLAY_KEYS:
            missing = sorted(EXACT_REPLAY_KEYS - keys)
            extra = sorted(keys - EXACT_REPLAY_KEYS)
            raise ValidationError(
                f"{ctx}: row keys must be EXACTLY {sorted(EXACT_REPLAY_KEYS)} "
                f"(missing={missing}, extra={extra})"
            )

        if not _is_nonempty_str(obj["id"]):
            raise ValidationError(f"{ctx}: 'id' must be a non-empty string")
        if not _is_nonempty_str(obj["query"]):
            raise ValidationError(f"{ctx}: 'query' must be a non-empty string")

        qid = obj["id"]
        if qid in replay_by_id:
            raise ValidationError(f"{ctx}: duplicate replay id {qid!r}")
        if qid not in corpus_by_id:
            raise ValidationError(f"{ctx}: replay id {qid!r} does not exist in corpus")

        cquery = corpus_by_id[qid]
        if obj["query"] != cquery.query:
            raise ValidationError(
                f"{ctx}: query mismatch for id {qid!r}: replay has {obj['query']!r}, corpus has {cquery.query!r}"
            )

        cap = max_labels if max_labels > 0 else None
        baseline = _validate_label_list(obj, "baseline", ctx, required=True, max_len=cap)
        candidate = _validate_label_list(obj, "candidate", ctx, required=True, max_len=cap)

        base_norms = tuple(normalize_label(x) for x in baseline)
        cand_norms = tuple(normalize_label(x) for x in candidate)
        base_set = set(base_norms)
        cand_set = set(cand_norms)

        if base_set != cand_set:
            only_base = sorted(base_set - cand_set)
            only_cand = sorted(cand_set - base_set)
            raise ValidationError(
                f"{ctx}: candidate must contain the exact same normalized label set as baseline "
                f"for id {qid!r} (only_in_baseline={only_base[:5]}, only_in_candidate={only_cand[:5]})"
            )

        replay_by_id[qid] = ReplayRow(
            id=qid,
            query=obj["query"],
            baseline=baseline,
            candidate=candidate,
            baseline_norms=base_norms,
            candidate_norms=cand_norms,
        )

    expected_ids = {
        qid for qid, q in corpus_by_id.items() if split_filter == "all" or q.split == split_filter
    }
    missing_from_replay = sorted(expected_ids - replay_by_id.keys())
    if missing_from_replay and not allow_partial_replay:
        sample = missing_from_replay[:5]
        raise ValidationError(
            f"replay {path}: missing {len(missing_from_replay)} corpus queries for split={split_filter!r} "
            f"(first missing: {sample}). Pass --allow-partial-replay to evaluate a subset explicitly."
        )

    return {qid: row for qid, row in replay_by_id.items() if qid in expected_ids}


def _dcg(gains: list[float], k: int) -> float:
    total = 0.0
    for idx, g in enumerate(gains[:k], start=1):
        if g > 0.0:
            total += (2.0**g - 1.0) / math.log2(idx + 1.0)
    return total


def _score_ranked_list(query: CorpusQuery, ranked_norms: tuple[str, ...]) -> dict[str, Any]:
    rank_of: dict[str, int] = {lbl: idx for idx, lbl in enumerate(ranked_norms, start=1)}
    pool_size = len(ranked_norms)
    pool_set = set(ranked_norms)

    # Exact first
    ef_norm = query.exact_first_norm
    ef_present = ef_norm in rank_of if ef_norm is not None else False
    ef_rank = rank_of.get(ef_norm) if ef_norm is not None else None
    ef_hit1 = 1.0 if ef_rank == 1 else 0.0
    ef_rr = (1.0 / ef_rank) if ef_rank is not None else 0.0

    # Preferred labels
    pref_ranks = sorted(rank_of[p] for p in query.preferred_norms if p in rank_of)
    pref_present_count = len(pref_ranks)
    pref_best_rank = pref_ranks[0] if pref_ranks else None
    pref_rr = (1.0 / pref_best_rank) if pref_best_rank is not None else 0.0
    pref_hits = {k: (1.0 if pref_best_rank is not None and pref_best_rank <= k else 0.0) for k in HIT_KS}

    # Relevant labels (preferred | acceptable)
    rel_ranks = sorted(rank_of[r] for r in query.relevant_norms if r in rank_of)
    rel_present_count = len(rel_ranks)
    rel_best_rank = rel_ranks[0] if rel_ranks else None
    rel_rr = (1.0 / rel_best_rank) if rel_best_rank is not None else 0.0
    rel_hits = {k: (1.0 if rel_best_rank is not None and rel_best_rank <= k else 0.0) for k in HIT_KS}

    # Graded nDCG@5 and nDCG@10 (preferred=2, acceptable=1, unjudged/undesirable=0)
    # Unconditional IDCG uses the full judged pool of the query (missing labels get 0 gain, no false credit).
    # Pool-conditional IDCG uses only judged labels present in the top-100 pool (measures pure reranking).
    ndcg_uncond: dict[int, float | None] = {}
    ndcg_pool: dict[int, float | None] = {}
    if query.relevant_norms:
        gains_actual = [
            2.0 if lbl in query.preferred_norms else (1.0 if lbl in query.acceptable_norms else 0.0)
            for lbl in ranked_norms[:10]
        ]
        ideal_all = sorted(
            [2.0] * len(query.preferred_norms) + [1.0] * len(query.acceptable_norms),
            reverse=True,
        )
        ideal_pool = sorted(
            [2.0] * len(query.preferred_norms & pool_set) + [1.0] * len(query.acceptable_norms & pool_set),
            reverse=True,
        )
        for k in (5, 10):
            dcg_k = _dcg(gains_actual, k)
            idcg_all = _dcg(ideal_all, k)
            ndcg_uncond[k] = (dcg_k / idcg_all) if idcg_all > 0.0 else None
            idcg_p = _dcg(ideal_pool, k)
            ndcg_pool[k] = (dcg_k / idcg_p) if idcg_p > 0.0 else None
    else:
        for k in (5, 10):
            ndcg_uncond[k] = None
            ndcg_pool[k] = None

    # Pairwise preferences
    pair_details = []
    pairs_evaluable = 0
    pairs_wins = 0
    pairs_violations = 0
    pairs_pref_only = 0
    pairs_dispref_only = 0
    pairs_neither = 0
    for pair in query.preferences:
        rp = rank_of.get(pair.preferred_norm)
        rd = rank_of.get(pair.dispreferred_norm)
        if rp is not None and rd is not None:
            pairs_evaluable += 1
            win = rp < rd
            if win:
                pairs_wins += 1
            else:
                pairs_violations += 1
            status = "win" if win else "violation"
        elif rp is not None and rd is None:
            pairs_pref_only += 1
            status = "preferred_only"
        elif rp is None and rd is not None:
            pairs_dispref_only += 1
            status = "dispreferred_only"
        else:
            pairs_neither += 1
            status = "neither_present"
        pair_details.append(
            {
                "preferred": pair.preferred,
                "dispreferred": pair.dispreferred,
                "pair_type": pair.pair_type,
                "reason": pair.reason,
                "preferred_rank": rp,
                "dispreferred_rank": rd,
                "status": status,
            }
        )

    # Undesirable intrusions
    und_ranks = sorted(rank_of[u] for u in query.undesirable_norms if u in rank_of)
    und_present_count = len(und_ranks)
    und_in_top = {k: [lbl for lbl in ranked_norms[:k] if lbl in query.undesirable_norms] for k in INTRUSION_KS}
    und_counts_at = {k: len(und_in_top[k]) for k in INTRUSION_KS}
    und_any_at = {k: (1.0 if und_counts_at[k] > 0 else 0.0) for k in INTRUSION_KS}
    und_above_best_pref: float | None = None
    if pref_best_rank is not None and und_ranks:
        und_above_best_pref = 1.0 if und_ranks[0] < pref_best_rank else 0.0

    return {
        "pool_size": pool_size,
        "is_empty": pool_size == 0,
        "exact_first_judged": ef_norm is not None,
        "exact_first_present": ef_present,
        "exact_first_rank": ef_rank,
        "exact_first_hit_at_1": ef_hit1 if ef_norm is not None else None,
        "exact_first_rr": ef_rr if ef_norm is not None else None,
        "preferred_judged": len(query.preferred_norms) > 0,
        "preferred_total_labels": len(query.preferred_norms),
        "preferred_present_count": pref_present_count,
        "preferred_any_present": pref_present_count > 0,
        "preferred_best_rank": pref_best_rank,
        "preferred_rr": pref_rr if query.preferred_norms else None,
        "preferred_hits": pref_hits if query.preferred_norms else None,
        "relevant_judged": len(query.relevant_norms) > 0,
        "relevant_total_labels": len(query.relevant_norms),
        "relevant_present_count": rel_present_count,
        "relevant_any_present": rel_present_count > 0,
        "relevant_best_rank": rel_best_rank,
        "relevant_rr": rel_rr if query.relevant_norms else None,
        "relevant_hits": rel_hits if query.relevant_norms else None,
        "ndcg_at_5": ndcg_uncond[5],
        "ndcg_at_10": ndcg_uncond[10],
        "ndcg_at_5_pool": ndcg_pool[5],
        "ndcg_at_10_pool": ndcg_pool[10],
        "pairs_total": len(query.preferences),
        "pairs_evaluable": pairs_evaluable,
        "pairs_wins": pairs_wins,
        "pairs_violations": pairs_violations,
        "pairs_preferred_only": pairs_pref_only,
        "pairs_dispreferred_only": pairs_dispref_only,
        "pairs_neither": pairs_neither,
        "pairwise_query_acc": (pairs_wins / pairs_evaluable) if pairs_evaluable > 0 else None,
        "pairwise_query_all_pass": (1.0 if pairs_wins == pairs_evaluable else 0.0) if pairs_evaluable > 0 else None,
        "pair_details": pair_details,
        "undesirable_judged": len(query.undesirable_norms) > 0,
        "undesirable_present_count": und_present_count,
        "undesirable_any_present": und_present_count > 0,
        "undesirable_counts_at": und_counts_at if query.undesirable_norms else None,
        "undesirable_any_at": und_any_at if query.undesirable_norms else None,
        "undesirable_top5_norms": und_in_top[5],
        "undesirable_above_best_preferred": und_above_best_pref,
    }


def _safe_mean(values: list[float]) -> float | None:
    if not values:
        return None
    return sum(values) / len(values)


def _safe_ratio(num: int, den: int) -> float | None:
    if den <= 0:
        return None
    return num / den


def _delta(cand: float | None, base: float | None) -> float | None:
    if cand is None or base is None:
        return None
    return cand - base


def _exact_sign_test_p_value(wins: int, losses: int) -> float | None:
    n = wins + losses
    if n == 0:
        return None
    k = min(wins, losses)
    tail = sum(math.comb(n, i) for i in range(k + 1)) / (2**n)
    return min(1.0, 2.0 * tail)


def _percentile(sorted_vals: list[float], p: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return sorted_vals[0]
    pos = p * (len(sorted_vals) - 1)
    lo = int(math.floor(pos))
    hi = int(math.ceil(pos))
    if lo == hi:
        return sorted_vals[lo]
    frac = pos - lo
    return sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac


def _summarize_side(scored_rows: list[dict[str, Any]], side: str) -> dict[str, Any]:
    items = [r[side] for r in scored_rows]
    n_total = len(items)

    ef_all = [x for x in items if x["exact_first_judged"]]
    ef_pres = [x for x in ef_all if x["exact_first_present"]]

    pref_all = [x for x in items if x["preferred_judged"]]
    pref_pres = [x for x in pref_all if x["preferred_any_present"]]

    rel_all = [x for x in items if x["relevant_judged"]]
    rel_pres = [x for x in rel_all if x["relevant_any_present"]]

    und_all = [x for x in items if x["undesirable_judged"]]
    und_pres = [x for x in und_all if x["undesirable_any_present"]]
    und_vs_pref = [x["undesirable_above_best_preferred"] for x in items if x["undesirable_above_best_preferred"] is not None]

    pairs_total = sum(x["pairs_total"] for x in items)
    pairs_eval = sum(x["pairs_evaluable"] for x in items)
    pairs_wins = sum(x["pairs_wins"] for x in items)
    pairs_viol = sum(x["pairs_violations"] for x in items)
    pairs_query_accs = [x["pairwise_query_acc"] for x in items if x["pairwise_query_acc"] is not None]
    pairs_query_all_pass = [x["pairwise_query_all_pass"] for x in items if x["pairwise_query_all_pass"] is not None]

    ndcg5_all = [x["ndcg_at_5"] for x in items if x["ndcg_at_5"] is not None]
    ndcg10_all = [x["ndcg_at_10"] for x in items if x["ndcg_at_10"] is not None]
    ndcg5_pool = [x["ndcg_at_5_pool"] for x in items if x["ndcg_at_5_pool"] is not None]
    ndcg10_pool = [x["ndcg_at_10_pool"] for x in items if x["ndcg_at_10_pool"] is not None]

    return {
        "n_queries": n_total,
        "exact_first": {
            "n_judged": len(ef_all),
            "n_present": len(ef_pres),
            "hit_at_1": _safe_mean([x["exact_first_hit_at_1"] for x in ef_all]),
            "hit_at_1_present": _safe_mean([x["exact_first_hit_at_1"] for x in ef_pres]),
            "mrr": _safe_mean([x["exact_first_rr"] for x in ef_all]),
            "mrr_present": _safe_mean([x["exact_first_rr"] for x in ef_pres]),
        },
        "preferred": {
            "n_judged": len(pref_all),
            "n_present": len(pref_pres),
            "mrr": _safe_mean([x["preferred_rr"] for x in pref_all]),
            "mrr_present": _safe_mean([x["preferred_rr"] for x in pref_pres]),
            **{f"hit_at_{k}": _safe_mean([x["preferred_hits"][k] for x in pref_all]) for k in HIT_KS},
            **{f"hit_at_{k}_present": _safe_mean([x["preferred_hits"][k] for x in pref_pres]) for k in HIT_KS},
        },
        "relevant": {
            "n_judged": len(rel_all),
            "n_present": len(rel_pres),
            "mrr": _safe_mean([x["relevant_rr"] for x in rel_all]),
            "mrr_present": _safe_mean([x["relevant_rr"] for x in rel_pres]),
            **{f"hit_at_{k}": _safe_mean([x["relevant_hits"][k] for x in rel_all]) for k in HIT_KS},
            **{f"hit_at_{k}_present": _safe_mean([x["relevant_hits"][k] for x in rel_pres]) for k in HIT_KS},
            "ndcg_at_5": _safe_mean(ndcg5_all),
            "ndcg_at_10": _safe_mean(ndcg10_all),
            "ndcg_at_5_pool": _safe_mean(ndcg5_pool),
            "ndcg_at_10_pool": _safe_mean(ndcg10_pool),
        },
        "pairwise": {
            "pairs_total": pairs_total,
            "pairs_evaluable": pairs_eval,
            "pairs_wins": pairs_wins,
            "pairs_violations": pairs_viol,
            "accuracy_micro": _safe_ratio(pairs_wins, pairs_eval),
            "accuracy_unconditional": _safe_ratio(pairs_wins, pairs_total),
            "n_queries_with_evaluable_pairs": len(pairs_query_accs),
            "accuracy_macro": _safe_mean(pairs_query_accs),
            "query_all_pass_rate": _safe_mean(pairs_query_all_pass),
        },
        "intrusions": {
            "n_judged": len(und_all),
            "n_present": len(und_pres),
            **{f"rate_at_{k}": _safe_mean([x["undesirable_any_at"][k] for x in und_all]) for k in INTRUSION_KS},
            **{f"rate_at_{k}_present": _safe_mean([x["undesirable_any_at"][k] for x in und_pres]) for k in INTRUSION_KS},
            **{f"mean_count_at_{k}": _safe_mean([x["undesirable_counts_at"][k] for x in und_all]) for k in (5, 10)},
            **{f"mean_count_at_{k}_present": _safe_mean([x["undesirable_counts_at"][k] for x in und_pres]) for k in (5, 10)},
            "n_evaluable_above_preferred": len(und_vs_pref),
            "above_best_preferred_rate": _safe_mean(und_vs_pref),
        },
    }


def _summarize_coverage(scored_rows: list[dict[str, Any]], expected_corpus_count: int) -> dict[str, Any]:
    # Coverage is identical for baseline and candidate (validated same label set), so read from baseline.
    items = [r["baseline"] for r in scored_rows]
    n_eval = len(items)
    pool_sizes = [x["pool_size"] for x in items]
    n_empty = sum(1 for x in items if x["is_empty"])

    ef_judged = sum(1 for x in items if x["exact_first_judged"])
    ef_present = sum(1 for x in items if x["exact_first_judged"] and x["exact_first_present"])

    pref_judged = sum(1 for x in items if x["preferred_judged"])
    pref_any_present = sum(1 for x in items if x["preferred_judged"] and x["preferred_any_present"])
    pref_labels_total = sum(x["preferred_total_labels"] for x in items)
    pref_labels_present = sum(x["preferred_present_count"] for x in items)

    rel_judged = sum(1 for x in items if x["relevant_judged"])
    rel_any_present = sum(1 for x in items if x["relevant_judged"] and x["relevant_any_present"])

    pairs_total = sum(x["pairs_total"] for x in items)
    pairs_both = sum(x["pairs_evaluable"] for x in items)
    pairs_pref_only = sum(x["pairs_preferred_only"] for x in items)
    pairs_dispref_only = sum(x["pairs_dispreferred_only"] for x in items)
    pairs_neither = sum(x["pairs_neither"] for x in items)

    und_judged = sum(1 for x in items if x["undesirable_judged"])
    und_present = sum(1 for x in items if x["undesirable_judged"] and x["undesirable_any_present"])

    n_reordered = sum(1 for r in scored_rows if r["order_changed"])

    return {
        "corpus_queries_in_slice": expected_corpus_count,
        "replayed_queries": n_eval,
        "missing_from_replay": expected_corpus_count - n_eval,
        "non_empty_queries": n_eval - n_empty,
        "empty_queries": n_empty,
        "non_empty_rate": _safe_ratio(n_eval - n_empty, n_eval),
        "queries_with_order_change": n_reordered,
        "order_change_rate": _safe_ratio(n_reordered, n_eval),
        "mean_pool_size": _safe_mean([float(s) for s in pool_sizes]),
        "median_pool_size": statistics.median(pool_sizes) if pool_sizes else None,
        "exact_first_judged": ef_judged,
        "exact_first_present": ef_present,
        "exact_first_pool_coverage": _safe_ratio(ef_present, ef_judged),
        "preferred_judged": pref_judged,
        "preferred_any_present": pref_any_present,
        "preferred_query_pool_coverage": _safe_ratio(pref_any_present, pref_judged),
        "preferred_label_pool_recall": _safe_ratio(pref_labels_present, pref_labels_total),
        "relevant_judged": rel_judged,
        "relevant_any_present": rel_any_present,
        "relevant_query_pool_coverage": _safe_ratio(rel_any_present, rel_judged),
        "pairs_total": pairs_total,
        "pairs_both_present": pairs_both,
        "pairs_preferred_only": pairs_pref_only,
        "pairs_dispreferred_only": pairs_dispref_only,
        "pairs_neither_present": pairs_neither,
        "pairs_evaluable_coverage": _safe_ratio(pairs_both, pairs_total),
        "undesirable_judged": und_judged,
        "undesirable_any_present": und_present,
        "undesirable_pool_presence_rate": _safe_ratio(und_present, und_judged),
    }


def _diff_summary(base: dict[str, Any], cand: dict[str, Any]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for section in ("exact_first", "preferred", "relevant", "pairwise", "intrusions"):
        out[section] = {}
        for k, v_cand in cand[section].items():
            if k.startswith("n_") or k.endswith("_total") or k.endswith("_evaluable"):
                continue
            v_base = base[section][k]
            if isinstance(v_cand, (int, float)) and isinstance(v_base, (int, float)):
                out[section][k] = v_cand - v_base
            else:
                out[section][k] = None
    return out


def _paired_uncertainty(
    scored_rows: list[dict[str, Any]],
    *,
    resamples: int,
    seed: int,
) -> dict[str, Any]:
    if not scored_rows or resamples <= 0:
        return {}

    # Define metric extractors: (name, higher_is_better, extractor_fn(row, side) -> float | None)
    # Plus special micro-pairwise handling (ratio of sums).
    scalar_specs: list[tuple[str, bool, Any]] = [
        ("exact_first_hit_at_1", True, lambda r, s: r[s]["exact_first_hit_at_1"]),
        ("preferred_mrr", True, lambda r, s: r[s]["preferred_rr"]),
        ("preferred_mrr_present", True, lambda r, s: r[s]["preferred_rr"] if r[s]["preferred_any_present"] else None),
        ("preferred_hit_at_1", True, lambda r, s: r[s]["preferred_hits"][1] if r[s]["preferred_hits"] else None),
        ("preferred_hit_at_3", True, lambda r, s: r[s]["preferred_hits"][3] if r[s]["preferred_hits"] else None),
        ("preferred_hit_at_5", True, lambda r, s: r[s]["preferred_hits"][5] if r[s]["preferred_hits"] else None),
        ("ndcg_at_10", True, lambda r, s: r[s]["ndcg_at_10"]),
        ("ndcg_at_10_pool", True, lambda r, s: r[s]["ndcg_at_10_pool"]),
        ("pairwise_accuracy_macro", True, lambda r, s: r[s]["pairwise_query_acc"]),
        ("intrusion_rate_at_3", False, lambda r, s: r[s]["undesirable_any_at"][3] if r[s]["undesirable_any_at"] else None),
        ("intrusion_rate_at_5", False, lambda r, s: r[s]["undesirable_any_at"][5] if r[s]["undesirable_any_at"] else None),
        ("intrusion_above_best_preferred", False, lambda r, s: r[s]["undesirable_above_best_preferred"]),
    ]

    results: dict[str, Any] = {}
    rng = random.Random(seed)
    n = len(scored_rows)

    # Pre-generate paired bootstrap index matrices so all metrics share the exact same query resamples.
    sample_indices = [[rng.randrange(n) for _ in range(n)] for _ in range(resamples)]

    for name, higher_is_better, fn in scalar_specs:
        deltas: list[float | None] = []
        valid_deltas: list[float] = []
        improved = 0
        regressed = 0
        tied = 0
        for row in scored_rows:
            vb = fn(row, "baseline")
            vc = fn(row, "candidate")
            if vb is None or vc is None:
                deltas.append(None)
            else:
                d = vc - vb
                deltas.append(d)
                valid_deltas.append(d)
                if abs(d) < 1e-12:
                    tied += 1
                elif (d > 0 and higher_is_better) or (d < 0 and not higher_is_better):
                    improved += 1
                else:
                    regressed += 1
        if not valid_deltas:
            results[name] = {
                "n_evaluable_queries": 0,
                "delta": None,
                "ci95_low": None,
                "ci95_high": None,
                "sign_test_p_two_sided": None,
                "improved_queries": 0,
                "regressed_queries": 0,
                "tied_queries": 0,
                "higher_is_better": higher_is_better,
            }
            continue

        obs_delta = sum(valid_deltas) / len(valid_deltas)
        boot_vals: list[float] = []
        for idxs in sample_indices:
            tot = 0.0
            cnt = 0
            for idx in idxs:
                d = deltas[idx]
                if d is not None:
                    tot += d
                    cnt += 1
            if cnt > 0:
                boot_vals.append(tot / cnt)
        boot_vals.sort()
        results[name] = {
            "n_evaluable_queries": len(valid_deltas),
            "delta": obs_delta,
            "ci95_low": _percentile(boot_vals, 0.025) if boot_vals else None,
            "ci95_high": _percentile(boot_vals, 0.975) if boot_vals else None,
            "sign_test_p_two_sided": _exact_sign_test_p_value(improved, regressed),
            "improved_queries": improved,
            "regressed_queries": regressed,
            "tied_queries": tied,
            "higher_is_better": higher_is_better,
        }

    # Micro pairwise accuracy via query-clustered paired bootstrap
    eval_pairs_per_q = [r["baseline"]["pairs_evaluable"] for r in scored_rows]
    win_diff_per_q = [r["candidate"]["pairs_wins"] - r["baseline"]["pairs_wins"] for r in scored_rows]
    total_eval_pairs = sum(eval_pairs_per_q)
    if total_eval_pairs > 0:
        obs_micro = sum(win_diff_per_q) / total_eval_pairs
        boot_micro: list[float] = []
        for idxs in sample_indices:
            num = 0
            den = 0
            for idx in idxs:
                den += eval_pairs_per_q[idx]
                num += win_diff_per_q[idx]
            if den > 0:
                boot_micro.append(num / den)
        boot_micro.sort()
        q_imp = sum(1 for d, e in zip(win_diff_per_q, eval_pairs_per_q) if e > 0 and d > 0)
        q_reg = sum(1 for d, e in zip(win_diff_per_q, eval_pairs_per_q) if e > 0 and d < 0)
        q_tie = sum(1 for d, e in zip(win_diff_per_q, eval_pairs_per_q) if e > 0 and d == 0)
        results["pairwise_accuracy_micro"] = {
            "n_evaluable_queries": q_imp + q_reg + q_tie,
            "n_evaluable_pairs": total_eval_pairs,
            "delta": obs_micro,
            "ci95_low": _percentile(boot_micro, 0.025) if boot_micro else None,
            "ci95_high": _percentile(boot_micro, 0.975) if boot_micro else None,
            "sign_test_p_two_sided": _exact_sign_test_p_value(q_imp, q_reg),
            "improved_queries": q_imp,
            "regressed_queries": q_reg,
            "tied_queries": q_tie,
            "higher_is_better": True,
        }
    else:
        results["pairwise_accuracy_micro"] = {
            "n_evaluable_queries": 0,
            "n_evaluable_pairs": 0,
            "delta": None,
            "ci95_low": None,
            "ci95_high": None,
            "sign_test_p_two_sided": None,
            "improved_queries": 0,
            "regressed_queries": 0,
            "tied_queries": 0,
            "higher_is_better": True,
        }

    return results


def _summarize_pair_types(scored_rows: list[dict[str, Any]]) -> dict[str, Any]:
    buckets: dict[str, dict[str, int]] = defaultdict(
        lambda: {
            "pairs_total": 0,
            "pairs_evaluable": 0,
            "baseline_wins": 0,
            "candidate_wins": 0,
            "fixed": 0,
            "broken": 0,
        }
    )
    for r in scored_rows:
        for bp, cp in zip(r["baseline"]["pair_details"], r["candidate"]["pair_details"]):
            pt = bp["pair_type"]
            b = buckets[pt]
            b["pairs_total"] += 1
            if bp["status"] in ("win", "violation"):
                b["pairs_evaluable"] += 1
                if bp["status"] == "win":
                    b["baseline_wins"] += 1
                if cp["status"] == "win":
                    b["candidate_wins"] += 1
                if bp["status"] == "violation" and cp["status"] == "win":
                    b["fixed"] += 1
                elif bp["status"] == "win" and cp["status"] == "violation":
                    b["broken"] += 1

    out: dict[str, Any] = {}
    for pt, b in sorted(buckets.items()):
        base_acc = _safe_ratio(b["baseline_wins"], b["pairs_evaluable"])
        cand_acc = _safe_ratio(b["candidate_wins"], b["pairs_evaluable"])
        out[pt] = {
            **b,
            "coverage": _safe_ratio(b["pairs_evaluable"], b["pairs_total"]),
            "baseline_accuracy": base_acc,
            "candidate_accuracy": cand_acc,
            "delta_accuracy": _delta(cand_acc, base_acc),
        }
    return out


def _classify_query_delta(query: CorpusQuery, base: dict[str, Any], cand: dict[str, Any]) -> dict[str, Any]:
    improvements: list[str] = []
    regressions: list[str] = []

    # 1. Exact first rank
    if base["exact_first_judged"] and base["exact_first_present"]:
        rb, rc = base["exact_first_rank"], cand["exact_first_rank"]
        if rc < rb:
            improvements.append(f"exact_first rank {rb}->{rc}")
        elif rc > rb:
            regressions.append(f"exact_first rank {rb}->{rc}")

    # 2. Best preferred rank
    if base["preferred_judged"] and base["preferred_any_present"]:
        rb, rc = base["preferred_best_rank"], cand["preferred_best_rank"]
        if rc < rb:
            improvements.append(f"preferred_best rank {rb}->{rc}")
        elif rc > rb:
            regressions.append(f"preferred_best rank {rb}->{rc}")

    # 3. Pairwise fixes / breaks
    pairs_fixed = []
    pairs_broken = []
    for bp, cp in zip(base["pair_details"], cand["pair_details"]):
        if bp["status"] == "violation" and cp["status"] == "win":
            pairs_fixed.append(f"{bp['preferred']} > {bp['dispreferred']} ({bp['pair_type']})")
        elif bp["status"] == "win" and cp["status"] == "violation":
            pairs_broken.append(f"{bp['preferred']} > {bp['dispreferred']} ({bp['pair_type']})")
    if pairs_fixed:
        improvements.append(f"fixed {len(pairs_fixed)} pair(s)")
    if pairs_broken:
        regressions.append(f"broke {len(pairs_broken)} pair(s)")

    # 4. Top-3 and Top-5 intrusions
    intrusions_added: list[str] = []
    intrusions_removed: list[str] = []
    if base["undesirable_judged"]:
        b5 = set(base["undesirable_top5_norms"])
        c5 = set(cand["undesirable_top5_norms"])
        intrusions_added = sorted(c5 - b5)
        intrusions_removed = sorted(b5 - c5)
        cb3 = base["undesirable_counts_at"][3]
        cc3 = cand["undesirable_counts_at"][3]
        if cc3 < cb3:
            improvements.append(f"intrusions@3 {cb3}->{cc3}")
        elif cc3 > cb3:
            regressions.append(f"intrusions@3 {cb3}->{cc3}")
        cb5 = base["undesirable_counts_at"][5]
        cc5 = cand["undesirable_counts_at"][5]
        if cc5 < cb5:
            improvements.append(f"intrusions@5 {cb5}->{cc5}")
        elif cc5 > cb5:
            regressions.append(f"intrusions@5 {cb5}->{cc5}")

    # 5. nDCG@10 tie-breaker if no sharper signal fired
    ndcg_delta = _delta(cand["ndcg_at_10"], base["ndcg_at_10"])
    if not improvements and not regressions and ndcg_delta is not None:
        if ndcg_delta > 1e-6:
            improvements.append(f"ndcg@10 +{ndcg_delta:.4f}")
        elif ndcg_delta < -1e-6:
            regressions.append(f"ndcg@10 {ndcg_delta:.4f}")

    if improvements and regressions:
        outcome = "mixed"
    elif improvements:
        outcome = "improved"
    elif regressions:
        outcome = "regressed"
    else:
        outcome = "unchanged"

    # Scalar severity/gain score for sorting regressions & improvements
    impact = 0.0
    if ndcg_delta is not None:
        impact += ndcg_delta
    rr_delta = _delta(cand["preferred_rr"], base["preferred_rr"])
    if rr_delta is not None:
        impact += rr_delta
    if base["pairs_evaluable"] > 0:
        impact += (cand["pairs_wins"] - base["pairs_wins"]) / base["pairs_evaluable"]
    if base["undesirable_judged"]:
        impact -= 0.25 * (cand["undesirable_counts_at"][5] - base["undesirable_counts_at"][5])

    return {
        "id": query.id,
        "query": query.query,
        "split": query.split,
        "category": query.category,
        "topic_family": query.topic_family,
        "pool_size": base["pool_size"],
        "outcome": outcome,
        "impact_score": round(impact, 6),
        "improvements": improvements,
        "regressions": regressions,
        "exact_first_rank_baseline": base["exact_first_rank"],
        "exact_first_rank_candidate": cand["exact_first_rank"],
        "preferred_best_rank_baseline": base["preferred_best_rank"],
        "preferred_best_rank_candidate": cand["preferred_best_rank"],
        "preferred_rr_delta": rr_delta,
        "ndcg_at_10_baseline": base["ndcg_at_10"],
        "ndcg_at_10_candidate": cand["ndcg_at_10"],
        "ndcg_at_10_delta": ndcg_delta,
        "pairs_evaluable": base["pairs_evaluable"],
        "pairs_total": base["pairs_total"],
        "pairs_wins_baseline": base["pairs_wins"],
        "pairs_wins_candidate": cand["pairs_wins"],
        "pairs_fixed": pairs_fixed,
        "pairs_broken": pairs_broken,
        "intrusions_at_5_baseline": base["undesirable_counts_at"][5] if base["undesirable_counts_at"] else None,
        "intrusions_at_5_candidate": cand["undesirable_counts_at"][5] if cand["undesirable_counts_at"] else None,
        "intrusions_added_at_5": intrusions_added,
        "intrusions_removed_at_5": intrusions_removed,
    }


def _evaluate_slice(
    scored_rows: list[dict[str, Any]],
    expected_corpus_count: int,
    *,
    bootstrap_resamples: int,
    seed: int,
    include_uncertainty: bool = True,
) -> dict[str, Any]:
    coverage = _summarize_coverage(scored_rows, expected_corpus_count)
    baseline = _summarize_side(scored_rows, "baseline")
    candidate = _summarize_side(scored_rows, "candidate")
    delta = _diff_summary(baseline, candidate)
    out = {
        "coverage": coverage,
        "baseline": baseline,
        "candidate": candidate,
        "delta": delta,
    }
    if include_uncertainty:
        out["paired_uncertainty"] = _paired_uncertainty(
            scored_rows,
            resamples=bootstrap_resamples,
            seed=seed,
        )
    return out


def evaluate_replay(
    corpus: list[CorpusQuery],
    replay_by_id: dict[str, ReplayRow],
    *,
    split_filter: str = "all",
    bootstrap_resamples: int = DEFAULT_BOOTSTRAP_RESAMPLES,
    seed: int = DEFAULT_SEED,
) -> dict[str, Any]:
    filtered_corpus = [q for q in corpus if split_filter == "all" or q.split == split_filter]
    expected_by_split = Counter(q.split for q in filtered_corpus)
    expected_by_cat = Counter(q.category for q in filtered_corpus)
    expected_by_split_cat = Counter((q.split, q.category) for q in filtered_corpus)

    scored_rows: list[dict[str, Any]] = []
    per_query_deltas: list[dict[str, Any]] = []
    status_counts = Counter()

    for q in filtered_corpus:
        status_counts[q.judgment_status or "unspecified"] += 1
        row = replay_by_id.get(q.id)
        if row is None:
            continue
        base_score = _score_ranked_list(q, row.baseline_norms)
        cand_score = _score_ranked_list(q, row.candidate_norms)
        order_changed = row.baseline_norms != row.candidate_norms
        scored_rows.append(
            {
                "query_obj": q,
                "order_changed": order_changed,
                "baseline": base_score,
                "candidate": cand_score,
            }
        )
        per_query_deltas.append(_classify_query_delta(q, base_score, cand_score))

    overall = _evaluate_slice(
        scored_rows,
        len(filtered_corpus),
        bootstrap_resamples=bootstrap_resamples,
        seed=seed,
        include_uncertainty=True,
    )

    by_split: dict[str, Any] = {}
    for split_name in sorted(expected_by_split):
        subset = [r for r in scored_rows if r["query_obj"].split == split_name]
        by_split[split_name] = _evaluate_slice(
            subset,
            expected_by_split[split_name],
            bootstrap_resamples=bootstrap_resamples,
            seed=seed + (1 if split_name == "dev" else 2),
            include_uncertainty=True,
        )

    by_category: dict[str, Any] = {}
    for cat in sorted(expected_by_cat):
        subset = [r for r in scored_rows if r["query_obj"].category == cat]
        by_category[cat] = _evaluate_slice(
            subset,
            expected_by_cat[cat],
            bootstrap_resamples=0,
            seed=seed,
            include_uncertainty=False,
        )

    by_split_and_category: dict[str, Any] = {}
    for split_name, cat in sorted(expected_by_split_cat):
        subset = [
            r for r in scored_rows if r["query_obj"].split == split_name and r["query_obj"].category == cat
        ]
        by_split_and_category[f"{split_name}/{cat}"] = _evaluate_slice(
            subset,
            expected_by_split_cat[(split_name, cat)],
            bootstrap_resamples=0,
            seed=seed,
            include_uncertainty=False,
        )

    regressions = sorted(
        [d for d in per_query_deltas if d["outcome"] == "regressed"],
        key=lambda x: (x["impact_score"], x["id"]),
    )
    mixed = sorted(
        [d for d in per_query_deltas if d["outcome"] == "mixed"],
        key=lambda x: (x["impact_score"], x["id"]),
    )
    improvements = sorted(
        [d for d in per_query_deltas if d["outcome"] == "improved"],
        key=lambda x: (-x["impact_score"], x["id"]),
    )
    unchanged_count = sum(1 for d in per_query_deltas if d["outcome"] == "unchanged")

    provisional_warning = None
    if status_counts.get("provisional_machine_hypothesis", 0) > 0:
        provisional_warning = (
            "Corpus contains provisional machine-authored hypothesis judgments "
            f"({status_counts['provisional_machine_hypothesis']}/{len(filtered_corpus)} queries). "
            "Treat results as diagnostic hypotheses pending independent human review, NOT expert gold."
        )

    return {
        "metadata": {
            "split_filter": split_filter,
            "seed": seed,
            "bootstrap_resamples": bootstrap_resamples,
            "normalization": "strip().lower() (case-insensitive, trim-only)",
            "judgment_status_counts": dict(sorted(status_counts.items())),
            "provisional_warning": provisional_warning,
        },
        "overall": overall,
        "by_split": by_split,
        "by_category": by_category,
        "by_split_and_category": by_split_and_category,
        "by_pair_type": _summarize_pair_types(scored_rows),
        "outcome_counts": {
            "improved": len(improvements),
            "regressed": len(regressions),
            "mixed": len(mixed),
            "unchanged": unchanged_count,
        },
        "regressions": regressions,
        "mixed": mixed,
        "improvements": improvements,
        "per_query": per_query_deltas,
    }


def _fmt_num(val: float | None, digits: int = 4, signed: bool = False) -> str:
    if val is None:
        return "n/a"
    fmt = f"{{:{'+' if signed else ''}.{digits}f}}"
    return fmt.format(val)


def format_markdown_report(report: dict[str, Any], *, max_examples: int = 20) -> str:
    lines: list[str] = []
    meta = report["metadata"]
    lines.append("# CEDAR Between-Label Concept Ranking Evaluation")
    lines.append("")
    if meta.get("provisional_warning"):
        lines.append(f"> **Notice:** {meta['provisional_warning']}")
        lines.append("")

    ov = report["overall"]
    cov = ov["coverage"]
    lines.append("## Coverage & Pool Summary (Separated from Ranking Errors)")
    lines.append("")
    lines.append(
        f"- Replayed queries: **{cov['replayed_queries']}/{cov['corpus_queries_in_slice']}** "
        f"(non-empty: {cov['non_empty_queries']}, empty: {cov['empty_queries']}, "
        f"reordered: {cov['queries_with_order_change']})"
    )
    lines.append(
        f"- Pool size: mean {_fmt_num(cov['mean_pool_size'], 1)}, median {_fmt_num(cov['median_pool_size'], 1)}"
    )
    lines.append(
        f"- Exact-first pool coverage: {cov['exact_first_present']}/{cov['exact_first_judged']} "
        f"({_fmt_num(cov['exact_first_pool_coverage'])})"
    )
    lines.append(
        f"- Preferred-target pool coverage: {cov['preferred_any_present']}/{cov['preferred_judged']} "
        f"({_fmt_num(cov['preferred_query_pool_coverage'])})"
    )
    lines.append(
        f"- Evaluable preference pairs (both labels present): {cov['pairs_both_present']}/{cov['pairs_total']} "
        f"({_fmt_num(cov['pairs_evaluable_coverage'])}); "
        f"preferred-only={cov['pairs_preferred_only']}, dispreferred-only={cov['pairs_dispreferred_only']}, "
        f"neither={cov['pairs_neither_present']}"
    )
    lines.append(
        f"- Undesirable label pool presence: {cov['undesirable_any_present']}/{cov['undesirable_judged']} "
        f"({_fmt_num(cov['undesirable_pool_presence_rate'])})"
    )
    lines.append("")

    def _add_slice_table(title: str, sl: dict[str, Any]) -> None:
        b, c, d = sl["baseline"], sl["candidate"], sl["delta"]
        u = sl.get("paired_uncertainty", {})
        lines.append(f"## {title}")
        lines.append("")
        lines.append("| Metric | Baseline | Candidate | Delta | 95% Paired Bootstrap CI | Sign p |")
        lines.append("|---|---:|---:|---:|---:|---:|")
        rows = [
            ("Exact-first Hit@1 (all)", b["exact_first"]["hit_at_1"], c["exact_first"]["hit_at_1"], d["exact_first"]["hit_at_1"], u.get("exact_first_hit_at_1")),
            ("Exact-first Hit@1 (present)", b["exact_first"]["hit_at_1_present"], c["exact_first"]["hit_at_1_present"], d["exact_first"]["hit_at_1_present"], None),
            ("Preferred MRR (all)", b["preferred"]["mrr"], c["preferred"]["mrr"], d["preferred"]["mrr"], u.get("preferred_mrr")),
            ("Preferred MRR (present)", b["preferred"]["mrr_present"], c["preferred"]["mrr_present"], d["preferred"]["mrr_present"], u.get("preferred_mrr_present")),
            ("Preferred Hit@1 (all)", b["preferred"]["hit_at_1"], c["preferred"]["hit_at_1"], d["preferred"]["hit_at_1"], u.get("preferred_hit_at_1")),
            ("Preferred Hit@3 (all)", b["preferred"]["hit_at_3"], c["preferred"]["hit_at_3"], d["preferred"]["hit_at_3"], u.get("preferred_hit_at_3")),
            ("Preferred Hit@5 (all)", b["preferred"]["hit_at_5"], c["preferred"]["hit_at_5"], d["preferred"]["hit_at_5"], u.get("preferred_hit_at_5")),
            ("Preferred Hit@10 (all)", b["preferred"]["hit_at_10"], c["preferred"]["hit_at_10"], d["preferred"]["hit_at_10"], None),
            ("Relevant nDCG@10 (all)", b["relevant"]["ndcg_at_10"], c["relevant"]["ndcg_at_10"], d["relevant"]["ndcg_at_10"], u.get("ndcg_at_10")),
            ("Relevant nDCG@10 (pool)", b["relevant"]["ndcg_at_10_pool"], c["relevant"]["ndcg_at_10_pool"], d["relevant"]["ndcg_at_10_pool"], u.get("ndcg_at_10_pool")),
            ("Pairwise Acc Micro (evaluable)", b["pairwise"]["accuracy_micro"], c["pairwise"]["accuracy_micro"], d["pairwise"]["accuracy_micro"], u.get("pairwise_accuracy_micro")),
            ("Pairwise Acc Macro (evaluable)", b["pairwise"]["accuracy_macro"], c["pairwise"]["accuracy_macro"], d["pairwise"]["accuracy_macro"], u.get("pairwise_accuracy_macro")),
            ("Pairwise Query All-Pass", b["pairwise"]["query_all_pass_rate"], c["pairwise"]["query_all_pass_rate"], d["pairwise"]["query_all_pass_rate"], None),
            ("Intrusion Rate@3 (lower=better)", b["intrusions"]["rate_at_3"], c["intrusions"]["rate_at_3"], d["intrusions"]["rate_at_3"], u.get("intrusion_rate_at_3")),
            ("Intrusion Rate@3 (present)", b["intrusions"]["rate_at_3_present"], c["intrusions"]["rate_at_3_present"], d["intrusions"]["rate_at_3_present"], None),
            ("Intrusion Rate@5 (lower=better)", b["intrusions"]["rate_at_5"], c["intrusions"]["rate_at_5"], d["intrusions"]["rate_at_5"], u.get("intrusion_rate_at_5")),
            ("Intrusion Rate@5 (present)", b["intrusions"]["rate_at_5_present"], c["intrusions"]["rate_at_5_present"], d["intrusions"]["rate_at_5_present"], None),
            ("Intrusion Above Preferred", b["intrusions"]["above_best_preferred_rate"], c["intrusions"]["above_best_preferred_rate"], d["intrusions"]["above_best_preferred_rate"], u.get("intrusion_above_best_preferred")),
        ]
        for label, vb, vc, vd, unc in rows:
            if unc and unc.get("ci95_low") is not None:
                ci_str = f"[{_fmt_num(unc['ci95_low'], 4, True)}, {_fmt_num(unc['ci95_high'], 4, True)}]"
                p_str = _fmt_num(unc.get("sign_test_p_two_sided"), 4)
            else:
                ci_str = "-"
                p_str = "-"
            lines.append(
                f"| {label} | {_fmt_num(vb)} | {_fmt_num(vc)} | {_fmt_num(vd, 4, True)} | {ci_str} | {p_str} |"
            )
        lines.append("")

    _add_slice_table(f"Overall ({meta['split_filter']})", ov)
    for split_name, sl in report["by_split"].items():
        _add_slice_table(f"Split: {split_name}", sl)

    lines.append("## Breakdown by Category")
    lines.append("")
    lines.append("| Category | N | Pref MRR (Base->Cand) | Pair Acc Micro (Base->Cand) | Pair Cov | Intr@5 (Base->Cand) |")
    lines.append("|---|---:|---:|---:|---:|---:|")
    for cat, sl in report["by_category"].items():
        b, c, cov_c = sl["baseline"], sl["candidate"], sl["coverage"]
        lines.append(
            f"| {cat} | {cov_c['replayed_queries']} | "
            f"{_fmt_num(b['preferred']['mrr'])} -> {_fmt_num(c['preferred']['mrr'])} | "
            f"{_fmt_num(b['pairwise']['accuracy_micro'])} -> {_fmt_num(c['pairwise']['accuracy_micro'])} | "
            f"{cov_c['pairs_both_present']}/{cov_c['pairs_total']} | "
            f"{_fmt_num(b['intrusions']['rate_at_5'])} -> {_fmt_num(c['intrusions']['rate_at_5'])} |"
        )
    lines.append("")

    if report["by_pair_type"]:
        lines.append("## Breakdown by Preference Pair Type")
        lines.append("")
        lines.append("| Pair Type | Eval/Total | Baseline Acc | Candidate Acc | Delta | Fixed | Broken |")
        lines.append("|---|---:|---:|---:|---:|---:|---:|")
        for pt, info in report["by_pair_type"].items():
            lines.append(
                f"| {pt} | {info['pairs_evaluable']}/{info['pairs_total']} | "
                f"{_fmt_num(info['baseline_accuracy'])} | {_fmt_num(info['candidate_accuracy'])} | "
                f"{_fmt_num(info['delta_accuracy'], 4, True)} | {info['fixed']} | {info['broken']} |"
            )
        lines.append("")

    oc = report["outcome_counts"]
    lines.append("## Per-Query Outcomes")
    lines.append("")
    lines.append(
        f"Improved: **{oc['improved']}** | Regressed: **{oc['regressed']}** | "
        f"Mixed: **{oc['mixed']}** | Unchanged: **{oc['unchanged']}**"
    )
    lines.append("")

    def _add_query_list(heading: str, rows: list[dict[str, Any]]) -> None:
        if not rows:
            return
        lines.append(f"### {heading} ({len(rows)})")
        lines.append("")
        for item in rows[:max_examples]:
            details = []
            if item["regressions"]:
                details.append("regressions: " + "; ".join(item["regressions"]))
            if item["improvements"]:
                details.append("improvements: " + "; ".join(item["improvements"]))
            if item["pairs_broken"]:
                details.append("broken pairs: " + "; ".join(item["pairs_broken"]))
            if item["pairs_fixed"]:
                details.append("fixed pairs: " + "; ".join(item["pairs_fixed"]))
            lines.append(
                f"- `{item['id']}` ({item['split']}/{item['category']}, query={item['query']!r}): "
                + " | ".join(details)
            )
        if len(rows) > max_examples:
            lines.append(f"- ... ({len(rows) - max_examples} more in JSON report)")
        lines.append("")

    _add_query_list("Regressions", report["regressions"])
    _add_query_list("Mixed Outcomes", report["mixed"])
    _add_query_list("Top Improvements", report["improvements"])

    return "\n".join(lines)


def _review_cell(text: str) -> str:
    """Treat ontology labels as plain text, including pipes and embedded line breaks."""
    return html.escape(" ".join(text.splitlines())).replace("|", "&#124;").replace("[", "&#91;").replace("`", "&#96;")


def _spreadsheet_text(text: str) -> str:
    return "'" + text if text.lstrip().startswith(("=", "+", "-", "@")) else text


def export_blinded_review(
    corpus: list[CorpusQuery],
    out_dir: Path,
    *,
    replay_by_id: dict[str, ReplayRow] | None = None,
    mode: str = "pairs",
    split_filter: str = "all",
    top_k: int = 10,
    max_items: int | None = None,
    seed: int = DEFAULT_SEED,
) -> dict[str, Any]:
    """Export blinded human review packets and separate unblinding keys.

    - mode='pairs': Blinds provisional machine-authored preference pairs as randomized
      Option A vs Option B so domain reviewers can independently validate or overturn them.
    - mode='side-by-side': Requires replay; blinds baseline vs candidate top-k rankings
      on queries where the top-k order differs.
    """
    # Author intent notes may spell out a preferred answer, especially on identifier
    # and synonym queries. Only the query and category are safe for blinded review.
    out_dir.mkdir(parents=True, exist_ok=True)
    rng = random.Random(seed)
    selected = [q for q in corpus if split_filter == "all" or q.split == split_filter]

    if mode == "pairs":
        items: list[tuple[CorpusQuery, PreferencePair]] = [
            (q, pair) for q in selected for pair in q.preferences
        ]
        rng.shuffle(items)
        if max_items is not None and max_items > 0:
            items = items[:max_items]

        packet_jsonl = out_dir / "blinded_pairs_review.jsonl"
        packet_csv = out_dir / "blinded_pairs_review.csv"
        key_jsonl = out_dir / "blinded_pairs_key.jsonl"

        packet_rows = []
        key_rows = []
        for idx, (q, pair) in enumerate(items, start=1):
            review_id = f"pair-{idx:04d}"
            flip = bool(rng.getrandbits(1))
            option_a = pair.dispreferred if flip else pair.preferred
            option_b = pair.preferred if flip else pair.dispreferred
            expected_winner = "B" if flip else "A"
            packet_rows.append(
                {
                    "review_id": review_id,
                    "query": q.query,
                    "category": q.category,
                    "intent_summary": "",
                    "option_a": option_a,
                    "option_b": option_b,
                    "verdict": "",
                    "confidence": "",
                    "reviewer_notes": "",
                }
            )
            key_rows.append(
                {
                    "review_id": review_id,
                    "corpus_id": q.id,
                    "split": q.split,
                    "topic_family": q.topic_family,
                    "pair_type": pair.pair_type,
                    "machine_hypothesis_winner": expected_winner,
                    "machine_preferred": pair.preferred,
                    "machine_dispreferred": pair.dispreferred,
                    "machine_reason": pair.reason,
                    "judgment_status": q.judgment_status,
                }
            )

        packet_jsonl.write_text(
            "\n".join(json.dumps(r, ensure_ascii=False) for r in packet_rows) + ("\n" if packet_rows else ""),
            encoding="utf-8",
        )
        key_jsonl.write_text(
            "\n".join(json.dumps(r, ensure_ascii=False) for r in key_rows) + ("\n" if key_rows else ""),
            encoding="utf-8",
        )
        with packet_csv.open("w", encoding="utf-8", newline="") as f:
            writer = csv.DictWriter(
                f,
                fieldnames=[
                    "review_id",
                    "query",
                    "category",
                    "intent_summary",
                    "option_a",
                    "option_b",
                    "verdict",
                    "confidence",
                    "reviewer_notes",
                ],
            )
            writer.writeheader()
            writer.writerows({k: _spreadsheet_text(v) for k, v in row.items()} for row in packet_rows)

        return {
            "mode": mode,
            "seed": seed,
            "exported_items": len(packet_rows),
            "packet_files": [str(packet_jsonl), str(packet_csv)],
            "key_file": str(key_jsonl),
        }

    if mode == "side-by-side":
        if replay_by_id is None:
            raise ValidationError("--replay is required for export-review --mode side-by-side")
        diff_queries: list[tuple[CorpusQuery, ReplayRow]] = []
        for q in selected:
            r = replay_by_id.get(q.id)
            if r is None:
                continue
            if r.baseline_norms[:top_k] != r.candidate_norms[:top_k]:
                diff_queries.append((q, r))
        rng.shuffle(diff_queries)
        if max_items is not None and max_items > 0:
            diff_queries = diff_queries[:max_items]

        packet_jsonl = out_dir / "blinded_ab_review.jsonl"
        packet_md = out_dir / "blinded_ab_review.md"
        key_jsonl = out_dir / "blinded_ab_key.jsonl"

        packet_rows = []
        key_rows = []
        md_lines = [
            "# Blinded Top-K Ranking Comparison Packet",
            "",
            "Judge which list better satisfies the biomedical search query. "
            "Record `A`, `B`, `tie`, `both_poor`, or `unclear` plus brief notes.",
            "",
        ]
        for idx, (q, r) in enumerate(diff_queries, start=1):
            review_id = f"ab-{idx:04d}"
            flip = bool(rng.getrandbits(1))
            list_a = list(r.candidate[:top_k] if flip else r.baseline[:top_k])
            list_b = list(r.baseline[:top_k] if flip else r.candidate[:top_k])
            packet_rows.append(
                {
                    "review_id": review_id,
                    "query": q.query,
                    "category": q.category,
                    "intent_summary": "",
                    "list_a": list_a,
                    "list_b": list_b,
                    "verdict": "",
                    "reviewer_notes": "",
                }
            )
            key_rows.append(
                {
                    "review_id": review_id,
                    "corpus_id": q.id,
                    "split": q.split,
                    "topic_family": q.topic_family,
                    "list_a_system": "candidate" if flip else "baseline",
                    "list_b_system": "baseline" if flip else "candidate",
                }
            )
            md_lines.append(f"## {review_id} · {_review_cell(q.query)} ({_review_cell(q.category)})")
            md_lines.append("")
            md_lines.append("| Rank | List A | List B |")
            md_lines.append("|---:|---|---|")
            max_len = max(len(list_a), len(list_b))
            for rank in range(1, max_len + 1):
                la = list_a[rank - 1] if rank <= len(list_a) else ""
                lb = list_b[rank - 1] if rank <= len(list_b) else ""
                md_lines.append(f"| {rank} | {_review_cell(la)} | {_review_cell(lb)} |")
            md_lines.append("")
            md_lines.append("Verdict (`A` / `B` / `tie` / `both_poor` / `unclear`): ____  Notes: ____")
            md_lines.append("")

        packet_jsonl.write_text(
            "\n".join(json.dumps(r, ensure_ascii=False) for r in packet_rows) + ("\n" if packet_rows else ""),
            encoding="utf-8",
        )
        packet_md.write_text("\n".join(md_lines) + "\n", encoding="utf-8")
        key_jsonl.write_text(
            "\n".join(json.dumps(r, ensure_ascii=False) for r in key_rows) + ("\n" if key_rows else ""),
            encoding="utf-8",
        )
        return {
            "mode": mode,
            "seed": seed,
            "top_k": top_k,
            "exported_items": len(packet_rows),
            "packet_files": [str(packet_jsonl), str(packet_md)],
            "key_file": str(key_jsonl),
        }

    raise ValidationError(f"Unsupported review export mode: {mode!r}")


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="evaluate.py",
        description="CEDAR between-label concept ranking evaluator and blinded review exporter.",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    # evaluate
    p_eval = sub.add_parser("evaluate", help="Evaluate baseline vs. candidate replay JSONL against corpus JSONL.")
    p_eval.add_argument("--corpus", type=Path, required=True, help="Path to corpus.jsonl")
    p_eval.add_argument("--replay", type=Path, required=True, help="Path to replay JSONL")
    p_eval.add_argument("--split", choices=["all", "dev", "test"], default="all", help="Split to evaluate (default: all)")
    p_eval.add_argument("--max-labels", type=int, default=DEFAULT_MAX_LABELS, help="Max labels allowed per list (default: 100; 0 disables cap)")
    p_eval.add_argument("--allow-partial-replay", action="store_true", help="Allow replay missing some corpus queries (reported in coverage)")
    p_eval.add_argument("--bootstrap", type=int, default=DEFAULT_BOOTSTRAP_RESAMPLES, help="Paired bootstrap resamples (default: 2000; 0 disables)")
    p_eval.add_argument("--seed", type=int, default=DEFAULT_SEED, help="Deterministic RNG seed for paired bootstrap")
    p_eval.add_argument("--out", type=Path, help="Optional path to write full JSON report")
    p_eval.add_argument("--markdown", type=Path, help="Optional path to write Markdown report")
    p_eval.add_argument("--json-stdout", action="store_true", help="Print JSON report to stdout instead of Markdown summary")

    # validate-corpus
    p_vc = sub.add_parser("validate-corpus", help="Validate corpus.jsonl schema and split hygiene.")
    p_vc.add_argument("--corpus", type=Path, required=True, help="Path to corpus.jsonl")
    p_vc.add_argument("--strict-hygiene", action="store_true", help="Exit non-zero if hygiene checks fail (e.g. split topic leakage or duplicate queries)")

    # validate-replay
    p_vr = sub.add_parser("validate-replay", help="Strictly validate a replay JSONL against corpus.jsonl.")
    p_vr.add_argument("--corpus", type=Path, required=True, help="Path to corpus.jsonl")
    p_vr.add_argument("--replay", type=Path, required=True, help="Path to replay JSONL")
    p_vr.add_argument("--split", choices=["all", "dev", "test"], default="all", help="Expected split coverage")
    p_vr.add_argument("--max-labels", type=int, default=DEFAULT_MAX_LABELS, help="Max labels allowed per list (default: 100; 0 disables cap)")
    p_vr.add_argument("--allow-partial-replay", action="store_true", help="Allow replay missing some corpus queries")

    # export-review
    p_rev = sub.add_parser("export-review", help="Export blinded human review packets and separate unblinding keys.")
    p_rev.add_argument("--corpus", type=Path, required=True, help="Path to corpus.jsonl")
    p_rev.add_argument("--replay", type=Path, help="Replay JSONL (required for --mode side-by-side)")
    p_rev.add_argument("--out-dir", type=Path, required=True, help="Directory to write blinded review packet and key")
    p_rev.add_argument("--mode", choices=["pairs", "side-by-side"], default="pairs", help="Blinded review mode (default: pairs)")
    p_rev.add_argument("--split", choices=["all", "dev", "test"], default="all", help="Split to export")
    p_rev.add_argument("--top-k", type=int, default=10, help="Top-K labels shown in side-by-side mode (default: 10)")
    p_rev.add_argument("--max-items", type=int, help="Optional cap on exported review items")
    p_rev.add_argument("--max-labels", type=int, default=DEFAULT_MAX_LABELS, help="Max replay labels allowed when validating replay")
    p_rev.add_argument("--allow-partial-replay", action="store_true", help="Allow partial replay in side-by-side mode")
    p_rev.add_argument("--seed", type=int, default=DEFAULT_SEED, help="Deterministic RNG seed for blinding")

    return parser


def main(argv: list[str] | None = None) -> int:
    args_list = list(sys.argv[1:] if argv is None else argv)
    known_cmds = {"evaluate", "validate-corpus", "validate-replay", "export-review"}
    if args_list and args_list[0] not in known_cmds and args_list[0] not in ("-h", "--help"):
        args_list = ["evaluate", *args_list]

    parser = _build_parser()
    args = parser.parse_args(args_list)

    try:
        if args.command == "validate-corpus":
            corpus = load_corpus(args.corpus)
            hygiene = check_corpus_hygiene(corpus)
            print(json.dumps(hygiene, indent=2, ensure_ascii=False))
            if args.strict_hygiene and not hygiene["valid_hygiene"]:
                return 2
            return 0

        if args.command == "validate-replay":
            corpus = load_corpus(args.corpus)
            corpus_by_id = {q.id: q for q in corpus}
            replay = load_replay(
                args.replay,
                corpus_by_id,
                split_filter=args.split,
                max_labels=args.max_labels,
                allow_partial_replay=args.allow_partial_replay,
            )
            summary = {
                "valid": True,
                "split": args.split,
                "validated_rows": len(replay),
                "empty_rows": sum(1 for r in replay.values() if not r.baseline),
                "reordered_rows": sum(1 for r in replay.values() if r.baseline_norms != r.candidate_norms),
            }
            print(json.dumps(summary, indent=2, ensure_ascii=False))
            return 0

        if args.command == "export-review":
            corpus = load_corpus(args.corpus)
            replay_by_id = None
            if args.replay is not None:
                replay_by_id = load_replay(
                    args.replay,
                    {q.id: q for q in corpus},
                    split_filter=args.split,
                    max_labels=args.max_labels,
                    allow_partial_replay=args.allow_partial_replay,
                )
            info = export_blinded_review(
                corpus,
                args.out_dir,
                replay_by_id=replay_by_id,
                mode=args.mode,
                split_filter=args.split,
                top_k=args.top_k,
                max_items=args.max_items,
                seed=args.seed,
            )
            print(json.dumps(info, indent=2, ensure_ascii=False))
            return 0

        if args.command == "evaluate":
            corpus = load_corpus(args.corpus)
            corpus_by_id = {q.id: q for q in corpus}
            replay = load_replay(
                args.replay,
                corpus_by_id,
                split_filter=args.split,
                max_labels=args.max_labels,
                allow_partial_replay=args.allow_partial_replay,
            )
            report = evaluate_replay(
                corpus,
                replay,
                split_filter=args.split,
                bootstrap_resamples=args.bootstrap,
                seed=args.seed,
            )
            if args.out is not None:
                args.out.parent.mkdir(parents=True, exist_ok=True)
                args.out.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
            md = format_markdown_report(report)
            if args.markdown is not None:
                args.markdown.parent.mkdir(parents=True, exist_ok=True)
                args.markdown.write_text(md + "\n", encoding="utf-8")
            if args.json_stdout:
                print(json.dumps(report, indent=2, ensure_ascii=False))
            else:
                print(md)
            return 0

    except ValidationError as exc:
        print(f"VALIDATION ERROR: {exc}", file=sys.stderr)
        return 2

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
