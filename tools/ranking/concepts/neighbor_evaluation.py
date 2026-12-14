"""Score sibling clues incrementally against an independently saved field/template replay."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import statistics

from check_replay import require, rows
from context_evaluation import cluster_delta, measure
from evidence_coverage import digest

MODES = ("names", "sources", "selected")


def paired(base, order, key):
    positions = {rank: i for i, rank in enumerate(base, 1)}
    require(sorted(base) == list(range(1, len(base)+1)), "Invalid contextual baseline")
    require(sorted(order) == sorted(base), "Invalid neighbor order")
    relative = [positions[r] for r in order]
    return measure(relative, dict(key, ranks=[positions[t] for t in key["ranks"]]), len(base))


def verify_controls(items, keys, repeats, match_counts=False):
    blocks = defaultdict(list)
    for i, (item, key) in enumerate(zip(items, keys, strict=True)):
        if key["kind"] in ("authored", "recorded"):
            repeated = sum(n >= 2 for n in Counter(item["sources"]).values()) if match_counts else None
            blocks[key["kind"], repeated].append(i)
            require(len(item["swaps"]) == repeats, "Wrong shuffle count")
        else:
            require(not item["swaps"], "Unexpected synthetic control")
    for indexes in blocks.values():
        for seed in range(repeats):
            require(sorted(items[i]["swaps"][seed] for i in indexes) == indexes, "Invalid permutation")


def evaluate(cases, prior, replay, dest):
    meta = json.loads((cases/"manifest.json").read_text())
    old = json.loads((prior/"manifest.json").read_text())
    new = json.loads((replay/"manifest.json").read_text())
    require(old["mode"] == "FULL" and new["mode"] in {
        "NEIGHBORS", "REPEATED", "REPEATED_WITH_NAMES", "REPEATED_NEAR", "REPEATED_ONE",
        "REPEATED_TWO", "REPEATED_THREE", "ANY_SOURCE"}, "Wrong comparison mode")
    require(old["cases"] == meta["parent"] and new["cases"] == digest(cases/"manifest.json"), "Wrong cases")
    for path, expected in [(prior/"results.jsonl", old["results"]), (replay/"results.jsonl", new["results"]),
                           (cases/"targets.jsonl", meta["targets"]), (cases/"inputs.jsonl", meta["inputs"])]:
        require(digest(path) == expected, "Changed " + path.name)
    summary = defaultdict(lambda: defaultdict(Counter))
    clusters = defaultdict(lambda: defaultdict(list))
    seen, changes = set(), []
    for row, inputs, previous, result in zip(rows(cases/"targets.jsonl"), rows(cases/"inputs.jsonl"),
                                             rows(prior/"results.jsonl"), rows(replay/"results.jsonl"), strict=True):
        qid, labels = row["id"], row["labels"]
        require(qid == inputs["id"] == result["id"] == previous["id"] and qid not in seen, "Case mismatch")
        seen.add(qid)
        verify_controls(inputs["items"], row["keys"], meta["repeats"], meta.get("match_counts", False))
        signatures = defaultdict(set)
        for item, entry in zip(inputs["items"], row["keys"], strict=True):
            signature = frozenset(src for src, n in Counter(item["sources"]).items() if n >= 2)
            signatures[entry["kind"], len(signature)].add(signature)
        pairs = zip(row["keys"], previous["results"], result["results"], strict=True)
        for i, (key, original, trial) in enumerate(pairs):
            base = trial["baseline"]["order"]
            require(original["both"] == trial["baseline"] and len(base) == len(labels), "Baseline mismatch")
            kind = key["kind"]
            sections = [kind]
            real = kind in ("authored", "recorded")
            if real:
                sections.append("historical")
                if not key["echo"] and not key["sibling_echo"]:
                    sections.append("no_echo")
                if key["sources"]:
                    sections.append("with_sources")
                if key["names"]:
                    sections.append("with_names")
                n_repeated = sum(n >= 2 for n in Counter(inputs["items"][i]["sources"]).values())
                if len(signatures[kind, n_repeated]) > 1:
                    sections.append("different_repeated_sources")
                if n_repeated:
                    sections.append("with_repeats")
            require(len(trial["controls"]) == (meta["repeats"] if real else 0), "Missing shuffles")
            orders = {mode: trial[mode]["order"] for mode in MODES}
            orders.update({f"shuffle{j}": o for j, o in enumerate(trial["controls"])})
            for mode, order in orders.items():
                counts = paired(base, order, key)
                for section in sections:
                    summary[section][mode].update(counts)
                    if real:
                        clusters[section, mode][qid].append(counts["gain5"]-counts["loss5"])
                if real and mode in MODES and (counts["up"] or counts["down"]):
                    changes.append(dict(id=qid, index=i, query=row["query"], kind=kind, mode=mode,
                                        before=[labels[j-1] for j in base[:5]], after=[labels[j-1] for j in order[:5]],
                                        targets=[(labels[r-1], base.index(r)+1, order.index(r)+1) for r in key["ranks"]]))
    require(len(seen) == meta["queries"], "Incomplete results")
    for (section, mode), by_query in clusters.items():
        scores = summary[section][mode]
        scores["queries"] = len(by_query)
        scores["mrr_before"] = scores.pop("rr_before")/scores["cases"]
        scores["mrr_after"] = scores.pop("rr_after")/scores["cases"]
        if mode in MODES:
            scores["delta5_by_query"] = cluster_delta(by_query)
        if mode == "selected":
            shuffles = [summary[section][f"shuffle{i}"]["hit5_after"] for i in range(meta["repeats"])]
            scores["control5"] = dict(mean=statistics.mean(shuffles), low=min(shuffles), high=max(shuffles))
    dest.mkdir(mode=0o700)
    (dest/"policy.json").write_text(json.dumps(new, indent=2))
    (dest/"summary.json").write_text(json.dumps(summary, indent=2))
    with (dest/"changes.jsonl").open("x") as stream:
        for item in changes:
            print(json.dumps(item), file=stream)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("cases", "prior", "replay", "dest"):
        parser.add_argument(arg, type=Path)
    evaluate(**vars(parser.parse_args()))
