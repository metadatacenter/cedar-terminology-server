"""Partition reviewed lineage records. Fail closed when project or family evidence is missing."""
import datetime as dt
import hashlib
import json
from pathlib import Path
import sys


def instant(s):
    t = dt.datetime.fromisoformat(s)
    if t.tzinfo is None:
        raise ValueError("timezone required")
    return t


def partition(rows, cutoff, holdout):
    """Keep connected components intact across projects, revisions, copies and shared elements."""
    if not holdout:
        raise ValueError("supply reserved project IDs")
    parent = {}

    def root(k):
        while parent[k] != k:
            parent[k] = parent[parent[k]]
            k = parent[k]
        return k

    first = {}
    seen = set()
    for row in rows:
        key = row["id"]
        if key in parent or not key or not row.get("project") or not row.get("family"):
            raise ValueError("missing lineage or duplicate task")
        parent[key] = key
        seen.add(row["project"])
        if not row.get("duplicateGroup") or not isinstance(row.get("elements"), list):
            raise ValueError("supply reviewed duplicate group and reused element IDs")
        keys = [(k, row[k]) for k in ("project", "family", "duplicateGroup")]
        keys.extend(("element", e) for e in row["elements"])
        for token in keys:
            if not token[1]:
                raise ValueError("empty linkage key")
            parent[root(key)] = root(first.setdefault(token, key))
    if not set(holdout) <= seen:
        raise ValueError("unknown held-out project")
    reserved = {root(r["id"]) for r in rows if r["project"] in holdout}
    split = {}
    for row in rows:
        held = root(row["id"]) in reserved
        later = instant(row["at"]) >= instant(cutoff)
        # Discard early observations for reserved projects and later observations for training ones.
        assignment = "test" if held and later else "train" if not held and not later else "unused"
        if "split" in row and row["split"] != assignment:
            raise ValueError("cross-split linkage or date violation")
        split[row["id"]] = assignment
    if not {"train", "test"} <= set(split.values()):
        raise ValueError("insufficient independent components across cutoff")
    return split


def evidence(case, observations, split, cutoff):
    """Validate the provenance of every proposed observation before computing learned counts."""
    for obs in observations:
        if split.get(obs["case"]) != "train" or obs["case"] == case["id"]:
            raise ValueError("observation outside training set")
        if instant(obs["at"]) >= min(instant(case["at"]), instant(cutoff)):
            raise ValueError("future observation")
        if obs["field"] == case["field"] or obs["iri"] == case["iri"]:
            raise ValueError("selected field or answer leakage")
    return len(observations)


if __name__ == "__main__":
    path, cutoff, *projects = sys.argv[1:]
    data = Path(path).read_bytes()
    print(json.dumps(dict(sha256=hashlib.sha256(data).hexdigest(), cutoff=cutoff, projects=projects,
                          assignments=partition(json.loads(data), cutoff, projects)), sort_keys=True))
