"""Deterministic paging, filtering, pin and search-surface probes for SearchReplay."""
import json
from pathlib import Path
import sys

from audit_store import readonly


def probes(cat):
    for q in ("heart", "tissue", "melanoma", "soil", "kilogram"):
        for offset, limit in [(0, 6), (0, 3), (3, 3)]:
            yield dict(query=q, types=["class", "branch", "ontology"], offset=offset, limit=limit)
    for q in ("myocardial infarction", "hepa", "café", "foie", "hépatite", "UBERON:0000948",
              "zzunmatched329", "cardiac organ"):
        yield dict(query=q, types=["class", "branch"], limit=5)
    yield dict(query="heart", types=["ontology"], ontologyOrder="matches", limit=10)
    for a in ("NCIT", "UBERON"):
        latest, = cat.execute("SELECT version_id FROM version_tag WHERE acronym=? AND tag='latest'", (a,)).fetchone()
        other = cat.execute("SELECT version_id FROM snapshot WHERE acronym=? AND version_id!=? "
                            "ORDER BY version_id LIMIT 1", (a, latest)).fetchone()
        for v in [None, latest, *(other or [])]:
            selector = dict(sourceAcronym=a, sourceSystem=None, version=None)
            if v:
                selector["version"] = dict(id=v)
            yield dict(query="heart", types=["class", "branch"], sources=[selector], limit=4)


def check(records):
    rows = list(records)
    for i in range(0, 15, 3):
        full, first, second = rows[i:i+3]
        for kind, folds in full["results"].items():
            pages = first["results"][kind] + second["results"][kind]
            if [g["hits"] for g in folds] != [g["hits"] for g in pages]:
                raise ValueError(("paging mismatch", full["request"], kind))
    for record in rows:
        scopes = record["request"]["sources"]
        if scopes:
            scope = scopes[0]
            version = (scope.get("version") or {}).get("id")
            for groups in record["results"].values():
                if not groups:
                    raise ValueError(("unexpected empty scope", scope))
                for group in groups:
                    for hit in group["hits"]:
                        if hit["source"] != scope["sourceAcronym"] or (version and hit["version"] != version):
                            raise ValueError(("pin/filter mismatch", scope, hit))
    return [r["results"] for r in rows]


if __name__ == "__main__":
    expected = list(probes(readonly(Path(sys.argv[1]) / "catalog.sqlite")))
    if len(sys.argv) == 2:
        for req in expected:
            print(json.dumps(req))
    else:
        previous = None
        for filename in sys.argv[2:]:
            with open(filename) as f:
                rows = list(map(json.loads, f))
            if len(rows) != len(expected) or any(
                    any(row["request"][k] != v for k, v in req.items()) for row, req in zip(rows, expected)):
                raise ValueError("missing or changed probe")
            results = check(rows)
            if previous is not None and results != previous:
                raise ValueError("unstable replay")
            previous = results
            print(filename, len(rows), "passed")
