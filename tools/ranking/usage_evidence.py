"""Private offline harvest. Published reports must contain aggregates only."""
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
import sys

OPS = Path(__file__).resolve().parents[3] / "cedar-development/ops"
sys.path[:0] = [str(OPS / name) for name in ("artifacts", "terminology")]
from cedar_snapshot import Snapshot
from cedar_ontology_usage import acronym_of


def fields(node, path=()):
    """Traverse in display order. Repeated fields share a schema path."""
    if not isinstance(node, dict):
        return
    if "_valueConstraints" in node:
        yield path, node["_valueConstraints"] or {}
    if "items" in node:
        yield from fields(node["items"], path)
    props = node.get("properties", {})
    order = (node.get("_ui") or {}).get("order") or []
    for k in dict.fromkeys([*order, *props]):
        if k in props and isinstance(props[k], dict):
            yield from fields(props[k], path + (k,))


def values(node, path=()):
    if isinstance(node, list):
        for v in node:
            yield from values(v, path)
    elif isinstance(node, dict):
        if path and node.get("@id") and "rdfs:label" in node:
            yield path, node["@id"]
        for k, v in node.items():
            if k != "@context" and isinstance(v, (dict, list)):
                yield from values(v, path + (k,))


def choices(vc, key):
    for item in vc.get(key) or []:
        if isinstance(item, dict) and item.get("uri"):
            source = acronym_of((item.get("acronym") if key == "branches" else None) or item.get("source"))
            if source:
                yield source, item["uri"]


def hint(peers, target):
    sources = {a for a, iri in peers if iri != target}
    return next(iter(sources)) if len(sources) == 1 else None


def open_choice(vc):
    # Conservative proxy: no default, explicit list, exclusion, or fixed choice.
    return (vc and (vc.get("branches") or vc.get("ontologies"))
            and not any(vc.get(k) for k in ("defaultValue", "classes", "valueSets", "actions")))


def digest(obj):
    return hashlib.sha256(json.dumps(obj, sort_keys=True).encode()).hexdigest()


def harvest(archive, wanted, history):
    schemas, counts = {}, Counter()
    observations, usage, explicit = set(), defaultdict(set), defaultdict(set)
    types = ["template", "element"] + (["instance"] if history else [])
    for entry, body in Snapshot(archive).artifacts(types):
        doc = json.loads(body)
        kind = entry["type"]
        counts[kind] += 1
        if kind == "instance":
            template = schemas.get(doc.get("schema:isBasedOn"))
            if not template:
                counts["unmatched_instances"] += 1
                continue
            family, vcs = template
            for path, iri in values(doc):
                counts["labelled_ids"] += 1
                if iri not in wanted:
                    continue
                counts["candidate_ids"] += 1
                if not open_choice(vcs.get(path)):
                    counts["excluded_fixed_default_or_unknown"] += 1
                    continue
                counts["open_candidate_occurrences"] += 1
                usage[iri].add(family)
            continue
        vcs = dict(fields(doc))
        # Group copies with the same set of paths even if field order changed.
        family = digest(sorted(vcs))
        if history and kind == "template":
            schemas[doc["@id"]] = (family, vcs)
        previous = []
        for vc in vcs.values():
            here = []
            for key, surface in (("classes", "class"), ("branches", "branch")):
                peers = []
                for source, iri in choices(vc, key):
                    if iri in wanted:
                        if history:
                            explicit[surface, source, iri].add(family)
                        else:
                            observations.add((surface, source, iri, family,
                                              hint(peers, iri), hint(previous, iri)))
                    peers.append((source, iri))
                here.extend(peers)
            previous = here
    return dict(counts=counts, observations=sorted(observations, key=str),
                usage={i: sorted(v) for i, v in usage.items()},
                explicit=[[*k, sorted(v)] for k, v in sorted(explicit.items())])


def extract(archive, replay, history):
    with replay.open() as f:
        wanted = {h["iri"] for r in map(json.loads, f) for folds in r["results"].values()
                  for g in folds if g["key"] == r["request"]["query"] for h in g["hits"]}
    result = harvest(archive, wanted, history)
    result.update(snapshot=archive.resolve().name, replay=digest(replay.read_text()))
    return result


if __name__ == "__main__":
    import argparse
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("archive", type=Path)
    p.add_argument("replay", type=Path)
    p.add_argument("--history", action="store_true")
    args = p.parse_args()
    print(json.dumps(extract(args.archive, args.replay, args.history)))
