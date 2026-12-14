"""Count source matches on the actual historical IRIs. Never send answer IRIs to the ranker."""
from collections import Counter, defaultdict
import argparse
import json
from pathlib import Path

from check_replay import require, rows
from context_harvest import Snapshot, harvest, index, digest


def defining_hits(iris, sources, groups):
    """Separate whole label matches from a defining member of the actual historical answer."""
    exact, grouped = set(), set()
    for rank, members in groups.items():
        if not any(m["iri"] in iris for m in members):
            continue
        for m in members:
            if m["defining"] and m["source"].upper() in sources:
                grouped.add(rank)
                if m["iri"] in iris:
                    exact.add(rank)
    return exact, grouped


def coverage(snapshot, capture, cases, prior, replay=None):
    meta = json.loads((cases/"manifest.json").read_text())
    previous = json.loads((prior/"manifest.json").read_text())
    require(meta["parent"] == previous["cases"] and previous["mode"] == "FULL", "Wrong baseline")
    for path, expected in [(snapshot, meta["snapshot"]), (prior/"results.jsonl", previous["results"]),
                           (cases/"targets.jsonl", meta["targets"]), (cases/"inputs.jsonl", meta["inputs"]),
                           (capture/"refined-trace.jsonl", meta["trace"]), (capture/"evidence.jsonl", meta["evidence"])]:
        require(digest(path) == expected, "Changed " + path.name)
    outcomes = {}
    if replay:
        manifest = json.loads((replay/"manifest.json").read_text())
        require(manifest["cases"] == digest(cases/"manifest.json") and manifest["mode"] == "REPEATED"
                and manifest["results"] == digest(replay/"results.jsonl"), "Wrong source replay")
        outcomes = {row["id"]: row["results"] for row in rows(replay/"results.jsonl")}
        require(len(outcomes) == meta["queries"], "Incomplete replay")
    cohorts = defaultdict(set)
    pools = index(capture)
    targets, _ = harvest(Snapshot(snapshot), pools)
    totals = defaultdict(Counter)
    for inputs, truth, baseline, trace, evidence in zip(
            rows(cases/"inputs.jsonl"), rows(cases/"targets.jsonl"), rows(prior/"results.jsonl"),
            rows(capture/"refined-trace.jsonl"), rows(capture/"evidence.jsonl"), strict=True):
        qid = truth["id"]
        require(qid == inputs["id"] == trace["id"] == evidence["id"] == baseline["id"], "Mismatched query")
        groups = {rank: evidence["evidence"].get(str(score["position"]), [])
                  for rank, score in enumerate(trace["candidate"], 1)}
        for i, (item, key, result) in enumerate(zip(inputs["items"], truth["keys"], baseline["results"], strict=True)):
            if key["kind"] not in ("authored", "recorded"):
                continue
            iris = targets[key["kind"], item["field"], item["template"]]
            require({r for iri in iris for q, r in pools[iri] if q == qid} == set(key["ranks"]), "Wrong targets")
            order = result["both"]["order"]
            best = min(order.index(r)+1 for r in key["ranks"])
            exact, grouped = defining_hits(iris, set(item["sources"]), groups)
            counts = Counter(cases=1, with_sources=int(bool(item["sources"])),
                             exact=int(bool(exact)), group=int(bool(grouped)))
            if best > 5:
                counts.update(missed=1, exact_missed=int(bool(exact)), group_missed=int(bool(grouped)),
                              exact_near=int(bool(exact.intersection(order[5:10]))),
                              group_near=int(bool(grouped.intersection(order[5:10]))))
            if replay:
                selected = outcomes[qid][i]["selected"]["order"]
                gain = set(selected[:5]).intersection(key["ranks"])
                if best > 5 and gain:
                    repeated = {s for s, n in Counter(item["sources"]).items() if n >= 2}
                    direct, _ = defining_hits(iris, repeated, groups)
                    counts.update(gains=1, exact_gains=int(bool(gain & direct)), deep_gains=int(best > 20))
                    cohorts["gain_templates"].add(item["template"])
                    cohorts["gain_queries"].add(qid)
            totals[key["kind"]].update(counts)
            totals["all"].update(counts)
    totals["all"].update({key: len(values) for key, values in cohorts.items()})
    return totals


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("snapshot", "capture", "cases", "prior"):
        parser.add_argument(arg, type=Path)
    parser.add_argument("--replay", type=Path)
    print(json.dumps(coverage(**vars(parser.parse_args())), indent=2))
