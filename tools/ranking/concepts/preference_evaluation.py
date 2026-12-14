"""Score frozen preference predictions against held-out choices after replay."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path

from family_evaluation import disagreements
from family_metrics import _paired_family_comparison, _compute_lofo_popularity, _validate_rows
from preference_cases import digest, fold, require, rows
from source_evaluation import measure, ranks

POLICIES = {"single": (1, 5), "confirmed": (2, 5), "deep": (1, None)}


def audit(group, decision, minimum, depth):
    """Verify every permutation, including groups without judgments."""
    order = decision["order"]
    require(len(order) == len(group) and order, "Wrong order size")
    pick = order[0]
    require(0 <= pick < len(group) and order == [pick] + [i for i in range(len(group)) if i != pick],
            "Expected at most one stable promotion")
    require(bool(pick) == (decision["reason"] == "promoted"), "Inconsistent reason")
    if pick:
        require((depth is None or pick < depth) and minimum <= decision["supporters"] <= decision["families"],
                "Unsupported promotion")
        require(all(r["version"] and r["match"] and not r["identifier"] for r in group)
                and len({r["match"] for r in group}) == 1, "Unprotected group")
        require(all(r["defining"] and not r["obsolete"] for r in group[:pick+1]), "Crossed source boundary")
        source = group[pick]["source"].upper()
        require(source == decision["winner"].upper() and source not in {r["source"].upper() for r in group[:pick]},
                "Inverted a source")


def compare(sample, name, baseline="baseline", draws=5000):
    results = Counter()
    by_family, by_group = defaultdict(list), defaultdict(list)
    for r in sample:
        old, new = r[baseline], r[name]
        results.update(measure(old, new))
        pair = (int(new[0] == 1), int(old[0] == 1))
        by_family[r["family"]].append(pair)
        by_group[r["group"]].append(pair)
    paired = _paired_family_comparison(by_family, seed=42, draws=draws, include_lofo=True)
    labels = _paired_family_comparison(by_group, seed=42, draws=draws)
    return dict(counts=results, families=len(by_family), labels=len(by_group),
                delta=paired["micro"]["delta"], family_ci=paired["micro"]["ci95_delta"],
                label_ci=labels["micro"]["ci95_delta"], equal_family=paired["equal_family"],
                omit_family=paired["leave_one_family_out"])


def comparison(sample, draws=5000):
    output = {name: compare(sample, name, draws=draws) for name in POLICIES}
    if not sample:
        return output
    cohorts = {
        "new_creator": [r for r in sample if r["new_author"]],
        "any_evidence": [r for r in sample if r["families"]],
        "leader": [r for r in sample if r["winner"]],
        "multiple_supporters": [r for r in sample if r["supporters"] >= 2],
    }
    if sample[0]["new_author"] is None:
        del cohorts["new_creator"]
    cohorts["contested"] = disagreements(sample)
    for key, records in cohorts.items():
        output[key] = compare(records, "single", draws=draws)
    # This comparison reconstructs the earlier retrospective coverage set only after ranking.
    previous = _compute_lofo_popularity(_validate_rows([
        dict(id=str(i), family=r["family"], group=r["group"], target=r["target"],
             baseline=r["first"], predicted=r["first"], controls=[]) for i, r in enumerate(sample)]))
    old = [sample[int(r.id)] for r, _, _, covered, _ in previous if covered]
    output["previous_coverage"] = compare(old, "single", draws=draws)
    output["previous_coverage"]["retrospective_correct"] = sum(
        p == r.target for r, p, _, covered, _ in previous if covered)
    output["leader_correct"] = sum(r["winner"] == r["target"] for r in cohorts["leader"])
    output["reasons"] = Counter(r["reason"] for r in sample)
    output["sibling"] = compare(sample, "sibling", draws=draws)
    output["vs_sibling"] = compare(sample, "single", "sibling", draws)
    output["combined"] = compare(sample, "combined", draws=draws)
    output["combined_vs_sibling"] = compare(sample, "combined", "sibling", draws)
    return output


def scored(plan, replay):
    meta = json.loads((plan/"manifest.json").read_text())
    run = json.loads((replay/"manifest.json").read_text())
    require(run["plan"] == digest(plan/"manifest.json") and run["results"] == digest(replay/"results.jsonl"),
            "Wrong replay")
    for key in ("groups", "targets", "training"):
        require(digest(plan/(key+".jsonl")) == meta[key], "Changed " + key)
    trained = {r["family"] for r in rows(plan/"training.jsonl")}
    index = meta["provenance"].get("fold")
    if index is not None:
        require(all(fold(f) != index for f in trained), "Training family in wrong fold")
    by_group = defaultdict(list)
    for r in rows(plan/"targets.jsonl"):
        require(r["family"] not in trained, "Family overlap")
        require(index is None or fold(r["family"]) == index, "Target family in wrong fold")
        by_group[r["id"]].append(r)
    sample, changed, seen = [], defaultdict(set), set()
    reasons = defaultdict(Counter)
    for g, result in zip(rows(plan/"groups.jsonl"), rows(replay/"results.jsonl"), strict=True):
        key, group = g["id"], g["rows"]
        require(key == result["id"] and key not in seen, "Misaligned group")
        seen.add(key)
        for name, settings in POLICIES.items():
            audit(group, result[name], *settings)
            reasons[name][result[name]["reason"]] += 1
            if result[name]["order"][0]:
                changed[name].add(key.rsplit("/", 1)[0])
        require(len(g["profiles"]) == len(result["siblings"]) == len(result["combined"]), "Missing profile")
        for votes, combined in zip(result["siblings"], result["combined"], strict=True):
            decision = result["single"]
            expected = decision["order"] if decision["reason"] in ("promoted", "already-first") else votes
            require(combined == expected, "Unexpected fallback")
        for t in by_group.pop(key, []):
            idx, family = t["index"], t["family"]
            require(0 <= idx < len(group) and not group[idx]["obsolete"], "Invalid target")
            members = [dict(r, imported=not r["defining"]) for r in group]
            decision = result["single"]
            record = dict(group=key, label=g["label"], family=family, new_author=t["new_author"],
                          target=group[idx]["source"].upper(), first=group[0]["source"].upper(),
                          reason=decision["reason"], families=decision["families"], supporters=decision["supporters"],
                          winner=decision["winner"].upper(), baseline=ranks(members, list(range(len(group))), idx))
            for name in POLICIES:
                record[name] = ranks(members, result[name]["order"], idx)
            record["sibling"] = ranks(members, result["siblings"][t["profile"]], idx)
            record["combined"] = ranks(members, result["combined"][t["profile"]], idx)
            sample.append(record)
    require(len(seen) == run["groups"] == meta["counts"]["replayed"] and not by_group
            and len(sample) == meta["counts"].get("identified", 0), "Incomplete scoring")
    return sample, dict(replay=digest(replay/"manifest.json"), coverage=meta["counts"], reasons=reasons,
                        changed_queries={n: len(changed[n]) for n in POLICIES})


def evaluate(plan, replay, output, folds=False):
    if folds:
        sample, summary, origins = [], {"folds": []}, set()
        for i in range(5):
            folder = plan/str(i)
            meta = json.loads((folder/"manifest.json").read_text())
            require(meta["provenance"]["fold"] == i, "Missing or swapped fold")
            origins.add((meta["capture"], meta["provenance"]["plan"], meta["provenance"]["isolated"]))
            subset, part = scored(folder, replay/str(i))
            part["counts"] = {k: compare(subset, k, draws=0)["counts"] for k in (*POLICIES, "sibling", "combined")}
            summary["folds"].append(part)
            sample.extend(subset)
        require(len(origins) == 1, "Folds from different studies")
    else:
        sample, summary = scored(plan, replay)
    summary["scores"] = comparison(sample)
    output.mkdir(mode=0o700)
    with (output/"cases.jsonl").open("x") as out:
        for record in sample:
            print(json.dumps(record), file=out)
    (output/"summary.json").write_text(json.dumps(summary, indent=2, allow_nan=False))
    print(summary["scores"]["single"]["counts"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("plan", "replay", "output"):
        parser.add_argument(key, type=Path)
    parser.add_argument("--folds", action="store_true")
    evaluate(**vars(parser.parse_args()))
