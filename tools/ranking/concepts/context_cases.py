"""Build separate input and scoring files. Each query gets the same two stress scenarios."""
from collections import defaultdict
import argparse
import json
from pathlib import Path
import random
import re

from check_replay import require, rows
from evidence_coverage import digest

STRESS = {
    "specimen": ("Tissue and cell type", "Biological sample collection for human tissue research"),
    "equipment": ("Device type and model", "Equipment inventory for laboratory instruments"),
}


def tokens(label):
    return " ".join(re.findall(r"[^\W_]+", label.casefold()))


def echoes(label, context):
    phrase = tokens(label)
    return bool(phrase) and any(f" {phrase} " in f" {tokens(s)} " for s in context)


def prepare(capture, harvest, dest, repeats, scenarios=None, within_query=False):
    manifest = json.loads((harvest/"manifest.json").read_text())
    for key, path in [("trace", capture/"refined-trace.jsonl"), ("matches", harvest/"matches.jsonl"),
                      ("evidence", capture/"evidence.jsonl")]:
        require(digest(path) == manifest[key], "Mismatched " + key)
    tasks = {}
    for trace in rows(capture/"refined-trace.jsonl"):
        require(trace["id"] not in tasks, "Duplicate task")
        tasks[trace["id"]] = (trace["query"], [s["group"]["label"] for s in trace["candidate"]])
    cases = defaultdict(list)
    for qid in tasks:
        for kind, context in STRESS.items():
            cases[qid].append((kind, *context, [], []))
    if scenarios:
        by_query = {q: qid for qid, (q, labels) in tasks.items()}
        for scenario in rows(scenarios):
            qid = by_query[scenario["query"]]
            labels = tasks[qid][1]
            ranks = [labels.index(scenario[k])+1 for k in ("preferred", "alternative")]
            require(min(ranks) > 1 and len(set(ranks)) == 2, "Invalid preference")
            cases[qid].append(("scenario", scenario["field"], scenario["template"], ranks, []))

    # Permute whole contexts within each provenance group. Keep all answers out of the Java inputs.
    rng = random.Random(1412)
    source = list(rows(harvest/"matches.jsonl"))
    for kind in ("authored", "recorded"):
        subset = [r for r in source if r["kind"] == kind]
        controls = []
        for _ in range(repeats):
            contexts = [[r["field"], r["template"]] for r in subset]
            if within_query:
                blocks = defaultdict(list)
                for i, r in enumerate(subset):
                    blocks[r["id"]].append(i)
                for block in blocks.values():
                    permutation = rng.sample(block, len(block))
                    contexts_for_query = [contexts[i] for i in permutation]
                    for i, context in zip(block, contexts_for_query):
                        contexts[i] = context
            else:
                rng.shuffle(contexts)
            controls.append(contexts)
        for i, row in enumerate(subset):
            cases[row["id"]].append((kind, row["field"], row["template"], row["ranks"],
                                     [group[i] for group in controls]))
    require(set(cases) == set(tasks) and all(r["kind"] in {"authored", "recorded"} for r in source),
            "Unexpected context")
    dest.mkdir(mode=0o700)
    with (dest/"inputs.jsonl").open("x") as raw, (dest/"targets.jsonl").open("x") as truth:
        for qid, (query, labels) in tasks.items():
            items, keys = [], []
            for kind, field, template, ranks, controls in cases[qid]:
                require(all(1 <= r <= len(labels) for r in ranks), "Missing target")
                echo = any(echoes(labels[r-1], (field, template)) for r in ranks)
                items.append(dict(field=field, template=template, controls=controls))
                keys.append(dict(kind=kind, ranks=ranks, echo=echo))
            print(json.dumps(dict(id=qid, query=query, items=items)), file=raw)
            print(json.dumps(dict(id=qid, query=query, labels=labels, keys=keys)), file=truth)
    out = dict(trace=manifest["trace"], evidence=manifest["evidence"], repeats=repeats,
               inputs=digest(dest/"inputs.jsonl"), targets=digest(dest/"targets.jsonl"),
               snapshot=manifest["snapshot"], queries=len(tasks), within_query=within_query)
    (dest/"manifest.json").write_text(json.dumps(out, indent=2))


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    for key in ("capture", "harvest", "dest"):
        p.add_argument(key, type=Path)
    p.add_argument("--within-query", action="store_true")
    p.add_argument("--scenarios", type=Path)
    p.add_argument("--repeats", type=int, default=10, choices=range(1, 51))
    args = p.parse_args()
    prepare(**vars(args))
