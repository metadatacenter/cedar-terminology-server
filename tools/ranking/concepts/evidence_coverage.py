"""Measure recorded relationships in validated offline Terms results. Never infer equivalence."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path

from check_replay import require, rows, verify


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def coverage(trace, row, depth):
    """Compare the original winner with each lower group in the refined order."""
    scores = trace["candidate"][:depth]
    evidence = row["evidence"]
    require((trace["query"], trace["id"]) == (row["query"], row["id"]), "misaligned evidence")
    counts = Counter(queries=1)
    if len(scores) < 2:
        return counts
    counts["multiple_groups"] = 1
    first = scores[0]
    exact = first["tier"] == 1
    members = evidence.get(str(first["position"]), [])
    anchors = {m["iri"] for m in members if m["defining"]} if exact else set()
    if exact:
        counts["exact_live_winner"] = 1
    if anchors:
        counts["defining_anchor"] = 1
    if len(anchors) > 1:
        counts["multiple_anchor_iris"] = 1
    for score in scores[1:]:
        if score["tier"] != 2:
            continue
        counts["alternatives"] += 1
        group = evidence.get(str(score["position"]), [])
        owners = [m for m in group if m["defining"]]
        # Imported copies and repeated paths never increase the count of supported groups.
        linked = [m for m in owners if anchors.intersection(m["ancestors"])]
        distinct_sources = len({m["source"] for m in linked})
        distinct_children = len({m["iri"] for m in linked})
        relations = {
            "any_definition": any(m["definition"].strip() for m in group),
            "owner_definition": any(m["definition"].strip() for m in owners),
            "any_parent": any(m["ancestors"] for m in group),
            "owner_parent": any(m["ancestors"] for m in owners),
            "owner": bool(owners),
            "same_iri": any(m["iri"] in anchors for m in owners),
            "parent_link": any(m["ancestors"] and m["ancestors"][0] in anchors for m in owners),
            "ancestor_link": any(anchors.intersection(m["ancestors"]) for m in owners),
            "two_acronyms": distinct_sources >= 2,
            "two_sources": min(distinct_sources, distinct_children) >= 2,
        }
        for name, present in relations.items():
            if present:
                counts[name + "_groups"] += 1
                counts[name + "_queries"] = 1
    return counts


def audit(directory, corpus, scope):
    verify(directory, corpus, scope)
    manifest = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    path = directory / "evidence.jsonl"
    require(digest(path) == manifest.get("evidenceSha256"), "evidence hash mismatch")
    summaries = {k: Counter() for k in (5, 10, 20, 100)}
    traces = rows(directory / "refined-trace.jsonl")
    for trace, evidence in zip(traces, rows(path), strict=True):
        for k, counts in summaries.items():
            counts.update(coverage(trace, evidence, k))
    return summaries


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("directory", "corpus", "scope"):
        parser.add_argument(arg, type=Path)
    args = parser.parse_args()
    print(json.dumps(audit(args.directory, args.corpus, args.scope), indent=2, sort_keys=True))
