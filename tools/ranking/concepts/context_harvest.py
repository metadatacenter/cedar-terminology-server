"""Join a private schema snapshot to frozen label groups. No network or instance text."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import re
import sys

from check_replay import require, rows
from evidence_coverage import digest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from field_evidence import normalize
from usage_evidence import Snapshot, open_choice, values


def text(*parts):
    return " ".join(dict.fromkeys(normalize(re.sub(r"https?://\S+", " ", p))[:500]
                                  for p in parts if isinstance(p, str) and p.strip()))


def walk(doc, path=()):
    labels = (doc.get("_ui") or {}).get("propertyLabels") or {}
    for key, raw in (doc.get("properties") or {}).items():
        if key.startswith("@") or not isinstance(raw, dict):
            continue
        child = raw.get("items", raw)
        if not isinstance(child, dict):
            continue
        here = (*path, key)
        vc = child.get("_valueConstraints")
        if vc:
            name = text(labels.get(key), child.get("schema:name"), child.get("schema:description"))
            yield here, name, vc
        elif "properties" in child:
            yield from walk(child, here)


def harvest(snapshot, wanted):
    targets, counts, schemas = defaultdict(set), Counter(), {}
    for entry, body in snapshot.artifacts(["template"]):
        counts["templates"] += 1
        doc = json.loads(body)
        template = text(doc.get("schema:name"), doc.get("schema:description"))
        fields = {}
        for path, field, vc in walk(doc):
            if not (field or template):
                continue
            for item in vc.get("classes") or []:
                if isinstance(item, dict) and item.get("uri") in wanted:
                    targets["authored", field, template].add(item["uri"])
                    counts["matched_explicit_classes"] += 1
            if open_choice(vc):
                fields[path] = field, template
        if fields and doc.get("@id"):
            schemas[doc["@id"]] = fields
    for entry, body in snapshot.artifacts(["instance"]):
        counts["instances"] += 1
        doc = json.loads(body)
        fields = schemas.get(doc.get("schema:isBasedOn"))
        if not fields:
            continue
        for path, iri in values(doc):
            if iri in wanted and path in fields:
                targets["recorded", *fields[path]].add(iri)
                counts["matched_open_answers"] += 1
    return targets, counts


def index(capture):
    manifest = json.loads((capture/"manifest.json").read_text())
    require(digest(capture/"evidence.jsonl") == manifest["evidenceSha256"], "changed evidence")
    pools = defaultdict(set)
    for trace, row in zip(rows(capture/"refined-trace.jsonl"), rows(capture/"evidence.jsonl"), strict=True):
        require((trace["id"], trace["query"]) == (row["id"], row["query"]), "misaligned capture")
        for rank, score in enumerate(trace["candidate"], 1):
            for m in row["evidence"].get(str(score["position"]), []):
                if m["iri"] and score["tier"] != 3:
                    pools[m["iri"]].add((trace["id"], rank))
    return pools


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("snapshot", "capture", "output"):
        parser.add_argument(key, type=Path)
    args = parser.parse_args()
    args.output.mkdir(mode=0o700)
    pools = index(args.capture)
    targets, counts = harvest(Snapshot(args.snapshot), pools)
    with (args.output/"matches.jsonl").open("x") as stream:
        for (kind, field, template), iris in sorted(targets.items()):
            hits = defaultdict(set)
            for iri in iris:
                for qid, rank in pools[iri]:
                    hits[qid].add(rank)
            for qid, ranks in sorted(hits.items()):
                print(json.dumps(dict(id=qid, kind=kind, field=field, template=template,
                                      ranks=sorted(ranks))), file=stream)
                counts[kind] += 1
    data = dict(counts=counts, snapshot=digest(args.snapshot), evidence=digest(args.capture/"evidence.jsonl"),
                trace=digest(args.capture/"refined-trace.jsonl"), matches=digest(args.output/"matches.jsonl"))
    (args.output/"manifest.json").write_text(json.dumps(data, indent=2))
    print(dict(counts))


if __name__ == "__main__":
    main()
