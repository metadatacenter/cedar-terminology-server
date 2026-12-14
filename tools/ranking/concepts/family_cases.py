"""Build an offline source-choice holdout from families outside a previous search harvest."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path

from check_replay import require, rows
from context_harvest import Snapshot, digest, text
from field_evidence import links
from neighbor_cases import neighborhoods, source_names, STRESS
from source_cases import identify
from usage_evidence import digest as token


def signature(doc):
    """Join versions, reused elements/fields, normalized names and identical field-path sets."""
    keys = links(doc)
    name = text(doc.get("schema:name"))
    if name:
        keys.add(token(["name", name]))
    paths = []

    def visit(node, prefix):
        for key, raw in (node.get("properties") or {}).items():
            if key.startswith("@") or not isinstance(raw, dict):
                continue
            child = raw.get("items", raw)
            if not isinstance(child, dict):
                continue
            path = (*prefix, text(key))
            if "properties" in child or "_valueConstraints" in child or "_ui" in child:
                keys.update(links(child))
                if "properties" in child:
                    visit(child, path)
                else:
                    paths.append(path)

    visit(doc, ())
    if paths:
        keys.add(token(["paths", sorted(paths)]))
    return keys


def components(signatures):
    """Transitive closure across all templates, including bridges without class constraints."""
    parents = list(range(len(signatures)))

    def root(i):
        while parents[i] != i:
            parents[i] = parents[parents[i]]
            i = parents[i]
        return i

    first = {}
    for i, keys in enumerate(signatures):
        for key in keys:
            a, b = root(i), root(first.setdefault(key, i))
            parents[max(a, b)] = min(a, b)
    return [root(i) for i in range(len(signatures))]


def label(item):
    value = " ".join((item.get("prefLabel") or "").split()).casefold()
    if 2 <= len(value) <= 150 and any(c.isalpha() for c in value):
        return value


def choices(doc):
    for _, _, votes, vc, peers in neighborhoods(doc):
        for item in vc.get("classes") or []:
            if not isinstance(item, dict) or not label(item) or not item.get("uri"):
                continue
            source = next(iter(source_names({"classes": [item]})), "")
            version = item.get("version") or item.get("versionId")
            if isinstance(version, dict):
                version = version.get("id") or version.get("versionId") or "unknown"
            yield (label(item), item["uri"], source, str(version or ""),
                   tuple(sorted(votes.elements())), item["uri"] in peers)


def harvest(snapshot, history, output):
    old = json.loads((history/"manifest.json").read_text())
    require(digest(snapshot) == old["snapshot"] and digest(history/"historical.jsonl") == old["targets"],
            "Wrong snapshot or development history")
    prior = {r["template"] for r in rows(history/"historical.jsonl")}
    signatures, templates, authors, cases = [], [], [], []
    for _, body in Snapshot(snapshot).artifacts(["template"]):
        doc = json.loads(body)
        signatures.append(signature(doc))
        templates.append(text(doc.get("schema:name"), doc.get("schema:description")))
        authors.append(token(doc["pav:createdBy"]) if doc.get("pav:createdBy") else None)
        cases.append(set(choices(doc)))
    require(digest(snapshot) == old["snapshot"], "Snapshot changed")
    families = components(signatures)
    seen = {f for f, t in zip(families, templates) if t in prior}
    past_authors = {a for a, f in zip(authors, families) if f in seen}
    shared = {f for a, f in zip(authors, families) if not a or a in past_authors}
    # Identical text in the old study must have an unambiguous family assignment.
    lookup = defaultdict(set)
    selected = set()
    for family, name, items in zip(families, templates, cases, strict=True):
        if name in prior:
            lookup[token(name)].add(family)
        for item in items:
            selected.add((family, *item))
    require(len(lookup) == len(prior), "Unmapped historical template")
    words = sorted({r[1] for r in selected})
    output.mkdir(mode=0o700)
    with (output/"queries.jsonl").open("x") as out:
        for i, word in enumerate(words):
            print(json.dumps(dict(id=f"label-{i:05}", query=word)), file=out)
    with (output/"choices.jsonl").open("x") as out:
        for f, query, iri, source, version, votes, echo in sorted(selected):
            print(json.dumps(dict(query=query, family=str(f), seen=f in seen, new_author=f not in shared,
                                  choice=[iri, source, version], votes=votes, echo=echo)), file=out)
    (output/"families.json").write_text(json.dumps({k: sorted(map(str, v)) for k, v in lookup.items()}))
    stats = dict(templates=len(families), families=len(set(families)), exposed=len(seen),
                 queries=len(words), choices=len(selected), eligible=len({r[0] for r in selected} - seen),
                 ambiguous=sum(len(v) > 1 for v in lookup.values()))
    meta = dict(snapshot=old["snapshot"], development_evidence=old["evidence"], development_trace=old["trace"],
                development=digest(history/"manifest.json"), counts=stats,
                queries=digest(output/"queries.jsonl"), choices=digest(output/"choices.jsonl"),
                families=digest(output/"families.json"))
    (output/"manifest.json").write_text(json.dumps(meta, indent=2))
    print(stats)


def candidates(records, *, seen=False):
    """Collapse copies to one family/label/choice. Only common sibling votes survive."""
    merged = {}
    for row in records:
        if row["seen"] != seen:
            continue
        key = row["family"], row["query"], tuple(row["choice"])
        if key in merged:
            prev = merged[key]
            votes = Counter(prev["votes"]) & Counter(row["votes"])
            prev.update(votes=sorted(votes.elements()), echo=prev["echo"] or row["echo"])
        else:
            merged[key] = row.copy()
    return [merged[k] for k in sorted(merged)]


def bucket(votes):
    return len(votes), sum(n >= 2 for n in Counter(votes).values())


def prepare(plan, capture, development, output):
    meta = json.loads((plan/"manifest.json").read_text())
    source = json.loads((capture/"manifest.json").read_text())
    before = json.loads((development/"manifest.json").read_text())
    require(meta["development_evidence"] == before["evidenceSha256"] and
            meta["development_trace"] == digest(development/"refined-trace.jsonl"), "Wrong development capture")
    require(source["servingContext"] == before["servingContext"] and
            source["allowlistSha256"] == before["allowlistSha256"], "Serving context changed")
    require(digest(plan/"choices.jsonl") == meta["choices"] and
            digest(plan/"queries.jsonl") == meta["queries"] == source["corpusSha256"] and
            digest(capture/"members.jsonl") == source["membersSha256"], "Changed choice or capture")
    records = list(rows(plan/"choices.jsonl"))
    cases = candidates(records)
    reference = defaultdict(list)
    for row in candidates(records, seen=True):
        reference[row["query"]].append(row)
    by_query = defaultdict(list)
    donors = defaultdict(lambda: defaultdict(set))
    for row in cases:
        by_query[row["query"]].append(row)
        donors[bucket(row["votes"])][row["family"]].add(tuple(row["votes"]))
    output.mkdir(mode=0o700)
    stats = Counter()
    with (output/"inputs.jsonl").open("x") as inputs, (output/"targets.jsonl").open("x") as targets:
        for query, trace, result in zip(rows(plan/"queries.jsonl"), rows(capture/"refined-trace.jsonl"),
                                        rows(capture/"members.jsonl"), strict=True):
            require(all(query[k] == result[k] == trace[k] for k in ("id", "query")), "Wrong query")
            items = [dict(field="", template="", neighbors=n, sources=v, swaps=[]) for n, v in STRESS.values()]
            tests, keys = [], []
            positions = [s["position"] for s in trace["candidate"]
                         if " ".join(s["group"]["label"].split()).casefold() == query["query"]]
            prior = defaultdict(set)
            if len(positions) == 1:
                group = result["groups"][positions[0]-1]
                for ref in reference[query["query"]]:
                    if identify("authored", [ref["choice"]], group, Counter()):
                        prior[ref["family"]].add(tuple(ref["votes"]))
            active = {m["iri"] for group_rows in result["groups"] for m in group_rows if not m["obsolete"]}
            for row in by_query[query["query"]]:
                stats["attempted"] += 1
                if len(positions) != 1:
                    stats["no_unique_label"] += 1
                    stats["no_label_iri_elsewhere"] += row["choice"][0] in active
                    continue
                pos = positions[0]
                group = result["groups"][pos-1]
                iri = row["choice"][0]
                if iri in active and not any(m["iri"] == iri and not m["obsolete"] for m in group):
                    stats["iri_other_label"] += 1
                indices = identify("authored", [row["choice"]], group, stats)
                if not indices:
                    continue
                # Blind the ranker to family, author, target IRI and source. Use one profile per
                # other family in the cross-query control, chosen before inspecting its outcome.
                family, votes = row["family"], row["votes"]
                pool = donors[bucket(votes)]
                swaps = []
                require(family not in prior, "Family shared with reference pool")
                for profiles in (prior, pool):
                    for other in sorted(set(profiles) - {family}):
                        profile = min(profiles[other], key=lambda p: token([query["id"], other, p]))
                        swaps.append(len(items))
                        items.append(dict(field="", template="", neighbors=[], sources=profile, swaps=[]))
                tests.append(dict(context=len(items), position=pos))
                items.append(dict(field="", template="", neighbors=[], sources=votes, swaps=swaps))
                keys.append(dict(family=family, new_author=row["new_author"], echo=row["echo"],
                                 prior_count=len(prior), indices=indices))
            print(json.dumps(dict(**query, items=items, tests=tests)), file=inputs)
            print(json.dumps(dict(id=query["id"], keys=keys)), file=targets)
    require(stats["attempted"] == len(cases), "Incomplete queries")
    stats["iri_absent"] = stats["attempted"] - stats["matches"] - stats["no_unique_label"]
    manifest = dict(cases=source["cases"], inputs=digest(output/"inputs.jsonl"), targets=digest(output/"targets.jsonl"),
                    evidence=source["evidenceSha256"], trace=digest(capture/"refined-trace.jsonl"),
                    members=source["membersSha256"], snapshot=meta["snapshot"], plan=digest(plan/"manifest.json"),
                    coverage=stats)
    (output/"manifest.json").write_text(json.dumps(manifest, indent=2))
    print(dict(stats))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(required=True)
    for func, keys in [(harvest, ("snapshot", "history", "output")),
                       (prepare, ("plan", "capture", "development", "output"))]:
        sub = modes.add_parser(func.__name__)
        sub.set_defaults(func=func)
        for key in keys:
            sub.add_argument(key, type=Path)
    params = vars(parser.parse_args())
    params.pop("func")(**params)
