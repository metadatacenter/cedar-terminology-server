"""Private offline inspection of actual Terms labels. Flags are review prompts only."""
import argparse
from collections import Counter
import json
from pathlib import Path
import re

from check_replay import rows, verify


def flags(query, scores):
    if not scores:
        return ["empty"]
    result = []
    for i, score in enumerate(scores[:5], 1):
        g = score["group"]
        label = g["label"].strip().lower()
        if g["identifier"] or label == query.lower():
            continue
        if label.isdecimal() and not query.isdecimal():
            result.append("number")
        if re.match(r"^(?:no|without|absence of|negative for)\b", label, re.I) and not label.startswith(query.lower()):
            result.append("possible negation")
        if g["obsolete"]:
            result.append("retired")
        if i < score["position"] and not g["exactAlias"] and query.lower() not in label:
            result.append("indirect promotion")
    return sorted(set(result))


def inspect(corpus, directory, scope):
    report = verify(directory, corpus, scope)
    if "refined" not in report["movement"]:
        raise ValueError("Rescore this archive with the refined ranker first")
    series = [rows(directory / (name + "-trace.jsonl")) for name in ("qualifiers", "refined")]
    out = []
    for query, v1, v2 in zip(rows(corpus), *series, strict=True):
        original = sorted(v1["candidate"], key=lambda x: x["position"])
        orders = [original, v1["candidate"], v2["candidate"]]
        labels = [[s["group"]["label"] for s in row[:10]] for row in orders]
        warnings = [flags(query["query"], row) for row in orders]
        changes = []
        for name, i, j in (("v1", 0, 1), ("refined", 0, 2), ("revision", 1, 2)):
            for k in (1, 5, 10):
                if labels[i][:k] != labels[j][:k]:
                    changes.append(f"{name}@{k}")
        out.append(dict(query=query["query"], category=query["category"], labels=labels,
                        flags=warnings, changes=changes, total=v2["totalLabels"], capped=v2["capped"]))
    return out


def summarize(cases):
    counts = Counter()
    for case in cases:
        counts["queries"] += 1
        counts.update(case["changes"])
        for variant, issues in zip(("baseline", "v1", "refined"), case["flags"]):
            counts.update(variant + " " + issue for issue in issues)
    return counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("capture", "corpus", "scope", "report"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    cases = inspect(args.corpus, args.capture, args.scope)
    write_report(cases, args.report)
    print(json.dumps({"all": summarize(cases), "by_category": {
        kind: summarize(c for c in cases if c["category"] == kind)
        for kind in sorted({case["category"] for case in cases})}}, indent=2))


def write_report(cases, report):
    template = Path(__file__).with_name("orders.html").read_text(encoding="utf-8")
    # Keep labels inert even if a source supplied markup or a script closing tag.
    data = json.dumps(cases, ensure_ascii=True).replace("<", r"\u003c")
    with report.open("x", encoding="utf-8") as f:
        f.write(template.replace("/*DATA*/", data))


if __name__ == "__main__":
    main()
