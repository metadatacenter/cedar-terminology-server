"""Reconcile local allowlisted and unrestricted historical denominators."""
import collections
import json
from pathlib import Path
import sys

from benchmark import compare, displayed, golden, quantiles, rank


def scoped(work):
    allowed = set((work / "allowed.txt").read_text().splitlines())
    tasks = json.loads((work / "tasks.json").read_text())
    groups = json.loads((work / "groups.json").read_text())
    runs, latency = {}, {}
    for name in ("base", "repair"):
        with (work / ("served-" + name + ".jsonl")).open() as f:
            rows = list(map(json.loads, f))
        if [r["request"]["query"] for r in rows] != [
                json.loads(line)["query"] for line in (work / "requests.jsonl").read_text().splitlines()]:
            raise ValueError("incomplete run")
        latency[name] = quantiles([r["ms"] for r in rows[5:]], [.5, .95, .99])
        runs[name] = {r["request"]["query"]: r["results"] for r in rows}
    result = dict(sources=len(allowed), latency_ms=latency, golden={k: golden(r) for k, r in runs.items()})
    for kind in ("class", "branch"):
        scored = []
        for t in tasks:
            if t["kind"] != kind or t["exclusion"]:
                continue
            q = t["query"]
            sources = {h["acronym"] for h in groups[q] if kind == "class" or h["has_children"]} & allowed
            category = "excluded" if t["source"] not in allowed else "single" if len(sources) < 2 else "retained"
            row = dict(query=q, category=category)
            for name, run in runs.items():
                hits, _ = displayed(run[q][kind], t)
                if any(a not in allowed for a, i, v in hits):
                    raise ValueError("allowlist violation")
                row[name] = rank(hits, (t["source"], t["iri"], t["version"]))
            scored.append(row)
        result[kind] = dict(coverage=collections.Counter(r["category"] for r in scored),
                            original=compare(scored, runs, "base"),
                            retained=compare([r for r in scored if r["category"] == "retained"], runs, "base"))
    return result


if __name__ == "__main__":
    print(json.dumps(scoped(Path(sys.argv[1])), indent=2))
