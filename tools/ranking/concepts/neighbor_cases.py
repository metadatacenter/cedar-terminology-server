"""Attach sibling schema evidence to the same frozen context cases, without reading instance data."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import random
import re

from check_replay import require, rows
from context_cases import echoes
from context_harvest import Snapshot, digest, text
from field_evidence import links
from usage_evidence import acronym_of

# Hypothetical contexts have no historical targets. Keep them separate from scored cohorts.
STRESS = {
    "specimen": (["organ of origin", "cell lineage", "tissue compartment"], ["CL", "CL", "UBERON"]),
    "equipment": (["device manufacturer", "instrument model", "equipment serial number"], ["OBI", "OBI", "NCIT"]),
}


def source_names(vc):
    """A source gets at most one vote per sibling. Never derive it from a class or branch IRI."""
    result = set()
    for kind in ("classes", "branches", "ontologies"):
        for obj in vc.get(kind) or []:
            if not isinstance(obj, dict):
                continue
            src = obj.get("acronym") or obj.get("source")
            if not src and kind == "ontologies":
                src = obj.get("uri")
            if not isinstance(src, str):
                continue
            display = re.search(r"\(([^()\s/]+)\)\s*$", src)
            name = display[1] if display else acronym_of(src.strip())
            if name and re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,99}", name):
                result.add(name.upper())
    return result


def siblings(doc):
    """Direct siblings only. Exclude same-key, same-name and known lineage copies."""
    for field, names, votes, _, _ in neighborhoods(doc):
        yield field, names, votes


def neighborhoods(doc):
    """Also expose target constraints and peer class IDs to the offline leakage audit."""
    labels = (doc.get("_ui") or {}).get("propertyLabels") or {}
    fields = []
    for key, raw in (doc.get("properties") or {}).items():
        if key.startswith("@") or not isinstance(raw, dict):
            continue
        child = raw.get("items", raw)
        if not isinstance(child, dict):
            continue
        if "properties" in child and not child.get("_valueConstraints"):
            yield from neighborhoods(child)
        elif "_valueConstraints" in child or (child.get("_ui") or {}).get("inputType"):
            name = text(labels.get(key), child.get("schema:name"))
            field = text(labels.get(key), child.get("schema:name"), child.get("schema:description"))
            aliases = {text(s) for s in (labels.get(key), child.get("schema:name")) if s}
            fields.append((key, field, name, aliases, links(child), child.get("_valueConstraints") or {}))
    for key, field, _, aliases, lineage, vc in fields:
        if not vc:
            continue
        peers, iris = {}, set()
        for other, _, label, names, family, constraints in fields:
            if key == other or not label or aliases & names or lineage & family:
                continue
            peers.setdefault(label, set()).update(source_names(constraints))
            iris.update(c.get("uri") for c in constraints.get("classes") or [] if isinstance(c, dict))
        yield field, set(peers), Counter(s for group in peers.values() for s in group), vc, iris


def harvest(snapshot, wanted):
    profiles = {}
    for _, body in snapshot.artifacts(["template"]):
        doc = json.loads(body)
        template = text(doc.get("schema:name"), doc.get("schema:description"))
        if template not in wanted:
            continue
        for field, names, sources in siblings(doc):
            if field not in wanted[template]:
                continue
            # The previous study collapsed duplicate text. Keep only common clues across copies.
            key = field, template
            if key in profiles:
                names &= profiles[key][0]
                sources &= profiles[key][1]
            profiles[key] = names, sources
    return {k: (sorted(names), sorted(votes.elements())) for k, (names, votes) in profiles.items()}


def prepare(snapshot, cases, output, repeats, match_counts=False):
    meta = json.loads((cases/"manifest.json").read_text())
    require(digest(snapshot) == meta["snapshot"], "Wrong snapshot")
    for key in ("inputs", "targets"):
        require(digest(cases/(key+".jsonl")) == meta[key], "Case file mismatch")
    batches = list(rows(cases/"inputs.jsonl"))
    truths = list(rows(cases/"targets.jsonl"))
    wanted = defaultdict(set)
    for batch, truth in zip(batches, truths, strict=True):
        require((batch["id"], batch["query"]) == (truth["id"], truth["query"]), "Case mismatch")
        for item, key in zip(batch["items"], truth["keys"], strict=True):
            if key["kind"] in ("authored", "recorded"):
                wanted[item["template"]].add(item["field"])
    profiles = harvest(Snapshot(snapshot), wanted)
    output.mkdir(mode=0o700)
    counts = Counter()
    rng = random.Random(1412)
    with (output/"inputs.jsonl").open("x") as inputs, (output/"targets.jsonl").open("x") as targets:
        for batch, truth in zip(batches, truths, strict=True):
            blocks = defaultdict(list)
            for i, (item, key) in enumerate(zip(batch["items"], truth["keys"], strict=True)):
                kind = key["kind"]
                if kind in ("authored", "recorded"):
                    names, sources = profiles[item["field"], item["template"]]
                    repeated = sum(n >= 2 for n in Counter(sources).values())
                    blocks[kind, repeated if match_counts else None].append(i)
                    counts[kind] += 1
                    counts[kind+"_text"] += bool(names)
                    counts[kind+"_sources"] += bool(sources)
                elif kind == "scenario":
                    # Existing paired scenarios carry no sibling data. Exact fallback check.
                    names, sources = [], []
                else:
                    names, sources = STRESS[kind]
                item.pop("controls")
                item.update(neighbors=names, sources=sources, swaps=[])
                key.update(names=bool(names), sources=bool(sources),
                           sibling_echo=any(echoes(truth["labels"][r-1], names) for r in key["ranks"]))
            for block in blocks.values():
                for _ in range(repeats):
                    for i, j in zip(block, rng.sample(block, len(block)), strict=True):
                        batch["items"][i]["swaps"].append(j)
            print(json.dumps(batch), file=inputs)
            print(json.dumps(truth), file=targets)
    require(len(batches) == meta["queries"], "Incomplete cases")
    meta.update(inputs=digest(output/"inputs.jsonl"), targets=digest(output/"targets.jsonl"),
                parent=digest(cases/"manifest.json"), repeats=repeats, within_query=True, match_counts=match_counts, coverage=counts)
    (output/"manifest.json").write_text(json.dumps(meta, indent=2))
    print(dict(counts))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("snapshot", "cases", "output"):
        parser.add_argument(arg, type=Path)
    parser.add_argument("--match-counts", action="store_true")
    parser.add_argument("--repeats", type=int, choices=range(1, 101), default=25)
    prepare(**vars(parser.parse_args()))
