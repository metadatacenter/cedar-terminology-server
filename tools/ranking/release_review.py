"""Compare identically scoped picker replays. Output contains private historical choices."""
import collections
import json
from pathlib import Path
import statistics
import sys

from benchmark import compare, displayed, paired, rank


def summarize(rows, names):
    scores = compare(rows, names, names[0])
    for name in names:
        leaders = collections.Counter()
        by_source = collections.defaultdict(list)
        widths = []
        for row in rows:
            first = row["leaders"][name]
            if first:
                leaders[first[0]] += 1
            widths.append(len(set(first)))
            by_source[row["source"]].append(0 < row[name] <= 3)
        scores[name].update(
            first_by_source=leaders, mean_distinct_top3=statistics.mean(widths),
            source_macro_top3=statistics.mean(statistics.mean(v) for v in by_source.values()),
            first_hhi=sum((n / leaders.total()) ** 2 for n in leaders.values()))
    comparisons = {}
    for before, after in zip(names, names[1:]):
        comparisons[after] = paired(rows, before, after)
    losses = [r for r in rows if 0 < r[names[0]] <= 3 and not 0 < r[names[-1]] <= 3]
    return dict(scores=scores, incremental=comparisons, losses=losses)


def review(work, paths):
    allowed = set((work / "allowed.txt").read_text().splitlines())
    tasks = json.loads((work / "tasks.json").read_text())
    groups = json.loads((work / "groups.json").read_text())
    runs = {}
    for path in paths:
        with path.open() as f:
            rows = list(map(json.loads, f))
        if not runs:
            requests = [r["request"] for r in rows]
        if path.stem in runs or [r["request"] for r in rows] != requests:
            raise ValueError("duplicate run name or mismatched requests")
        runs[path.stem] = {r["request"]["query"]: r["results"] for r in rows}
        if len(runs[path.stem]) != len(rows):
            raise ValueError("expected one request per query")
    if len(runs) < 2:
        raise ValueError("supply baseline and at least one candidate")
    out = {}
    for kind in ("class", "branch"):
        scored = []
        for t in tasks:
            if t["kind"] != kind or t["exclusion"] or t["source"] not in allowed:
                continue
            q = t["query"]
            if len({h["acronym"] for h in groups[q] if kind == "class" or h["has_children"]} & allowed) < 2:
                continue
            target = (t["source"], t["iri"], t["version"])
            row = dict(query=q, source=t["source"], target=target, leaders={})
            for name, run in runs.items():
                hits, _ = displayed(run[q][kind], t)
                if any(a not in allowed for a, i, v in hits):
                    raise ValueError("allowlist violation")
                row[name] = rank(hits, target)
                row["leaders"][name] = [h[0] for h in hits[:3]]
            scored.append(row)
        out[kind] = summarize(scored, list(runs))
    return out


if __name__ == "__main__":
    print(json.dumps(review(Path(sys.argv[1]), list(map(Path, sys.argv[2:]))), indent=2))
