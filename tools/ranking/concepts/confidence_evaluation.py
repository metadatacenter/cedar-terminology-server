"""Audit paired replays before scoring their held-out source and identifier ranks."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path

from preference_cases import digest, require, rows
from preference_evaluation import audit, compare, scored
from source_evaluation import ranks

POLICIES = ("full", "plain", "position", "flat")
LEVELS = ("HIGH", "MEDIUM", "LOW", "NONE")


def verify_order(group, result):
    order = result["order"]
    require(result["confidence"] in LEVELS and len(order) == len(group), "Invalid confidence result")
    pick = order[0]
    require(0 <= pick < len(group), "Invalid winner")
    require(not pick or result["confidence"] != "NONE", "Abstention moved a source")
    require(bool(pick) == result["reason"].startswith("promoted-"), "Promotion reason mismatch")
    require(not pick or all(r["source"].strip() and r["iri"].strip() for r in group[:pick+1]),
            "Unknown source crossed")
    audit(group, dict(order=order, reason="promoted" if pick else "unchanged",
                      supporters=1, families=1, winner=group[pick]["source"]), 1, 5)


def assess(plan, previous, signals, replay):
    sample, _ = scored(plan, previous)
    old = iter(sample)
    meta = json.loads((signals/"manifest.json").read_text())
    run = json.loads((replay/"manifest.json").read_text())
    require(run["plan"] == meta["plan"] == digest(plan/"manifest.json")
            and run["signals"] == digest(signals/"manifest.json")
            and meta["signals"] == digest(signals/"signals.jsonl")
            and run["results"] == digest(replay/"results.jsonl"), "Changed inputs or predictions")
    targets = defaultdict(list)
    for target in rows(plan/"targets.jsonl"):
        targets[target["id"]].append(target)
    channels, movements, reasons = Counter(), Counter(), Counter()
    queries = defaultdict(set)
    for g, sig, previous_result, result in zip(rows(plan/"groups.jsonl"), rows(signals/"signals.jsonl"),
                                               rows(previous/"results.jsonl"), rows(replay/"results.jsonl"),
                                               strict=True):
        key = g["id"]
        require(key == sig["id"] == result["id"] == previous_result["id"], "Wrong group")
        group = [dict(r, defining=r["defining"] and not v["retired"], imported=not r["defining"] or v["retired"])
                 for r, v in zip(g["rows"], sig["values"], strict=True)]
        rich = result["rich"]["decision"]
        channel = result["rich"]["channel"]
        channels[channel] += 1
        audit(group, rich, 1, 5)
        require(len(result["profiles"]) == max(1, len(g["profiles"])), "Profile mismatch")
        for p in result["profiles"]:
            reasons[p["full"]["reason"]] += 1
            for name in POLICIES:
                verify_order(group, p[name])
        for name, order in [("single", previous_result["single"]["order"]), ("rich", rich["order"]),
                            *((k, result["profiles"][0][k]["order"]) for k in POLICIES)]:
            # Only the unprofiled workload has one unambiguous movement per group.
            if not g["profiles"] and order[0]:
                movements[name] += 1
                queries[name].add(key.rsplit("/", 1)[0])
        for t in targets.pop(key, []):
            r = next(old)
            i, idx = t["profile"], t["index"]
            require((r["group"], r["family"], r["target"]) == (key, t["family"], group[idx]["source"].upper())
                    and 0 <= i < len(g["profiles"]), "Target mismatch")
            p = result["profiles"][i]
            r.update(channel=channel, level=p["full"]["confidence"], evidence=p["full"]["reason"],
                     rich=ranks(group, rich["order"], idx))
            r["rich_combined"] = r["rich"] if rich["reason"] in ("promoted", "already-first") else r["sibling"]
            for name in POLICIES:
                r[name] = ranks(group, p[name]["order"], idx)
            r["moderate"] = r["full"] if r["level"] in ("HIGH", "MEDIUM") else r["baseline"]
            r["selected"] = group[p["full"]["order"][0]]["source"]
            r["previous"] = group[previous_result["combined"][i][0]]["source"]
    require(next(old, None) is None and not targets and sum(channels.values()) == run["groups"]
            == meta["counts"]["groups"], "Incomplete replay")
    return sample, dict(replay=digest(replay/"manifest.json"), channels=channels, reasons=reasons,
                        unprofiled_moves=movements, unprofiled_queries={k: len(v) for k, v in queries.items()})


def counts(sample):
    return {k: compare(sample, k, draws=0)["counts"]
            for k in ("single", "sibling", "combined", "rich", "rich_combined", *POLICIES, "moderate")}


def evaluate(plan, previous, signals, replay, output, folds=False):
    sample, splits, origins = [], [], set()
    for i in range(5 if folds else 1):
        sub = str(i) if folds else ""
        meta = json.loads((plan/sub/"manifest.json").read_text())
        prov = meta["provenance"]
        require(prov.get("fold") == (i if folds else None), "Incorrect fold")
        origins.add((meta["capture"], prov.get("plan"), prov.get("isolated")))
        cases, report = assess(plan/sub, previous/sub, signals/sub, replay/sub)
        report["counts"] = counts(cases)
        splits.append(report)
        sample.extend(cases)
    require(len(origins) == 1, "Mixed studies")
    totals = counts(sample)
    levels = {level: compare([r for r in sample if r["level"] == level], "full", draws=0)["counts"]
              for level in LEVELS}
    result = dict(splits=splits, counts=totals, levels=levels, channels=Counter(r["channel"] for r in sample),
                  reasons=Counter(r["evidence"] for r in sample),
                  versus_previous=compare(sample, "full", "combined"), versus_server=compare(sample, "full"))
    output.mkdir(mode=0o700)
    with (output/"cases.jsonl").open("x") as out:
        for record in sample:
            print(json.dumps(record), file=out)
    (output/"summary.json").write_text(json.dumps(result, indent=2, allow_nan=False))
    print(plan.name, {k: v.get("after", 0) for k, v in totals.items()}, result["channels"], flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("plan", "previous", "signals", "replay", "output"):
        parser.add_argument(key, type=Path)
    parser.add_argument("--folds", action="store_true")
    evaluate(**vars(parser.parse_args()))
