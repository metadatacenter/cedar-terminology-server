#!/usr/bin/env python3
"""Offline Ontologies-tab discovery evaluator (baseline raw matchCount vs size-dampened BM25 + prior)."""

import argparse
import json
import math
import sqlite3
from pathlib import Path


def normalize_words(text: str) -> str:
    out = []
    prev_space = True
    for ch in text:
        if ch.isalnum():
            out.append(ch.lower())
            prev_space = False
        elif not prev_space:
            out.append(" ")
            prev_space = True
    return "".join(out).strip()


def evaluate(catalog_path: Path, index_path: Path, queries_path: Path):
    cat = sqlite3.connect(f"file:{catalog_path}?mode=ro", uri=True)
    idx = sqlite3.connect(f"file:{index_path}?mode=ro", uri=True)
    queries = json.loads(queries_path.read_text(encoding="utf-8"))["queries"]

    onts = {}
    for acr, name in cat.execute("SELECT acronym, COALESCE(name, '') FROM ontology_source"):
        onts[acr] = {"name": name, "prior": 0.0, "retired": False, "class_count": 0, "native_count": 0}
    for acr, pr, ret in cat.execute("SELECT acronym, prior_score, retired FROM ontology_prior"):
        if acr in onts:
            onts[acr]["prior"] = float(pr)
            onts[acr]["retired"] = bool(ret)
    for acr, kind, val in cat.execute(
        "SELECT acronym, signal_kind, value FROM ontology_signal WHERE authority='local' AND period=''"
    ):
        if acr in onts:
            if kind == "snapshot_class_count":
                onts[acr]["class_count"] = int(round(val))
            elif kind == "snapshot_native_count":
                onts[acr]["native_count"] = int(round(val))

    pos = [o["class_count"] for o in onts.values() if o["class_count"] > 0]
    avg_n = sum(pos) / len(pos) if pos else 0.0

    def facet(q: str) -> dict[str, int]:
        tokens = [t for t in q.lower().split() if t]
        fts = " ".join(f'"{t}"*' for t in tokens)
        return dict(
            idx.execute(
                """
                SELECT t.acronym, COUNT(DISTINCT t.term_id)
                FROM name_fts f JOIN name n ON n.name_id = f.rowid JOIN term t ON t.term_id = n.term_id
                WHERE name_fts MATCH ?
                GROUP BY t.acronym
                """,
                (fts,),
            ).fetchall()
        )

    for mode in ("baseline", "ranked"):
        mrrs, ndcgs, top1, top3 = [], [], 0, 0
        for entry in queries:
            q = entry["query"]
            ql = q.lower()
            nw = normalize_words(ql)
            expected = set(entry["expectedTop"])
            m_map = facet(q)
            cands = set(m_map.keys())
            for acr, o in onts.items():
                if ql in acr.lower() or ql in o["name"].lower():
                    cands.add(acr)

            if mode == "baseline":
                def key_fn(acr):
                    al, nl = acr.lower(), onts[acr]["name"].lower()
                    st = 0 if (al == ql or al.startswith(ql) or nl.startswith(ql)) else 1
                    return (st, -m_map.get(acr, 0), acr)
            else:
                def key_fn(acr):
                    o = onts[acr]
                    m = m_map.get(acr, 0)
                    al, nl = acr.lower(), o["name"].lower()
                    ret = 1 if o["retired"] else 0
                    if al == ql:
                        return (0, ret, -round(o["prior"] * 1000), -m, acr)
                    if al.startswith(ql) or nl.startswith(ql):
                        t1 = o["prior"] + 0.04 * math.log10(1.0 + m)
                        return (1, ret, 0 if m > 0 else 1, -round(t1 * 1000), -m, acr)
                    cc = o["class_count"]
                    nat = (o["native_count"] / cc) if cc > 0 else 1.0
                    m_eff = m * (0.4 + 0.6 * nat)
                    norm_len = (0.25 + 0.75 * (cc / avg_n)) if (cc > 0 and avg_n > 0) else 1.0
                    fit = (m_eff / (m_eff + 30.0 * norm_len)) if m_eff > 0 else 0.0
                    if nw and f" {nw} " in f" {normalize_words(o['name'])} ":
                        fit = max(fit, 0.45) + 0.25 * fit
                    score = fit * (0.25 + 0.75 * o["prior"])
                    return (2, ret, -round(score * 10000), -m, acr)

            ranked = sorted(cands, key=key_fn)
            rr = next((1.0 / i for i, a in enumerate(ranked, 1) if a in expected), 0.0)
            mrrs.append(rr)
            ideal = min(len(expected & set(ranked)), 5)
            if ideal > 0:
                dcg = sum(1.0 / math.log2(i + 1) for i, a in enumerate(ranked[:5], 1) if a in expected)
                idcg = sum(1.0 / math.log2(i + 1) for i in range(1, ideal + 1))
                ndcgs.append(dcg / idcg)
            if ranked and ranked[0] in expected:
                top1 += 1
            if any(a in expected for a in ranked[:3]):
                top3 += 1

        n = len(queries)
        print(
            f"{mode.upper()}: "
            + json.dumps(
                {
                    "queries": n,
                    "mrr": round(sum(mrrs) / n, 4),
                    "ndcgAt5": round(sum(ndcgs) / len(ndcgs), 4),
                    "top1ExpectedRate": round(top1 / n, 4),
                    "top3ExpectedRate": round(top3 / n, 4),
                }
            )
        )


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--catalog", type=Path, required=True)
    p.add_argument("--index", type=Path, required=True)
    p.add_argument("--queries", type=Path, default=Path(__file__).with_name("eval-ontology-queries.json"))
    args = p.parse_args()
    evaluate(args.catalog, args.index, args.queries)
