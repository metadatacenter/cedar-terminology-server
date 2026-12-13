"""Review source and subtree changes for lost historical choices. Keep outputs private."""
import contextlib
import json
from pathlib import Path
import random
import sys

from audit_store import readonly
from benchmark import displayed


def evidence(store, catalog, index, target, branch):
    a, iri, version = target
    path, = catalog.execute("SELECT file_path FROM snapshot WHERE acronym=? AND version_id=?",
                            (a, version)).fetchone()
    label, definition = index.execute(
        """SELECT pref_label,definition FROM term JOIN indexed_snapshot USING(acronym)
           WHERE acronym=? AND iri=? AND version_id=?""", target).fetchone()
    descendants = {}
    if branch:
        with contextlib.closing(readonly(store / path)) as db:
            descendants = dict(db.execute("""
                SELECT child.iri,child.pref_label FROM concept parent
                JOIN closure c ON c.ancestor_id=parent.id
                JOIN concept child ON c.descendant_id=child.id
                WHERE parent.iri=? AND parent.id!=child.id AND child.obsolete=0""", (iri,)))
    item = dict(source=a, version=version, label=label, iri=iri, definition=definition)
    if branch:
        sample = sorted((v, k) for k, v in descendants.items() if v)
        item.update(live_descendants=len(descendants),
                    examples=random.Random(219).sample(sample, min(5, len(sample))))
    return item, descendants


def overlap(ref, other):
    def labels(values):
        return {" ".join(v.casefold().split()) for v in values.values() if v}
    return dict(common_iris=len(ref.keys() & other.keys()),
                common_labels=len(labels(ref) & labels(other)),
                same_iri_changed_label=sum(ref[k] != other[k] for k in ref.keys() & other.keys()))


def review(store, losses, replay):
    catalog, index = (readonly(store / name) for name in ("catalog.sqlite", "search-index.sqlite"))
    with replay.open() as stream:
        runs = {r["request"]["query"]: r["results"] for r in map(json.loads, stream)}
    for kind in ("class", "branch"):
        for row in losses[kind]["losses"]:
            q = row["query"]
            hits, _ = displayed(runs[q][kind], row)
            target = tuple(row["target"])
            if target in hits[:3] or [a for a, _, _ in hits[:3]] != row["leaders"][replay.stem]:
                raise ValueError("different candidate replay")
            old, refs = evidence(store, catalog, index, target, kind == "branch")
            items = []
            for hit in hits[:3]:
                item, terms = evidence(store, catalog, index, hit, kind == "branch")
                items.append(dict(candidate=item, overlap=overlap(refs, terms)))
            yield dict(query=q, panel=kind, historical=old, leaders=items)


def packet(cases, fields, seed):
    rng = random.Random(seed)
    tasks = []
    for case in cases:
        q, kind = case["query"], case["panel"]
        choices = [case["historical"]] + [entry["candidate"] for entry in case["leaders"]]
        for field in fields[kind][q]:
            pool = [dict(item, grade=None) for item in choices]
            rng.shuffle(pool)
            tasks.append(dict(id=f"review-{len(tasks)}", panel=kind, query=q, field=field,
                              scope="all allowed sources", candidates=pool, acceptableIRIs=None,
                              preferredSources=None, noResultCorrect=None, notes=""))
    rng.shuffle(tasks)
    return tasks


if __name__ == "__main__":
    store, summary, replay, prompts, out = map(Path, sys.argv[1:])
    cases = list(review(store, json.loads(summary.read_text()), replay))
    fields = json.loads(prompts.read_text())
    out.mkdir()
    (out / "analysis.json").write_text(json.dumps(cases, indent=2))
    for name in ("reader1", "reader2"):
        with (out / (name + ".jsonl")).open("w") as f:
            for task in packet(cases, fields, name):
                print(json.dumps(task), file=f)
