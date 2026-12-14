"""Score contextual rankings against private proxies and distinct synthetic scenarios."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import random
import statistics

from check_replay import require, rows
from evidence_coverage import digest

MODES = ("field", "template", "both")


def measure(order, key, size):
    base = list(range(1, size+1))
    require(sorted(order) == base and order[:1] == base[:1], "Bad permutation or changed winner")
    counts = Counter(cases=1, moved5=int(order[:5] != base[:5]), moved10=int(order[:10] != base[:10]))
    targets = key["ranks"]
    if key["kind"] == "scenario":
        a, b = targets
        counts.update(before=int(a < b), after=int(order.index(a) < order.index(b)))
    elif targets:
        before, after = min(targets), min(order.index(t)+1 for t in targets)
        counts.update(up=int(after < before), down=int(after > before),
                      rr_before=1/before, rr_after=1/after, protected=int(before == 1))
        for k in (3, 5, 10):
            counts.update({f"hit{k}_before": int(before <= k), f"hit{k}_after": int(after <= k),
                           f"gain{k}": int(after <= k < before), f"loss{k}": int(before <= k < after)})
    return counts


def cluster_delta(groups):
    """Paired change in success rate, equal weight per query, resampling queries."""
    values = [sum(scores)/len(scores) for scores in groups.values()]
    if not values:
        return None
    rng = random.Random(1412)
    samples = sorted(sum(rng.choices(values, k=len(values)))/len(values) for _ in range(2000))
    return dict(mean=statistics.mean(values), low=samples[49], high=samples[1949])


def evaluate(cases, replay, dest):
    metadata = json.loads((cases/"manifest.json").read_text())
    proof = json.loads((replay/"manifest.json").read_text())
    for path, expected in [(cases/"manifest.json", proof["cases"]), (replay/"results.jsonl", proof["results"]),
                           (cases/"targets.jsonl", metadata["targets"]), (cases/"inputs.jsonl", metadata["inputs"])]:
        require(digest(path) == expected, "Mismatched " + path.name)
    summary, seen = defaultdict(lambda: defaultdict(Counter)), set()
    clusters = defaultdict(lambda: defaultdict(list))
    changes = []
    for row, result in zip(rows(cases/"targets.jsonl"), rows(replay/"results.jsonl"), strict=True):
        qid, labels = row["id"], row["labels"]
        require(result["id"] == qid and qid not in seen, "Misaligned results")
        seen.add(qid)
        targets_by_kind = defaultdict(set)
        for key in row["keys"]:
            targets_by_kind[key["kind"]].add(tuple(key["ranks"]))
        for idx, (key, output) in enumerate(zip(row["keys"], result["results"], strict=True)):
            kind = key["kind"]
            sections = [kind]
            real = kind in ("authored", "recorded")
            require(len(output["controls"]) == (metadata["repeats"] if real else 0), "Missing controls")
            if real:
                sections += ["historical", kind + ("/echo" if key["echo"] else "/no_echo")]
                if len(targets_by_kind[kind]) > 1:
                    sections.extend(["historical/contrasts", kind + "/contrasts"])
                if not key["echo"]:
                    sections.append("historical/no_echo")
            orders = {mode: output[mode]["order"] for mode in MODES}
            orders.update({f"shuffle{i}": o for i, o in enumerate(output["controls"])})
            for mode, order in orders.items():
                scores = measure(order, key, len(labels))
                for section in sections:
                    summary[section][mode].update(scores)
                    if real:
                        clusters[section, mode][qid].append(scores["gain5"] - scores["loss5"])
                if mode == "both" and (scores["up"] or scores["down"] or kind == "scenario"):
                    targets = [(labels[t-1], t, order.index(t)+1) for t in key["ranks"]]
                    changes.append(dict(id=qid, query=row["query"], index=idx, kind=kind, echo=key["echo"],
                                        targets=targets, before=labels[:5], after=[labels[i-1] for i in order[:5]]))
    require(len(seen) == metadata["queries"], "Missing query")
    for (section, mode), groups in clusters.items():
        counts = summary[section][mode]
        counts["queries"] = len(groups)
        if mode in MODES:
            counts["query_delta5"] = cluster_delta(groups)
        counts["mrr_before"] = counts.pop("rr_before")/counts["cases"]
        counts["mrr_after"] = counts.pop("rr_after")/counts["cases"]
    dest.mkdir(mode=0o700)
    (dest/"summary.json").write_text(json.dumps(summary, indent=2))
    with (dest/"changes.jsonl").open("x") as stream:
        for item in changes:
            print(json.dumps(item), file=stream)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    for key in ("cases", "replay", "dest"):
        p.add_argument(key, type=Path)
    evaluate(**vars(p.parse_args()))
