"""Private, offline sensitivity analysis using other choices in the same field."""
import collections
import json
from pathlib import Path
import sys

from benchmark import displayed, rank
from release_review import summarize



def peer_source(choices, target):
    # Remove every copy of this IRI, including mirrors. Never count the answer as a hint.
    peers = {s for s, i in choices if i != target and s}
    return next(iter(peers)) if len(peers) == 1 else None


def record_field(counts, kind, choices):
    for i, (source, iri) in enumerate(choices):
        for mode, other in (("all_peers", choices), ("preceding", choices[:i])):
            counts[mode, kind, source, iri][peer_source(other, iri)] += 1


def hints(archive):
    ops = Path(__file__).resolve().parents[3] / "cedar-development/ops"
    sys.path[:0] = [str(ops / d) for d in ("artifacts", "terminology")]
    from cedar_snapshot import Snapshot
    from cedar_ontology_usage import collect_constraints, acronym_of

    counts = collections.defaultdict(collections.Counter)
    for _, body in Snapshot(archive).artifacts(["template", "element"]):
        records = []
        collect_constraints(json.loads(body), records, {})
        for rec in records:
            for key, kind in (("classes", "class"), ("branches", "branch")):
                choices = []
                for value in rec["valueConstraints"][key]:
                    if not isinstance(value, dict) or not value.get("uri"):
                        continue
                    ref = value.get("acronym") if kind == "branch" else None
                    source = acronym_of(ref or value.get("source"))
                    if source:
                        choices.append((source, value["uri"]))
                record_field(counts, kind, choices)
    return counts


def move_first(hits, hint, limit):
    """Move only the first peer from the window. Preserve every other row in order."""
    if hint:
        for i, hit in enumerate(hits[:limit]):
            if hit[0] == hint:
                return [hit] + hits[:i] + hits[i+1:]
    return hits


def run(work, replay, contexts, mode):
    allowed = set((work / "allowed.txt").read_text().splitlines())
    groups = json.loads((work / "groups.json").read_text())
    tasks = json.loads((work / "tasks.json").read_text())
    with replay.open() as f:
        records = list(map(json.loads, f))
    runs = {r["request"]["query"]: r["results"] for r in records}
    if len(runs) != len(records):
        raise ValueError("duplicate query")
    results = {}
    for kind in ("class", "branch"):
        rows, coverage = [], collections.Counter()
        for t in tasks:
            if t["kind"] != kind or t["exclusion"] or t["source"] not in allowed:
                continue
            q = t["query"]
            if len({h["acronym"] for h in groups[q] if kind == "class" or h["has_children"]} & allowed) < 2:
                continue
            target = t["source"], t["iri"], t["version"]
            hits, _ = displayed(runs[q][kind], t)
            if any(a not in allowed for a, _, _ in hits):
                raise ValueError("unexpected source")
            observed = contexts[mode, kind, *target[:2]]
            if not observed:
                raise ValueError("historical choice absent from archive")
            # Give each target one vote. Abstain on disagreement or incomplete evidence.
            hint = next(iter(observed)) if len(observed) == 1 else None
            if hint not in allowed:
                hint = None
            coverage["hint" if hint else "abstained"] += 1
            row = dict(query=q, source=t["source"], target=target, hint=hint, leaders={})
            for name, limit in (("current", 0), ("inside_three", 3), ("inside_five", 5)):
                ordered = move_first(hits, hint, limit)
                row[name] = rank(ordered, target)
                row["leaders"][name] = [h[0] for h in ordered[:3]]
            rows.append(row)
        summary = summarize(rows, ["current", "inside_three", "inside_five"])
        summary["coverage"] = coverage
        summary["changes"] = [r for r in rows if r["leaders"]["current"] != r["leaders"]["inside_five"]]
        results[kind] = summary
    return results


if __name__ == "__main__":
    work, replay, archive = map(Path, sys.argv[1:])
    contexts = hints(archive)
    print(json.dumps({mode: run(work, replay, contexts, mode)
                      for mode in ("preceding", "all_peers")}, indent=2))
