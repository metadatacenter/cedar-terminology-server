"""Evaluate distinct ontology order separately from the exact source and IRI row."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import statistics

from check_replay import require, rows
from context_evaluation import cluster_delta
from evidence_coverage import digest

MODES = ("FIELD", "NAMES", "SOURCES", "FULL", "SINGLE", "REPEAT", "NEAR", "FOCUSED", "FOCUSED_NEAR")


def ranks(group, order, target):
    require(sorted(order) == list(range(len(group))), "Changed source membership")
    names, previous = {}, {}
    for i, j in enumerate(order):
        member = group[j]
        source = member["source"]
        require(previous.get(source, -1) < j, "Inverted members of one source")
        previous[source] = j
        if member["obsolete"] or member["imported"] or member["match"] == "identifier":
            require(i == j, "Moved protected member")
        if not member["obsolete"]:
            names.setdefault(source, len(names)+1)
    return names[group[target]["source"]], order.index(target)+1


def measure(before, after):
    old, new = before[0], after[0]
    return Counter(cases=1, before=int(old == 1), after=int(new == 1), gain=int(new == 1 < old),
                   loss=int(old == 1 < new), top3_before=int(old <= 3), top3_after=int(new <= 3),
                   exact_before=int(before[1] == 1), exact_after=int(after[1] == 1),
                   up=int(new < old), down=int(new > old), rr_before=1/old, rr_after=1/new)


def evaluate(capture, cases, replay, dest):
    meta = json.loads((cases/"manifest.json").read_text())
    record = json.loads((replay/"manifest.json").read_text())
    for path, expected in [(cases/"manifest.json", record["cases"]), (replay/"results.jsonl", record["results"]),
                           (capture/"members.jsonl", meta["members"]), (capture/"refined-trace.jsonl", meta["trace"]),
                           (cases/"inputs.jsonl", meta["inputs"]), (cases/"targets.jsonl", meta["targets"])]:
        require(digest(path) == expected, "Mismatched " + path.name)
    totals = defaultdict(lambda: defaultdict(Counter))
    per_query, by_target = defaultdict(lambda: defaultdict(list)), defaultdict(lambda: defaultdict(list))
    seen, changes, stress = set(), [], Counter()
    for batch, truth, raw, trace, result in zip(rows(cases/"inputs.jsonl"), rows(cases/"targets.jsonl"),
            rows(capture/"members.jsonl"), rows(capture/"refined-trace.jsonl"), rows(replay/"results.jsonl"), strict=True):
        qid = result["id"]
        require(qid == batch["id"] == truth["id"] == raw["id"] == trace["id"] and qid not in seen, "Wrong query")
        seen.add(qid)
        labels = {s["position"]: s["group"]["label"] for s in trace["candidate"]}
        groups = raw["groups"]
        expected = {pos for pos, group in enumerate(groups, 1)
                    if len({r["source"] for r in group if not r["obsolete"]}) > 1}
        require({s["position"] for s in result["stress"]} == expected and len(result["stress"]) == len(expected),
                "Not all multi-source groups covered")
        stress.update(queries=1, groups=len(groups), multi=len(expected), multi_queries=int(bool(expected)))
        for kind in ("specimen", "equipment"):
            moved = sum(s[kind] != 0 for s in result["stress"])
            stress[kind+"_groups"] += moved
            stress[kind+"_queries"] += bool(moved)
        for test, key, trial in zip(batch["tests"], truth["keys"], result["trials"], strict=True):
            pos = test["position"]
            group = groups[pos-1]
            require(pos in expected and set(trial["orders"]) == set(MODES), "Wrong source trial")
            require(len(trial["controls"]) == meta["repeats"], "Incomplete controls")
            orders = {**trial["orders"], **{f"control{i}": o for i, o in enumerate(trial["controls"])}}
            peer = batch["items"][test["context"]]
            counts = Counter(s.upper() for s in peer["sources"])
            for target in key["indices"]:
                before = ranks(group, list(range(len(group))), target)
                choice = group[target]
                identity = (choice["source"], choice["iri"], choice["version"])
                kind = key["kind"]
                sections = [kind]
                if max(counts.values(), default=0) >= 2:
                    sections.append(kind + "/repeated")
                    if counts[choice["source"].upper()] < 2:
                        sections.append(kind + "/different")
                for mode, order in orders.items():
                    after = ranks(group, order, target)
                    score = measure(before, after)
                    for section in sections:
                        totals[section][mode].update(score)
                        if mode in MODES:
                            delta = score["gain"] - score["loss"]
                            per_query[section, mode][qid].append(delta)
                            by_target[section, mode][identity].append(delta)
                    if mode in MODES and before != after:
                        changes.append(dict(id=qid, query=batch["query"], label=labels[pos], kind=kind, mode=mode,
                                            old=group[0]["source"], new=group[order[0]]["source"],
                                            target=choice["source"], before=before, after=after))
    require(len(seen) == meta["cases"], "Missing cases")
    for (section, mode), groups in per_query.items():
        a = totals[section][mode]
        a.update(queries=len(groups), distinct_targets=len(by_target[section, mode]))
        a["mrr_before"] = a.pop("rr_before")/a["cases"]
        a["mrr_after"] = a.pop("rr_after")/a["cases"]
        a["target_macro_delta"] = statistics.mean(statistics.mean(v) for v in by_target[section, mode].values())
        a["query_delta"] = cluster_delta(groups)
        if mode == record["control"]:
            values = [totals[section][f"control{i}"]["after"] for i in range(meta["repeats"])]
            a["shuffled"] = dict(mean=statistics.mean(values), low=min(values), high=max(values))
    dest.mkdir(mode=0o700)
    (dest/"summary.json").write_text(json.dumps(dict(results=totals, stress=stress, control=record["control"]), indent=2))
    with (dest/"changes.jsonl").open("x") as stream:
        for item in changes:
            print(json.dumps(item), file=stream)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("capture", "cases", "replay", "dest"):
        parser.add_argument(arg, type=Path)
    evaluate(**vars(parser.parse_args()))
