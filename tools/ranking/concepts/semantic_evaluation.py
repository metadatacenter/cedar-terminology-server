"""Measure changes relative to the refined order, keeping unjudged moves separate."""
import argparse
from collections import Counter
import json
from pathlib import Path

from check_replay import require, rows, unique_labels
from evidence_coverage import digest
from evaluate import load_corpus, normalize_label

MODES = ("EMPTY", "IDENTITY", "HIERARCHY", "PATHS_ONLY", "DEFINITIONS", "FULL", "SHUFFLED")


def compare(baseline, candidate, pairs):
    require(len(baseline) == len(set(baseline)) and sorted(baseline) == sorted(candidate),
            "Changed retrieved groups")
    require(baseline[:1] == candidate[:1], "Changed winner")
    a, b = [{normalize_label(label): rank for rank, label in enumerate(unique_labels(order), 1)}
            for order in (baseline, candidate)]
    counts = Counter(queries=1)
    for k in (3, 5, 10, 100):
        counts[f"changed_top_{k}"] = int(baseline[:k] != candidate[:k])
    flips = []
    for p in pairs:
        x, y = p.preferred_norm, p.dispreferred_norm
        if x not in a or y not in a:
            counts["unavailable"] += 1
            continue
        if min(a[x], a[y]) == 1:
            counts["involves_first"] += 1
            continue
        counts["pairs"] += 1
        before, after = a[x] < a[y], b[x] < b[y]
        counts["before"] += before
        counts["after"] += after
        if before != after:
            change = "corrected" if after else "broken"
            counts[change] += 1
            flips.append(dict(preferred=p.preferred, other=p.dispreferred, change=change,
                              before=[a[x], a[y]], after=[b[x], b[y]]))
    if counts["pairs"]:
        counts["queries_with_pairs"] = 1
        counts["macro_sum"] = (counts["after"] - counts["before"]) / counts["pairs"]
    return counts, flips


def evaluate(directory, corpus, judgments, output):
    manifest = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    results = directory / "comparisons.jsonl"
    require(manifest["comparisonsSha256"] == digest(results) and manifest["corpusSha256"] == digest(corpus),
            "Capture identity mismatch")
    labels = {q.id: q for q in load_corpus(judgments)}
    totals, changed, exports = {}, [], []
    controls = [Counter() for _ in range(manifest["extraShuffles"])]
    for task, row in zip(rows(corpus), rows(results), strict=True):
        q = labels.pop(task["id"])
        require(q.query == task["query"] == row["query"] and q.id == row["id"], "Wrong query")
        require(set(row["results"]) == set(MODES), "Missing or unexpected controls")
        base = row["baseline"]
        for counts, order in zip(controls, row["controls"], strict=True):
            require(sorted(order) == list(range(len(base))), "Invalid control permutation")
            scores, _ = compare(base, [base[k] for k in order], q.preferences)
            counts.update(scores)
        for mode in MODES:
            result = row["results"][mode]
            new = result["labels"]
            if mode == "EMPTY":
                require(base == new and not result["decisions"], "Empty control moved")
            scores, flips = compare(base, new, q.preferences)
            for section in ("all", q.split, "category/" + q.category):
                totals.setdefault(section, {}).setdefault(mode, Counter()).update(scores)
            if mode == "FULL":
                exports.append(dict(id=q.id, query=q.query, baseline=unique_labels(base), candidate=unique_labels(new)))
                if base != new:
                    changed.append(dict(id=q.id, query=q.query, baseline=base[:10], candidate=new[:10],
                                        decisions=result["decisions"], flips=flips))
    require(not labels and len(exports) == manifest["cases"], "Incomplete coverage")
    for section in [*totals.values(), dict(enumerate(controls))]:
        for counts in section.values():
            n = counts["queries_with_pairs"]
            counts["macro_delta"] = counts.pop("macro_sum", 0) / n if n else None
    output.mkdir(mode=0o700)
    shuffles = [totals["all"]["SHUFFLED"], *controls]
    (output / "controls.json").write_text(json.dumps(shuffles, indent=2), encoding="utf-8")
    (output / "summary.json").write_text(json.dumps(totals, indent=2), encoding="utf-8")
    for name, data in (("changes", changed), ("scoring", exports)):
        with (output / (name + ".jsonl")).open("x", encoding="utf-8") as stream:
            for row in data:
                print(json.dumps(row), file=stream)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("directory", "corpus", "judgments", "output"):
        parser.add_argument(arg, type=Path)
    args = parser.parse_args()
    evaluate(args.directory, args.corpus, args.judgments, args.output)
