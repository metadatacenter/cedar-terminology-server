#!/usr/bin/env python3
"""
Offline evaluator for intra-fold ontology ordering on the Terms tab.

Compares the baseline alphabetical order (acronym, iri) against ranked ordering
backed by `ontology_prior` and `ontology_base_prefix` tables in a catalog SQLite
database, using the live `search-index.sqlite`.

Only Python stdlib is required. Databases are always opened read-only.
"""

import argparse
import json
import math
import re
import sqlite3
import statistics
import sys
from pathlib import Path

OBO_TERM_RE = re.compile(r"(.*/obo/)([A-Za-z][A-Za-z0-9]*)_[^/#]*$")


def normalize_acronym(acronym: str) -> str:
    return re.sub(r"[^a-z0-9]", "", acronym.lower())


def is_defining(acronym: str, iri: str, base_prefixes: dict[str, set[str]]) -> bool:
    m = OBO_TERM_RE.match(iri)
    if m:
        obo_id = m.group(2).lower()
        if normalize_acronym(acronym) == obo_id:
            return True
        for prefix in base_prefixes.get(acronym, ()):
            if iri.startswith(prefix):
                return True
        return False
    for prefix in base_prefixes.get(acronym, ()):
        if iri.startswith(prefix):
            return True
    return False


def load_catalog_data(catalog_path: Path):
    con = sqlite3.connect(f"file:{catalog_path}?mode=ro", uri=True)
    tables = {
        r[0]
        for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")
    }
    class_counts = {}
    for acr, cc in con.execute(
        """
        SELECT vt.acronym, s.class_count
        FROM version_tag vt
        JOIN snapshot s ON s.acronym = vt.acronym AND s.version_id = vt.version_id
        WHERE vt.tag = 'latest'
        """
    ):
        if cc is not None:
            class_counts[acr] = int(cc)

    priors = {}
    if "ontology_prior" in tables:
        for acr, score, retired in con.execute(
            "SELECT acronym, prior_score, retired FROM ontology_prior"
        ):
            priors[acr] = (float(score), bool(retired))

    base_prefixes: dict[str, set[str]] = {}
    if "ontology_base_prefix" in tables:
        for acr, prefix in con.execute(
            "SELECT acronym, prefix FROM ontology_base_prefix"
        ):
            base_prefixes.setdefault(acr, set()).add(prefix)
    else:
        # Fallback to unique non-OBO raw_namespace when table is not yet populated.
        ns_owners: dict[str, set[str]] = {}
        for acr, ns in con.execute(
            "SELECT acronym, raw_namespace FROM ontology_source WHERE raw_namespace IS NOT NULL"
        ):
            ns_owners.setdefault(ns, set()).add(acr)
        for ns, owners in ns_owners.items():
            if len(owners) == 1:
                acr = next(iter(owners))
                base_prefixes.setdefault(acr, set()).add(ns)

    con.close()
    return class_counts, priors, base_prefixes


def fetch_fold_hits(idx: sqlite3.Connection, query: str, branches_only: bool = False):
    q = query.strip().lower()
    branch_clause = " AND t.has_children = 1" if branches_only else ""
    rows = idx.execute(
        f"""
        SELECT t.term_id, t.acronym, t.iri, t.pref_label, t.obsolete,
               CASE WHEN t.definition IS NOT NULL AND TRIM(t.definition) != '' THEN 1 ELSE 0 END AS has_def,
               MIN(CASE
                   WHEN LOWER(n.value) = ? AND n.property = 'prefLabel' THEN 0
                   WHEN LOWER(n.value) = ? AND n.property = 'label' THEN 1
                   WHEN LOWER(n.value) = ? AND n.property = 'synonym' THEN 2
                   ELSE 3
               END) AS best_match,
               t.descendant_count
        FROM name_fts f
        JOIN name n ON n.name_id = f.rowid
        JOIN term t ON t.term_id = n.term_id
        WHERE name_fts MATCH ? AND LOWER(t.pref_label) = ?{branch_clause}
        GROUP BY t.term_id
        """,
        (q, q, q, f'"{q}"', q),
    ).fetchall()
    return [
        {
            "term_id": r[0],
            "acronym": r[1],
            "iri": r[2],
            "pref_label": r[3],
            "obsolete": bool(r[4]),
            "has_def": bool(r[5]),
            "best_match": int(r[6]),
            "descendant_count": int(r[7] or 0),
        }
        for r in rows
    ]


def order_hits(
    hits,
    mode: str,
    priors,
    base_prefixes,
    def_before_prior: bool,
    def_bonus: float = 0.0,
    branch_breadth_bonus: float = 0.0,
):
    if mode == "baseline":
        return sorted(hits, key=lambda h: (h["acronym"], h["iri"]))

    def key_fn(h):
        acr = h["acronym"]
        prior, retired = priors.get(acr, (0.0, False))
        defining = is_defining(acr, h["iri"], base_prefixes)
        desc = h.get("descendant_count", 0)
        breadth = (
            branch_breadth_bonus * min(1.0, math.log10(max(1, desc)) / 3.0)
            if branch_breadth_bonus > 0.0 and desc > 1
            else 0.0
        )
        desc_tie = -desc if branch_breadth_bonus > 0.0 else 0
        if def_before_prior:
            return (
                1 if h["obsolete"] else 0,
                1 if retired else 0,
                0 if defining else 1,
                h["best_match"],
                0 if h["has_def"] else 1,
                -round(prior + breadth, 3),
                desc_tie,
                acr,
                h["iri"],
            )
        effective = prior + (def_bonus if h["has_def"] else 0.0) + breadth
        return (
            1 if h["obsolete"] else 0,
            1 if retired else 0,
            0 if defining else 1,
            h["best_match"],
            -round(effective, 3),
            0 if h["has_def"] else 1,
            desc_tie,
            acr,
            h["iri"],
        )

    return sorted(hits, key=key_fn)


def dcg_at_k(acronyms: list[str], expected: set[str], k: int = 5) -> float:
    score = 0.0
    for i, acr in enumerate(acronyms[:k], start=1):
        if acr in expected:
            score += 1.0 / math.log2(i + 1)
    return score


def evaluate(
    queries_data: dict,
    catalog_path: Path,
    index_path: Path,
    mode: str,
    def_before_prior: bool = False,
    def_bonus: float = 0.0,
    verbose: bool = False,
    branches_only: bool = False,
    branch_breadth_bonus: float = 0.0,
):
    class_counts, priors, base_prefixes = load_catalog_data(catalog_path)
    top10_largest = {
        acr
        for acr, _ in sorted(class_counts.items(), key=lambda kv: -kv[1])[:10]
    }
    idx = sqlite3.connect(f"file:{index_path}?mode=ro", uri=True)

    mrrs = []
    ndcgs = []
    top1_exp = 0
    top3_exp = 0
    top1_def = 0
    undesirable_top3 = 0
    top3_log_sizes = []
    top3_total_slots = 0
    top3_giant_slots = 0
    evaluated = 0
    per_query = []

    for entry in queries_data["queries"]:
        q = entry["query"]
        hits = fetch_fold_hits(idx, q, branches_only=branches_only)
        if not hits:
            continue
        evaluated += 1
        ordered = order_hits(
            hits, mode, priors, base_prefixes, def_before_prior, def_bonus, branch_breadth_bonus
        )
        dedup_acrs = list(dict.fromkeys(h["acronym"] for h in ordered))
        expected = set(entry.get("expectedTop", []))
        undesirable = set(entry.get("undesirableTop", []))

        rr = 0.0
        for rank, acr in enumerate(dedup_acrs, start=1):
            if acr in expected:
                rr = 1.0 / rank
                break
        mrrs.append(rr)

        ideal_hits = min(len(expected & set(dedup_acrs)), 5)
        if ideal_hits > 0:
            idcg = sum(1.0 / math.log2(i + 1) for i in range(1, ideal_hits + 1))
            ndcgs.append(dcg_at_k(dedup_acrs, expected, 5) / idcg)

        if dedup_acrs and dedup_acrs[0] in expected:
            top1_exp += 1
        if any(a in expected for a in dedup_acrs[:3]):
            top3_exp += 1
        if ordered and is_defining(ordered[0]["acronym"], ordered[0]["iri"], base_prefixes):
            top1_def += 1
        undesirable_top3 += sum(1 for a in dedup_acrs[:3] if a in undesirable)

        for a in dedup_acrs[:3]:
            top3_total_slots += 1
            if a in top10_largest:
                top3_giant_slots += 1
            cc = class_counts.get(a)
            if cc and cc > 0:
                top3_log_sizes.append(math.log10(cc))

        per_query.append(
            {
                "query": q,
                "foldOnts": len(dedup_acrs),
                "top5": dedup_acrs[:5],
                "top1Defining": bool(
                    ordered
                    and is_defining(
                        ordered[0]["acronym"], ordered[0]["iri"], base_prefixes
                    )
                ),
                "rr": round(rr, 4),
            }
        )
        if verbose:
            print(
                f"{q:18s} | onts={len(dedup_acrs):3d} | RR={rr:.2f} | "
                f"def1={'Y' if per_query[-1]['top1Defining'] else 'N'} | top5={dedup_acrs[:5]}"
            )

    idx.close()
    summary = {
        "mode": mode,
        "defBeforePrior": def_before_prior,
        "defBonus": def_bonus,
        "queriesEvaluated": evaluated,
        "priorsLoaded": len(priors),
        "mrr": round(sum(mrrs) / max(len(mrrs), 1), 4),
        "ndcgAt5": round(sum(ndcgs) / max(len(ndcgs), 1), 4),
        "top1ExpectedRate": round(top1_exp / max(evaluated, 1), 4),
        "top3ExpectedRate": round(top3_exp / max(evaluated, 1), 4),
        "top1DefiningRate": round(top1_def / max(evaluated, 1), 4),
        "undesirableInTop3": undesirable_top3,
        "medianTop3Log10Size": round(
            statistics.median(top3_log_sizes), 3
        )
        if top3_log_sizes
        else None,
        "top10LargestTop3Share": round(
            top3_giant_slots / max(top3_total_slots, 1), 4
        ),
    }
    return summary, per_query


def main():
    parser = argparse.ArgumentParser(description="Evaluate Terms-tab intra-fold ranking.")
    parser.add_argument("--catalog", type=Path, required=True, help="Path to catalog.sqlite")
    parser.add_argument("--index", type=Path, required=True, help="Path to search-index.sqlite")
    parser.add_argument(
        "--queries",
        type=Path,
        default=Path(__file__).with_name("eval-queries.json"),
        help="Path to golden queries JSON",
    )
    parser.add_argument(
        "--mode",
        choices=["baseline", "ranked", "compare"],
        default="compare",
    )
    parser.add_argument(
        "--def-before-prior",
        action="store_true",
        help="Rank has_def before ontology_prior in ranked mode",
    )
    parser.add_argument(
        "--def-bonus",
        type=float,
        default=0.12,
        help="Soft additive bonus to ontology_prior when concept has a definition",
    )
    parser.add_argument(
        "--branches",
        action="store_true",
        help="Evaluate branch folds (has_children = 1) instead of all terms",
    )
    parser.add_argument(
        "--branch-breadth-bonus",
        type=float,
        default=0.15,
        help="Capped log10(descendants)/3 breadth bonus used when --branches is set",
    )
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--json-out", type=Path, help="Optional JSON report output path")
    args = parser.parse_args()

    queries_data = json.loads(args.queries.read_text(encoding="utf-8"))
    report = {}
    breadth = args.branch_breadth_bonus if args.branches else 0.0
    if args.mode in ("baseline", "compare"):
        summary, details = evaluate(
            queries_data,
            args.catalog,
            args.index,
            "baseline",
            False,
            0.0,
            args.verbose,
            args.branches,
            0.0,
        )
        report["baseline"] = {"summary": summary, "queries": details}
        print("BASELINE:", json.dumps(summary, indent=2))
    if args.mode in ("ranked", "compare"):
        summary, details = evaluate(
            queries_data,
            args.catalog,
            args.index,
            "ranked",
            args.def_before_prior,
            args.def_bonus,
            args.verbose,
            args.branches,
            breadth,
        )
        report["ranked"] = {"summary": summary, "queries": details}
        print("RANKED:", json.dumps(summary, indent=2))

    if args.json_out:
        args.json_out.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
