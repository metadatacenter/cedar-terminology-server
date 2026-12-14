"""Bind saved source and IRI targets to frozen within-label rows, separately from ranking inputs."""
import argparse
from collections import Counter, defaultdict
import json
import random
from pathlib import Path

from check_replay import require, rows
from context_harvest import Snapshot, digest, index, open_choice, text, values, walk
from neighbor_cases import source_names


def collect(snapshot, wanted):
    """Only classes store an explicit source. An open-field observation is IRI-only."""
    targets, schemas = defaultdict(set), {}
    for _, body in snapshot.artifacts(["template"]):
        doc = json.loads(body)
        template = text(doc.get("schema:name"), doc.get("schema:description"))
        fields = {}
        for path, field, vc in walk(doc):
            if not (field or template):
                continue
            for item in vc.get("classes") or []:
                if not isinstance(item, dict) or item.get("uri") not in wanted:
                    continue
                names = source_names({"classes": [item]})
                source = next(iter(names), "")
                version = item.get("version") or item.get("versionId")
                if isinstance(version, dict):
                    version = version.get("id") or version.get("versionId") or "unknown"
                targets["authored", field, template].add((item["uri"], source, str(version or "")))
            if open_choice(vc):
                fields[path] = field, template
        if fields and doc.get("@id"):
            schemas[doc["@id"]] = fields
    for _, body in snapshot.artifacts(["instance"]):
        doc = json.loads(body)
        fields = schemas.get(doc.get("schema:isBasedOn"))
        if fields:
            for path, iri in values(doc):
                if path in fields and iri in wanted:
                    targets["recorded", *fields[path]].add((iri, "", ""))
    return targets


def harvest(snapshot, capture, dest):
    before = digest(snapshot)
    targets = collect(Snapshot(snapshot), index(capture))
    require(before == digest(snapshot), "Snapshot changed")
    dest.mkdir(mode=0o700)
    with (dest/"historical.jsonl").open("x") as stream:
        for (kind, field, template), targets_for_field in sorted(targets.items()):
            print(json.dumps(dict(kind=kind, field=field, template=template,
                                  choices=sorted(targets_for_field))), file=stream)
    (dest/"manifest.json").write_text(json.dumps(dict(snapshot=before, targets=digest(dest/"historical.jsonl"),
        evidence=digest(capture/"evidence.jsonl"), trace=digest(capture/"refined-trace.jsonl")), indent=2))


def identify(kind, choices, group, stats):
    """Return available historical rows, never equate an imported IRI with a saved source."""
    active = [m for m in group if not m["obsolete"]]
    results = []
    for iri, source, version in choices:
        offered = {m["source"].upper() for m in active if m["iri"] == iri}
        if not offered:
            continue
        stats["matches"] += 1
        if len({m["source"].upper() for m in active}) < 2:
            stats["single"] += 1
            continue
        stats["multiple"] += 1
        if kind == "recorded":
            if len(offered) != 1:
                stats["ambiguous"] += 1
                continue
            source = next(iter(offered))
        elif not source or source not in offered:
            stats["source_missing"] += 1
            continue
        exact = [i for i, m in enumerate(group) if not m["obsolete"] and m["source"].upper() == source
                 and m["iri"] == iri and (not version or m["version"] == version)]
        if len(exact) != 1:
            stats["release_or_duplicate"] += 1
            continue
        stats["identified"] += 1
        stats["pinned"] += bool(version)
        results.append(exact[0])
    return sorted(set(results))


def alternative_profiles(items, keys, profiles, repeats, rng):
    """Draw a donor template in the same cohort with the same amount of source evidence."""
    indexes = {}
    for index, (item, key) in enumerate(zip(items.copy(), keys, strict=True)):
        if key["kind"] not in ("authored", "recorded"):
            continue
        bucket = profile_key(key["kind"], item)
        donors = profiles[bucket]
        templates = sorted(set(donors) - {item["template"]})
        if not templates:
            item["swaps"] = [index] * repeats
            continue
        item["swaps"] = []
        for _ in range(repeats):
            template = rng.choice(templates)
            names, sources = rng.choice(sorted(donors[template]))
            if (names, sources) not in indexes:
                indexes[names, sources] = len(items)
                items.append(dict(field="", template="", neighbors=names, sources=sources, swaps=[]))
            item["swaps"].append(indexes[names, sources])


def profile_key(kind, item):
    sources = item["sources"]
    return kind, len(sources), sum(n >= 2 for n in Counter(sources).values())


def prepare(capture, history, cases, output, cross_template=False):
    manifest = json.loads((capture/"manifest.json").read_text())
    meta = json.loads((cases/"manifest.json").read_text())
    old = json.loads((history/"manifest.json").read_text())
    require(old["snapshot"] == meta["snapshot"] and old["evidence"] == meta["evidence"] == manifest["evidenceSha256"]
            and old["trace"] == meta["trace"], "Wrong snapshot or ranking capture")
    for path, expected in [(cases/"inputs.jsonl", meta["inputs"]), (cases/"targets.jsonl", meta["targets"]),
                           (history/"historical.jsonl", old["targets"]), (capture/"evidence.jsonl", old["evidence"]),
                           (capture/"members.jsonl", manifest["membersSha256"]),
                           (capture/"refined-trace.jsonl", old["trace"])]:
        require(digest(path) == expected, "Changed " + path.name)
    targets = {(r["kind"], r["field"], r["template"]): r["choices"] for r in rows(history/"historical.jsonl")}
    profiles = defaultdict(lambda: defaultdict(set))
    rng = random.Random(1412)
    if cross_template:
        for batch, keys in zip(rows(cases/"inputs.jsonl"), rows(cases/"targets.jsonl"), strict=True):
            for item, key in zip(batch["items"], keys["keys"], strict=True):
                if key["kind"] in ("authored", "recorded"):
                    profiles[profile_key(key["kind"], item)][item["template"]].add(
                        (tuple(item["neighbors"]), tuple(item["sources"])))
    output.mkdir(mode=0o700)
    stats, seen = defaultdict(Counter), set()
    with (output/"inputs.jsonl").open("x") as requests, (output/"targets.jsonl").open("x") as truth:
        for batch, keys, trace, members in zip(rows(cases/"inputs.jsonl"), rows(cases/"targets.jsonl"),
                                               rows(capture/"refined-trace.jsonl"), rows(capture/"members.jsonl"),
                                               strict=True):
            qid = batch["id"]
            require(qid == keys["id"] == trace["id"] == members["id"] and qid not in seen, "Mismatched case")
            seen.add(qid)
            tests, judgments = [], []
            for idx, (item, key) in enumerate(zip(batch["items"], keys["keys"], strict=True)):
                kind = key["kind"]
                if kind not in ("authored", "recorded"):
                    continue
                choices = targets[kind, item["field"], item["template"]]
                for rank in key["ranks"]:
                    pos = trace["candidate"][rank-1]["position"]
                    group = members["groups"][pos-1]
                    indices = identify(kind, choices, group, stats[kind])
                    if indices:
                        tests.append(dict(context=idx, position=pos))
                        judgments.append(dict(kind=kind, indices=indices))
            if cross_template:
                alternative_profiles(batch["items"], keys["keys"], profiles, meta["repeats"], rng)
            # Only the subject group and context are identified to Java. No source target is supplied.
            print(json.dumps(dict(id=qid, query=batch["query"], items=batch["items"], tests=tests)), file=requests)
            print(json.dumps(dict(id=qid, keys=judgments)), file=truth)
    require(len(seen) == meta["queries"] == manifest["cases"], "Wrong number of queries")
    data = dict(cases=len(seen), inputs=digest(output/"inputs.jsonl"), targets=digest(output/"targets.jsonl"),
                evidence=meta["evidence"], trace=meta["trace"], members=manifest["membersSha256"],
                snapshot=meta["snapshot"], repeats=meta["repeats"], coverage=stats, match_counts=meta["match_counts"],
                cross_template=cross_template)
    (output/"manifest.json").write_text(json.dumps(data, indent=2))
    print(json.dumps(stats))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(required=True)
    for func, keys in [(harvest, ("snapshot", "capture", "dest")), (prepare, ("capture", "history", "cases", "output"))]:
        sub = modes.add_parser(func.__name__)
        sub.set_defaults(func=func)
        if func is prepare:
            sub.add_argument("--cross-template", action="store_true")
        for key in keys:
            sub.add_argument(key, type=Path)
    params = vars(parser.parse_args())
    params.pop("func")(**params)
