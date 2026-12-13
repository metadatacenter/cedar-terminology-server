"""Generate and check latest and pinned requests for each displaced historical choice."""
from collections import Counter
import json
from pathlib import Path
import sys


def cases(review):
    for kind in ("class", "branch"):
        for row in review[kind]["losses"]:
            source, iri, version = row["target"]
            if not (source and iri and version):
                raise ValueError("missing release identity")
            for pin in (None, {"id": version}):
                scope = dict(sourceAcronym=source, sourceSystem=None, version=pin)
                yield dict(query=row["query"], types=[kind], sources=[scope], limit=5), (source, iri, version)


def check(review, replay):
    ranks = Counter()
    for (request, target), row in zip(cases(review), replay, strict=True):
        kind, = request["types"]
        if any(row["request"][k] != value for k, value in request.items()):
            raise ValueError("changed request")
        if set(row["results"]) != {kind}:
            raise ValueError("unexpected result type")
        hits = [(hit["source"], hit["iri"], hit["version"])
                for group in row["results"][kind] for hit in group["hits"]]
        if any(a != target[0] or v != target[2] for a, _, v in hits):
            raise ValueError("unexpected source or release")
        if target not in hits:
            raise ValueError("missing historical choice")
        ranks[hits.index(target) + 1] += 1
    return ranks


if __name__ == "__main__":
    inputs = json.loads(Path(sys.argv[1]).read_text())
    if len(sys.argv) == 2:
        for payload, _ in cases(inputs):
            print(json.dumps(payload))
    else:
        for filename in sys.argv[2:]:
            with Path(filename).open() as stream:
                print(filename, "positions after narrowing", dict(check(inputs, map(json.loads, stream))))
