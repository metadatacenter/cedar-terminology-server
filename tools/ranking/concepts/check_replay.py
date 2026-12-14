"""Check replay identity, guardrails and movement before scoring any judgments."""
import argparse
import hashlib
import json
from collections import Counter
from pathlib import Path


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def rows(path):
    with path.open(encoding="utf-8") as source:
        for line in source:
            yield json.loads(line)


def check_case(comparison, trace, depth):
    case = comparison["id"]
    scores = trace["candidate"]
    baseline = comparison["baseline"]
    candidate = comparison["candidate"]
    require(len(scores) <= depth, f"{case}: excessive depth")
    original = sorted(scores, key=lambda s: s["position"])
    require([s["position"] for s in original] == list(range(1, len(scores) + 1)),
            f"{case}: invalid original positions")
    require([s["group"]["label"] for s in scores] == candidate and
            [s["group"]["label"] for s in original] == baseline, f"{case}: trace mismatch")
    require(len(set(baseline)) == len(baseline), f"{case}: duplicate group")
    keys = []
    for s in scores:
        g = s["group"]
        require(0 <= g["owners"] <= g["members"] and g["members"] > 0,
                f"{case}: inconsistent source counts")
        tier = s["tier"]
        if g["identifier"]:
            require(tier == 0, f"{case}: identifier displaced")
        elif g["obsolete"]:
            require(tier == 3, f"{case}: obsolete group promoted")
        else:
            require(tier in (1, 2), f"{case}: live group displaced")
            if g["label"].lower() == comparison["query"].lower():
                require(tier == 1, f"{case}: exact preferred label displaced")
        cost = 4 * s["position"] + s["lexical"] + s["qualifier"] + s["support"]
        require(cost == s["cost"], f"{case}: inconsistent cost")
        keys.append((tier, cost, s["position"]))
    require(keys == sorted(keys), f"{case}: priority inversion")
    return [s["group"] for s in original]


def unique_labels(labels):
    """Keep first occurrence under the evaluator's equality rule, never change raw replay."""
    seen = set()
    selected = []
    for label in labels:
        key = label.strip().lower()
        require(key, "blank display label")
        if key not in seen:
            selected.append(label)
            seen.add(key)
    return selected


def verify(directory, corpus, scope, output=None):
    manifest = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    for key, path in (("corpus", corpus), ("allowlist", scope)):
        require(hashlib.sha256(path.read_bytes()).hexdigest() == manifest[key + "Sha256"],
                f"{key} changed since capture")
    cases = list(rows(corpus))
    require(len(cases) == manifest["cases"] > 0, "wrong number of queries")
    require(len({c["id"] for c in cases}) == len(cases), "duplicate case id")
    variants = ["lexical", "qualifiers", "support", "guarded"]
    # Keep the original four-way captures usable as frozen evidence.
    if "REFINED" in manifest["variants"]:
        variants.append("refined")
    require(manifest["variants"] == [v.upper() for v in variants], "unexpected variants")
    reference = {}
    ready = {}
    counts = {}
    for variant in variants:
        changes = Counter()
        ready[variant] = []
        results = rows(directory / (variant + ".jsonl"))
        traces = rows(directory / (variant + "-trace.jsonl"))
        for task, result, trace in zip(cases, results, traces, strict=True):
            key = task["id"]
            require(all(r["id"] == key and r["query"] == task["query"] for r in (result, trace)),
                    f"{key}: query mismatch")
            original = check_case(result, trace, manifest["depth"])
            require(reference.setdefault(key, original) == original, f"{key}: changed baseline")
            for k in (1, 3, 5, 10, manifest["depth"]):
                changes[f"changed_top_{k}"] += result["baseline"][:k] != result["candidate"][:k]
            changes["empty"] += not original
            baseline = unique_labels(result["baseline"])
            candidate = unique_labels(result["candidate"])
            changes["collapsed_groups"] += len(original) - len(baseline)
            ready[variant].append(dict(result, baseline=baseline, candidate=candidate))
        counts[variant] = dict(changes)
    if output is not None:
        output.mkdir()
        for name, records in ready.items():
            with (output / (name + ".jsonl")).open("x", encoding="utf-8") as stream:
                for record in records:
                    print(json.dumps(record), file=stream)
    return {"queries": len(cases), "movement": counts}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("corpus", type=Path)
    parser.add_argument("scope", type=Path)
    parser.add_argument("--output", type=Path, help="New directory for label-normalized scoring inputs")
    args = parser.parse_args()
    print(json.dumps(verify(args.directory, args.corpus, args.scope, args.output), indent=2))
