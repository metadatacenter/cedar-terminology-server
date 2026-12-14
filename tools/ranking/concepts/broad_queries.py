"""Freeze a query-only sample before comparing concept rankers. No relevance grades."""
import argparse
import hashlib
import json
import re
import sqlite3
from collections import Counter
from pathlib import Path

SOURCES = "CL NCIT UBERON MONDO GO HP MESH CHEBI OBI DOID EFO PATO".split()
ANCHORS = ("cell heart cancer blood brain lung tumor disease gene protein muscle tissue infection "
           "antibody virus DNA receptor bone skin neuron").split()
INTENT = re.compile(r"\b(?:pathway|measurement|assay|screening|panel|classification|score|"
                    r"terminology|model|scale|questionnaire|protocol)\b")
WORDS = re.compile(r"[a-z]{3,}(?: [a-z]{2,}){0,3}")
STOP = set("and are for from has into not other the through type unspecified with without".split())


def generate(db, excluded, seed):
    """Sample by source in rotation. Hierarchy size is a breadth proxy, never a grade."""
    previous = {q.strip().lower() for q in excluded}
    selected = {}

    def add(q, kind, source):
        key = q.lower()
        if key in previous or key in selected:
            return False
        selected[key] = dict(id=f"broad-{len(selected)+1:04}", query=q,
                             category=kind, source=source)
        return True

    def key(text):
        return hashlib.sha256(f"{seed}/{text}".encode()).digest()

    for q in ANCHORS:
        if not add(q, "anchor", "manual"):
            raise ValueError(f"Anchor already in benchmark: {q}")
    tokens, prefixes = Counter(), Counter()
    parents, leaves, intent = {}, {}, {}
    for src in SOURCES:
        parent, leaf, qualified = {}, set(), set()
        rows = db.execute("SELECT lower(pref_label), descendant_count FROM term "
                          "WHERE acronym=? AND obsolete=0 AND length(pref_label) BETWEEN 3 AND 48",
                          (src,))
        for label, descendants in rows:
            if not WORDS.fullmatch(label):
                continue
            tokens.update(set(label.split()))
            if INTENT.search(label) and " " in label:
                qualified.add(label)
            if descendants > 0:
                parent[label] = max(descendants, parent.get(label, 0))
            else:
                leaf.add(label)
            if len(label) >= 8 and " " not in label:
                prefixes[label[:5]] += 1
        parents[src] = iter(sorted(parent, key=lambda x: (-parent[x], key(x))))
        leaves[src] = iter(sorted(leaf, key=key))
        intent[src] = iter(sorted(qualified, key=key))

    def take(streams, count, kind):
        while count:
            before = count
            for src, stream in streams.items():
                for query in stream:
                    if add(query, kind, src):
                        count -= 1
                        if not count:
                            return
                        break
            if count == before:
                raise ValueError(f"Too few {kind} queries, still need {count}")

    common = (t for t in tokens if len(t) >= 4 and t not in STOP)
    take({"pooled": iter(sorted(common, key=lambda x: (-tokens[x], key(x))))}, 280, "frequent_word")
    take(intent, 100, "explicit_intent")
    take(parents, 300, "broad_class")
    take(leaves, 150, "leaf_label")
    take({"pooled": iter(sorted(prefixes, key=lambda x: (-prefixes[x], key(x))))}, 150, "prefix")
    return list(selected.values())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("index", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--exclude", type=Path, default=Path(__file__).with_name("corpus.jsonl"))
    parser.add_argument("--seed", type=int, default=20261214)
    args = parser.parse_args()
    with args.exclude.open(encoding="utf-8") as f:
        excluded = [json.loads(line)["query"] for line in f]
    db = sqlite3.connect(args.index.resolve().as_uri() + "?mode=ro", uri=True)
    try:
        db.execute("BEGIN")
        rows = generate(db, excluded, args.seed)
    finally:
        db.close()
    with args.output.open("x", encoding="utf-8") as f:
        for row in rows:
            print(json.dumps(row), file=f)


if __name__ == "__main__":
    main()
