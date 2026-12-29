"""Make and score paired first-page requests through SearchReplay.java and CEVCD fold.mjs."""
import argparse
from collections import defaultdict
import hashlib
import json
from pathlib import Path
import re

from benchmark import metrics

CASES = Path(__file__).with_name("completion-cases.json")
OBO = "http://purl.obolibrary.org/obo/"


def request(case, size):
    scope, version = case["scope"], case.get("version")
    if scope not in ("source", "all", "pinned") or (scope == "pinned") != (version is not None):
        raise ValueError("Invalid completion scope")
    if version is not None and not re.fullmatch("[0-9a-f]{64}", version):
        raise ValueError("Use an exact pin")
    sources = None
    if scope != "all":
        sources = [dict(sourceAcronym=case["term"].split("_")[0], sourceSystem=None,
                        version=dict(id=version) if version else None)]
    return dict(query=case["query"], types=[case.get("kind", "class")], limit=size, offset=0, sources=sources)


def verify_request(case, row, size):
    expected = request(case, size)
    actual = row["request"]
    if (any(k not in actual or actual[k] != v for k, v in expected.items())
            or any(v is not None for k, v in actual.items() if k not in expected)):
        raise ValueError("Changed request or out-of-order result")
    return expected


def page(case, row, size):
    expected = verify_request(case, row, size)
    kind, = expected["types"]
    if set(row["results"]) != {kind}:
        raise ValueError("Unexpected result types")
    groups = row["results"][kind]
    if len(groups) > size:
        raise ValueError("More groups than requested")
    keys, ranking = set(), []
    for position, group in enumerate(groups, 1):
        if group["key"] in keys or group["position"] != position or not group["hits"]:
            raise ValueError("Invalid group or position")
        keys.add(group["key"])
        hits = []
        for i, hit in enumerate(group["hits"], 1):
            if (hit["row"] != i or not hit.get("source") or not hit.get("iri")
                    or not re.fullmatch("[0-9a-f]{64}", hit.get("version") or "")):
                raise ValueError("Missing term identity or invalid row")
            if expected["sources"] and hit["source"] != expected["sources"][0]["sourceAcronym"]:
                raise ValueError("Escaped source scope")
            if case.get("version") and hit["version"] != case["version"]:
                raise ValueError("Wrong pinned release")
            hits.append((hit["source"], hit["iri"], hit["version"]))
        ranking.append((group["key"], hits))
    return ranking


def locate(ranking, term, any_source=False):
    for n, (_, hits) in enumerate(ranking, 1):
        for index, (source, iri, _) in enumerate(hits, 1):
            if iri == OBO + term and (any_source or source == term.split("_")[0]):
                return n, index
    return 0, 0


def score(cases, short, full, limit, depth):
    if not 1 <= limit < depth <= 500:
        raise ValueError("Use a smaller suggestion page than the full reference page")
    rows = []
    buckets = defaultdict(list)
    for case, left, right in zip(cases, short, full, strict=True):
        early, reference = page(case, left, limit), page(case, right, depth)
        rank, within = locate(early, case["term"])
        iri_rank, _ = locate(early, case["term"], any_source=True)
        baseline, base_row = locate(reference, case["term"])
        order = None
        if case.get("preferOver"):
            rival, _ = locate(reference, case["preferOver"])
            order = ("unobserved" if not rival or not baseline else
                     "preferred" if baseline < rival else "inverted")
        row = dict(**case, rank=rank, row=within, iriRank=iri_rank, fullRank=baseline, fullRow=base_row,
                   samePrefix=early == reference[:limit], preferredOrder=order)
        rows.append(row)
        for key in ("all", "category/" + case["category"], "scope/" + case["scope"]):
            buckets[key].append(row)
    if not rows:
        raise ValueError("Empty evaluation")
    totals = {}
    for key, items in sorted(buckets.items()):
        totals[key] = dict(firstPage=metrics([r["rank"] for r in items]),
                           reference=metrics([r["fullRank"] for r in items]),
                           firstWithinGroup=sum(r["row"] == 1 for r in items),
                           otherSourceOnly=sum(bool(r["iriRank"]) and not r["rank"] for r in items),
                           prefixDifferences=sum(not r["samePrefix"] for r in items),
                           lostFromPrefix=sum(0 < r["fullRank"] <= limit and not r["rank"] for r in items),
                           inversions=sum(r["preferredOrder"] == "inverted" for r in items))
    return dict(limit=limit, depth=depth, totals=totals, cases=rows)


def read(path):
    with path.open(encoding="utf-8") as source:
        yield from map(json.loads, source)


def regressions(before, after):
    """Keep a lost result visible even when both new page sizes agree."""
    for key in ("caseDigest", "limit", "depth"):
        if before[key] != after[key]:
            raise ValueError("Different cases or page sizes")
    losses = []
    for old, new in zip(before["cases"], after["cases"], strict=True):
        if request(old, before["limit"]) != request(new, after["limit"]) or old["term"] != new["term"]:
            raise ValueError("Unpaired completion cases")
        reasons = []
        for key in ("rank", "fullRank"):
            if old[key] and (not new[key] or new[key] > old[key]):
                reasons.append(key)
        if old["rank"] and new["rank"] == old["rank"] and new["row"] > old["row"]:
            reasons.append("withinGroup")
        if old["preferredOrder"] == "preferred" and new["preferredOrder"] == "inverted":
            reasons.append("order")
        if reasons:
            losses.append(dict(query=new["query"], term=new["term"], scope=new["scope"], reasons=reasons))
    return losses


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    cli = parser.add_subparsers(dest="command", required=True)
    emit = cli.add_parser("requests")
    emit.add_argument("--limit", type=int, choices=range(1, 501), metavar="N", required=True)
    check = cli.add_parser("score")
    check.add_argument("short", type=Path)
    check.add_argument("full", type=Path)
    check.add_argument("--limit", type=int, default=10)
    check.add_argument("--depth", type=int, default=25)
    check.add_argument("--require-parity", action="store_true")
    check.add_argument("--baseline", type=Path, help="Fail on per-case losses against a prior score report")
    args = parser.parse_args()
    raw = CASES.read_bytes()
    cases = json.loads(raw)
    if args.command == "requests":
        for case in cases:
            print(json.dumps(request(case, args.limit)))
        return
    result = score(cases, read(args.short), read(args.full), args.limit, args.depth)
    result["caseDigest"] = hashlib.sha256(raw).hexdigest()
    if args.baseline:
        result["regressions"] = regressions(json.loads(args.baseline.read_bytes()), result)
    print(json.dumps(result, sort_keys=True, allow_nan=False))
    if result.get("regressions"):
        raise SystemExit("Completion ranks regressed against baseline")
    if args.require_parity and result["totals"]["all"]["prefixDifferences"]:
        raise SystemExit("First-page term identities or order differ from full search")


if __name__ == "__main__":
    main()
