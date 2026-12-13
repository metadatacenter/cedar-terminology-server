"""Extract inferred search tasks from a permission-scoped snapshot into a private directory."""
import argparse
import collections
import json
from pathlib import Path
import sys

from audit_store import readonly

HERE = Path(__file__).resolve().parent


def harvest(archive):
    ops = HERE.parents[2] / "cedar-development/ops"
    sys.path[:0] = [str(ops / d) for d in ("artifacts", "terminology")]
    from cedar_snapshot import Snapshot
    from cedar_ontology_usage import collect_constraints, acronym_of

    counts = collections.Counter()
    for entry, body in Snapshot(archive).artifacts(["template", "element"]):
        records = []
        collect_constraints(json.loads(body), records, {})
        for rec in records:
            for key, kind in (("classes", "class"), ("branches", "branch")):
                for value in rec["valueConstraints"][key]:
                    if not isinstance(value, dict):
                        continue
                    ref = value.get("acronym") if kind == "branch" else None
                    source = acronym_of(ref or value.get("source"))
                    if source and value.get("uri"):
                        counts[kind, source, value["uri"]] += 1
    return counts


def exclude(row, kind):
    if not row:
        return "missing IRI"
    label, child, obsolete = row
    if not (label and label.isascii() and len(label) >= 2 and label == label.strip()
            and any(c.isalnum() for c in label)):
        return "outside label policy"
    if obsolete:
        return "obsolete"
    if kind == "branch" and not child:
        return "leaf"


def extract(root, counts):
    cat, idx = (readonly(root / name) for name in ("catalog.sqlite", "search-index.sqlite"))
    known = dict(cat.execute("SELECT acronym,version_id FROM version_tag WHERE tag='latest'"))
    tasks = []
    labels = set()
    for (kind, source, iri), weight in sorted(counts.items()):
        row = idx.execute("SELECT pref_label,has_children,obsolete FROM term INDEXED BY term_by_iri "
                          "WHERE iri=? AND acronym=?", (iri, source)).fetchone()
        reason = exclude(row, kind) if source in known else "unknown source"
        query = None if reason else row[0].lower()
        if query:
            labels.add(query)
        tasks.append(dict(kind=kind, source=source, iri=iri, version=known.get(source),
                          uses=weight, query=query, inferred=True, exclusion=reason))
    # One sequential pass. Repeated IRIs and multiple hits within a source remain distinct.
    idx.execute("CREATE TEMP TABLE wanted(label TEXT PRIMARY KEY)")
    idx.executemany("INSERT INTO wanted VALUES (?)", [(q,) for q in sorted(labels)])
    groups = collections.defaultdict(list)
    for tid, a, i, label, obs, defined, child, desc in idx.execute("""
            SELECT term_id,acronym,iri,lower(pref_label),obsolete,length(trim(definition))>0,
                   has_children,descendant_count FROM term NOT INDEXED
            WHERE lower(pref_label) IN wanted ORDER BY term_id"""):
        groups[label].append(dict(term_id=tid, acronym=a, iri=i, obsolete=obs, has_def=bool(defined),
                                  has_children=child, descendant_count=desc, best_match=0))
    for task in tasks:
        if task["exclusion"]:
            continue
        hits = groups[task["query"]]
        sources = {h["acronym"] for h in hits if task["kind"] == "class" or h["has_children"]}
        if len(sources) < 2:
            task["exclusion"] = "single source"
    return tasks, groups


def requests(tasks):
    types = collections.defaultdict(set)
    for task in tasks:
        if not task["exclusion"]:
            types[task["query"]].add(task["kind"])
    for case in json.loads((HERE / "eval-queries.json").read_text())["queries"]:
        types[case["query"]].add("class")
    for q in sorted(types):
        yield dict(query=q, types=sorted(types[q]), limit=5)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("store", "archive", "private"):
        parser.add_argument(key, type=Path)
    args = parser.parse_args()
    tasks, groups = extract(args.store, harvest(args.archive))
    for kind in ("class", "branch"):
        print(kind, collections.Counter(t["exclusion"] or "eligible" for t in tasks if t["kind"] == kind))
    for name, rows in (("tasks", tasks), ("groups", groups)):
        (args.private / (name + ".json")).write_text(json.dumps(rows))
    with (args.private / "requests.jsonl").open("w") as f:
        for request in requests(tasks):
            print(json.dumps(request), file=f)
