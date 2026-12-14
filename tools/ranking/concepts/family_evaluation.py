"""Compare the frozen five-row rule with server order and other families' sibling profiles."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path

from family_cases import bucket, digest, require, rows, token
from family_metrics import summarize

MODE = "FOCUSED_NEAR"


def predictions(plan, capture, cases, replay, *, historical=False):
    meta = json.loads((cases/"manifest.json").read_text())
    identity = json.loads((plan/"manifest.json").read_text())
    run = json.loads((replay/"manifest.json").read_text())
    require(run["control"] == MODE and run["cases"] == digest(cases/"manifest.json")
            and run["results"] == digest(replay/"results.jsonl"), "Wrong source replay")
    require(meta["snapshot"] == identity["snapshot"] and
            digest(plan/"families.json") == identity["families"], "Wrong family assignment")
    lookup = json.loads((plan/"families.json").read_text())
    exposed = {f for fs in lookup.values() for f in fs}
    if historical:
        require(meta["trace"] == identity["development_trace"] and
                meta["evidence"] == identity["development_evidence"], "Wrong development cases")
    else:
        require(meta["plan"] == digest(plan/"manifest.json"), "Mismatched family plan")
    for path, key in [(capture/"members.jsonl", "members"), (cases/"inputs.jsonl", "inputs"),
                      (cases/"targets.jsonl", "targets")]:
        require(digest(path) == meta[key], "Changed " + key)
    ids = set()
    for batch, answers, data, result in zip(rows(cases/"inputs.jsonl"), rows(cases/"targets.jsonl"),
                                           rows(capture/"members.jsonl"), rows(replay/"results.jsonl"), strict=True):
        qid = batch["id"]
        require(qid == answers["id"] == data["id"] == result["id"] and qid not in ids, "Unaligned query")
        ids.add(qid)
        for j, (test, key, trial) in enumerate(zip(batch["tests"], answers["keys"], result["trials"], strict=True)):
            item = batch["items"][test["context"]]
            if historical:
                if key["kind"] != "authored":
                    continue
                match = lookup[token(item["template"])]
                require(len(match) == 1, "Ambiguous historical family")
                family = match[0]
            else:
                family = key["family"]
                require(family not in exposed, "Development family in holdout")
            pos = test["position"]
            group = data["groups"][pos-1]
            order = trial["orders"][MODE]
            require(sorted(order) == list(range(len(group))), "Invalid ranking permutation")
            require(len(trial["controls"]) == len(item["swaps"]), "Missing controls")
            controls = [] if historical else [group[c[0]]["source"].upper() for c in trial["controls"]]
            n = 0 if historical else key["prior_count"]
            require(0 <= n <= len(controls), "Invalid reference count")
            for i in key["indices"]:
                yield dict(id=f"{qid}/{j}/{i}", family=family, group=f"{qid}/{pos}",
                           target=group[i]["source"].upper(), baseline=group[0]["source"].upper(),
                           predicted=group[order[0]]["source"].upper(), votes=tuple(sorted(item["sources"])),
                           new_author=key.get("new_author"), echo=key.get("echo"),
                           exact_before=i == 0, exact_after=i == order[0],
                           prior=controls[:n], cross=controls[n:], rank_before=i+1, rank_after=order.index(i)+1)
    require(len(ids) == meta["cases"], "Incomplete source replay")


def match(records, *, same_count=False):
    """The frozen rule uses only the group and votes. Reuse predictions on that exact group."""
    pool = defaultdict(lambda: defaultdict(dict))

    def block(row):
        return row["group"], bucket(row["votes"]) if same_count else None

    for r in records:
        by_votes = pool[block(r)][r["family"]]
        require(by_votes.setdefault(r["votes"], r["predicted"]) == r["predicted"], "Non-deterministic rule")
    for r in records:
        controls = []
        for f, profiles in sorted(pool[block(r)].items()):
            if f != r["family"]:
                # Select one profile per family independently of the chosen source and the predictions.
                votes = min(profiles, key=lambda v: token([r["group"], f, v]))
                controls.append(profiles[votes])
        yield dict(r, controls=controls)


def disagreements(records):
    """Which identical search groups have different saved ontologies across families?"""
    groups = defaultdict(list)
    for r in records:
        groups[r["group"]].append(r)
    return [r for group in groups.values()
            if len({r["family"] for r in group}) > 1 and len({r["target"] for r in group}) > 1
            for r in group]


def evaluate(records, historical=False, draws=5000):
    report = summarize(match(records), draws=draws)
    report["exact_row"] = dict(before=sum(r["exact_before"] for r in records),
                               after=sum(r["exact_after"] for r in records))
    report["rank_changes"] = dict(improved=sum(r["rank_after"] < r["rank_before"] for r in records),
                                  worsened=sum(r["rank_after"] > r["rank_before"] for r in records))
    differing = disagreements(records)
    report["disagreements"] = summarize(match(differing), draws=draws)
    report["disagreements"]["target_in_votes"] = sum(r["target"] in r["votes"] for r in differing)
    report["same_count"] = summarize(match(records, same_count=True), draws=draws)["controls"]
    if not historical:
        matched = list(match(records))
        for name, donors in [("cross_query_pool", lambda r: r["cross"]),
                             ("development_only", lambda r: r["prior"]),
                             ("expanded", lambda r: r["prior"] + r["controls"])]:
            report[name] = summarize([dict(r, controls=donors(r)) for r in matched], draws=draws)["controls"]
        gains = Counter(r["target"] for r in records if r["predicted"] == r["target"] != r["baseline"])
        largest = min(gains, key=lambda k: (-gains[k], k), default=None)
        report["largest_source_gains"] = gains[largest]
        for name, keep in [
            ("new_creator", lambda r: r["new_author"]),
            ("no_peer_copy", lambda r: not r["echo"]),
            ("new_creator_no_copy", lambda r: r["new_author"] and not r["echo"]),
            ("without_largest_gain_source", lambda r: r["target"] != largest),
        ]:
            subset = [r for r in records if keep(r)]
            report[name] = summarize(match(subset), draws=draws)["overall"]
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("plan", "capture", "cases", "replay", "output"):
        parser.add_argument(key, type=Path)
    parser.add_argument("--historical", action="store_true")
    args = parser.parse_args()
    records = list(predictions(args.plan, args.capture, args.cases, args.replay, historical=args.historical))
    report = evaluate(records, args.historical)
    report["historical"] = args.historical
    report["replay"] = digest(args.replay/"manifest.json")
    report["plan"] = digest(args.plan/"manifest.json")
    with args.output.open("x") as out:
        json.dump(report, out, indent=2, allow_nan=False)
    print(report["counts"], report["overall"]["micro"])


if __name__ == "__main__":
    main()
