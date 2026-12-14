"""Freeze family-disjoint source history, candidate groups and separate authored judgments."""
import argparse
from collections import Counter, defaultdict
from datetime import datetime
import json
from pathlib import Path

from family_cases import Snapshot, candidates, choices, components, digest, identify, require, rows, signature, token


def fixed(plan):
    meta = json.loads((plan/"manifest.json").read_text())
    for name in ("families.json", "choices.jsonl", "queries.jsonl"):
        require(digest(plan/name) == meta[name.split(".")[0]], "Changed " + name)
    exposed = {family for cohort in json.loads((plan/"families.json").read_text()).values() for family in cohort}
    records = list(rows(plan/"choices.jsonl"))
    require(all((r["family"] in exposed) == r["seen"] for r in records), "Inconsistent family partition")
    return records, dict(plan=digest(plan/"manifest.json"), corpus=meta["queries"], snapshot=meta["snapshot"])


def temporal(earlier, later):
    """Train exclusively on the earlier snapshot. Exclude anything linked across snapshots."""
    before = [digest(p) for p in (earlier, later)]
    old, new = [Snapshot(p).header()[0] for p in (earlier, later)]
    require(old["deployment"] == new["deployment"] and old["server"] == new["server"] and
            datetime.fromisoformat(old["fetchedAt"]) < datetime.fromisoformat(new["startedAt"]),
            "Expected non-overlapping snapshots in chronological order from one server")
    keys, data, authors = [], [], []
    for path in (earlier, later):
        for _, body in Snapshot(path).artifacts(["template"]):
            doc = json.loads(body)
            keys.append(signature(doc))
            data.append(set(choices(doc)))
            authors.append(token(doc["pav:createdBy"]) if doc.get("pav:createdBy") else None)
        if path == earlier:
            cutoff = len(keys)
    require(before == [digest(p) for p in (earlier, later)] and before[0] != before[1], "Invalid snapshot pair")
    # Later bridges must never merge votes during fitting.
    train = components(keys[:cutoff])
    joint = components(keys)
    past = set(joint[:cutoff])
    creators = set(authors[:cutoff])
    shared = {f for a, f in zip(authors, joint) if not a or a in creators}
    records = []
    for i, items in enumerate(data):
        if i >= cutoff and joint[i] in past:
            continue
        family = train[i] if i < cutoff else joint[i]
        for query, iri, source, version, votes, echo in sorted(items):
            records.append(dict(query=query, family=str(family), seen=i < cutoff,
                                choice=[iri, source, version], votes=votes, echo=echo,
                                new_author=joint[i] not in shared))
    return records, dict(earlier=before[0], snapshot=before[1], new_families=len(set(joint)-past))


def partition(records):
    training, held = candidates(records, seen=True), candidates(records)
    families = {r["family"] for r in training}
    require(families.isdisjoint(r["family"] for r in held), "Leaked family")
    history = []
    for r in training:
        iri, source, version = r["choice"]
        if source and iri:
            history.append(dict(family=r["family"], label=r["query"], source=source, iri=iri, version=version))
    return history, held


def groups(capture, counts, broad):
    meta = json.loads((capture/"manifest.json").read_text())
    require(digest(capture/"members.jsonl") == meta["membersSha256"] and
            digest(capture/"evidence.jsonl") == meta["evidenceSha256"], "Changed capture")
    seen = set()
    for trace, batch, evidence in zip(rows(capture/"refined-trace.jsonl"), rows(capture/"members.jsonl"),
                                       rows(capture/"evidence.jsonl"), strict=True):
        qid = trace["id"]
        require(qid not in seen and all(trace[k] == batch[k] == evidence[k] for k in ("id", "query")),
                "Misaligned capture")
        seen.add(qid)
        scores = sorted(trace["candidate"], key=lambda s: s["position"])
        if not broad and sum(" ".join(s["group"]["label"].split()).casefold() == trace["query"]
                             for s in scores) != 1:
            counts["without_unique_label"] += 1
            continue
        for pos, (score, group) in enumerate(zip(scores, batch["groups"], strict=True), 1):
            require(score["position"] == pos and score["group"]["members"] == len(group), "Misaligned group")
            counts["groups"] += 1
            label = " ".join(score["group"]["label"].split()).casefold()
            active = iter(evidence["evidence"].get(str(pos), []))
            members = []
            for m in group:
                defining = False
                if not m["obsolete"]:
                    fact = next(active, None)
                    require(fact and (fact["iri"], fact["source"]) == (m["iri"], m["source"])
                            and not (fact["defining"] and m["imported"]), "Wrong active member")
                    defining = fact["defining"]
                members.append(dict(source=m["source"], iri=m["iri"], version=m["version"],
                                    defining=defining, obsolete=m["obsolete"], identifier=m["match"] == "identifier",
                                    match=m["match"]))
            require(next(active, None) is None, "Excess evidence")
            yield trace["query"], dict(id=f"{qid}/{pos}", label=label, rows=members), group
    require(len(seen) == meta["cases"], "Incomplete capture")
    counts["queries"] = len(seen)


def prepare(records, provenance, capture, output, broad=False):
    history, held = partition(records)
    meta = json.loads((capture/"manifest.json").read_text())
    if not broad and "corpus" in provenance:
        require(provenance["corpus"] == meta["corpusSha256"], "Wrong query set")
    wanted = defaultdict(list)
    if not broad:
        for r in held:
            wanted[r["query"]].append(r)
    stats = Counter(training=len(history), training_families=len({r["family"] for r in history}),
                    training_labels=len({r["label"] for r in history}), held_families=len({r["family"] for r in held}),
                    held_choices=len(held))
    output.mkdir(mode=0o700)
    with (output/"training.jsonl").open("x") as out:
        for observation in history:
            print(json.dumps(observation), file=out)
    matched = set()
    with (output/"groups.jsonl").open("x") as inputs, (output/"targets.jsonl").open("x") as truth:
        for query, g, group in groups(capture, stats, broad):
            if not broad:
                if g["label"] != query:
                    continue
                require(query not in matched, "Ambiguous exact label")
                matched.add(query)
            if len({m["source"].upper() for m in group if not m["obsolete"]}) < 2:
                continue
            stats["replayed"] += 1
            profiles = sorted({tuple(row["votes"]) for row in wanted[query]})
            print(json.dumps(dict(g, profiles=profiles)), file=inputs)
            for row in wanted[query]:
                for index in identify("authored", [row["choice"]], group, stats):
                    print(json.dumps(dict(id=g["id"], index=index, family=row["family"],
                                          profile=profiles.index(tuple(row["votes"])),
                                          new_author=row["new_author"])), file=truth)
    data = {k: digest(output/(k+".jsonl")) for k in ("training", "groups", "targets")}
    data.update(provenance=provenance, capture=digest(capture/"manifest.json"), counts=stats, broad=broad)
    (output/"manifest.json").write_text(json.dumps(data, indent=2))
    print(dict(stats))


def fold(family):
    return int(token(["preference-v1", family]), 16) % 5


def creator_sets(snapshot, expected):
    """Rebuild template order from the exact prior snapshot, retaining creator hashes in memory only."""
    require(digest(snapshot) == expected, "Wrong snapshot for creator isolation")
    signatures, authors = [], []
    for _, body in Snapshot(snapshot).artifacts(["template"]):
        doc = json.loads(body)
        signatures.append(signature(doc))
        authors.append(token(doc["pav:createdBy"]) if doc.get("pav:createdBy") else None)
    require(digest(snapshot) == expected, "Snapshot changed")
    creators = defaultdict(set)
    for family, author in zip(components(signatures), authors, strict=True):
        creators[str(family)].add(author)
    return creators


def split(records, i, creators=None):
    test = {r["family"] for r in records if fold(r["family"]) == i}
    if creators is not None:
        require(all(creators.get(r["family"]) for r in records), "Unknown family creators")
        excluded = {a for f in test for a in creators[f]} | {None}
    for r in records:
        training = r["family"] not in test
        if training and creators is not None and creators[r["family"]] & excluded:
            continue
        yield dict(r, seen=training, new_author=None)


def folds(records, provenance, capture, output, snapshot=None):
    output.mkdir(mode=0o700)
    creators = creator_sets(snapshot, provenance["snapshot"]) if snapshot else None
    for i in range(5):
        partitioned = list(split(records, i, creators))
        prepare(partitioned, dict(provenance, fold=i, isolated=bool(snapshot)), capture, output/str(i))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    parser.add_argument("output", type=Path)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--plan", type=Path)
    mode.add_argument("--snapshots", nargs=2, type=Path, metavar=("EARLIER", "LATER"))
    variant = parser.add_mutually_exclusive_group()
    variant.add_argument("--broad", action="store_true")
    variant.add_argument("--folds", action="store_true")
    parser.add_argument("--isolate-creators", type=Path, metavar="SNAPSHOT")
    args = parser.parse_args()
    if args.isolate_creators and not args.folds:
        parser.error("--isolate-creators requires --folds")
    sample = fixed(args.plan) if args.plan else temporal(*args.snapshots)
    if args.folds:
        require(args.plan, "Folds require a single family plan")
        folds(*sample, args.capture, args.output, args.isolate_creators)
    else:
        prepare(*sample, args.capture, args.output, args.broad)
