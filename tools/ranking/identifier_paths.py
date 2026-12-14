"""Pair current and explicitly pinned searches for the identical local release."""
import argparse
from contextlib import closing
import json
from pathlib import Path

from audit_store import readonly
from completion import CASES, OBO, read, request, verify_request

LIMIT = 25


def controls(store, cases):
    with closing(readonly(store / "catalog.sqlite")) as catalog, \
            closing(readonly(store / "search-index.sqlite")) as index:
        for case in cases:
            if case["category"] != "identifier":
                continue
            name = case["term"].split("_")[0]
            iri = OBO + case["term"]
            current = catalog.execute("""SELECT version_id,file_path FROM snapshot JOIN version_tag
                USING(acronym,version_id) WHERE acronym=? AND tag='latest'""", (name,)).fetchone()
            indexed = index.execute("SELECT version_id FROM indexed_snapshot WHERE acronym=?", (name,)).fetchone()
            if not current or not indexed or indexed[0] != current[0]:
                raise ValueError(f"Unaligned release for {name}")
            version, path = current
            with closing(readonly(store / path)) as snapshot:
                if (not snapshot.execute("SELECT 1 FROM concept WHERE iri=?", (iri,)).fetchone()
                        or not index.execute("SELECT 1 FROM term INDEXED BY term_by_iri WHERE iri=? AND acronym=?",
                                             (iri, name)).fetchone()):
                    raise ValueError(f"Identifier absent from control data for {name}")
            scoped = dict(case, scope="source")
            scoped.pop("version", None)
            yield scoped, dict(scoped, scope="pinned", version=version)


def position(case, version, row, require_first=False):
    query = verify_request(case, row, LIMIT)
    expected = query["sources"][0]["sourceAcronym"]
    response = row["response"]
    blocks = [(s["sourceAcronym"], s["version"]["id"]) for s in response["sources"]]
    if blocks != [(expected, version)] or response["query"] != query["query"]:
        raise ValueError("Control response changed source, query or release")
    kind, = query["types"]
    page = response["results"][kind]
    hits = page["collection"]
    if (page["currentOffset"] != 0 or len(hits) > LIMIT
            or any(h["sourceAcronym"] != expected or h["type"] != kind for h in hits)):
        raise ValueError("Unexpected control page")
    matches = [i for i, hit in enumerate(hits, 1) if hit["termIri"] == OBO + case["term"]]
    if require_first:
        block, = response["sources"]
        if (matches != [1] or hits[0].get("matchType") != "identifier" or hits[0].get("matchedLabels")
                or block.get("served") != "local" or not block.get("sourceSystem")
                or any(hit.get("sourceSystem") != block["sourceSystem"] for hit in hits)
                or page["totalCount"] < len(hits)):
            raise ValueError(f"Expected one exact identifier in first place for {case['query']} ({case['scope']})")
    return matches[0] if matches else 0


def compare(pairs, records, require_first=False):
    rows = []
    records = iter(records)
    for current, pinned in pairs:
        version = pinned["version"]
        try:
            indexed = position(current, version, next(records), require_first)
            snapshot = position(pinned, version, next(records), require_first)
        except StopIteration:
            raise ValueError("Missing control response") from None
        rows.append(dict(query=current["query"], term=current["term"], version=version,
                         indexRank=indexed, snapshotRank=snapshot))
    if not rows or next(records, None) is not None:
        raise ValueError("Empty controls or extra responses")
    return dict(n=len(rows), indexHits=sum(bool(r["indexRank"]) for r in rows),
                snapshotHits=sum(bool(r["snapshotRank"]) for r in rows), cases=rows)


def experiment(pairs):
    for current, pinned in pairs:
        yield current, "hit", pinned["version"]
        yield pinned, "pinned", None
    # These must all leave ordinary search in charge.
    for query, term, scope, kind, status in [
        ("CL:0000066", "CL_0000066", "all", "class", "scope"),
        ("CL:0000066", "GO_0005634", "source", "class", "namespace"),
        ("epithelial cell", "CL_0000066", "source", "class", "text"),
        ("CL:0000066x", "CL_0000066", "source", "class", "text"),
        ("CL:999999999999999", "CL_0000066", "source", "class", "absent"),
        ("UO:0000009", "UO_0000009", "source", "branch", "leaf"),
        ("CL:0000066", "CL_0000066", "source", "ontology", "kind"),
    ]:
        yield dict(query=query, term=term, scope=scope, kind=kind), status, None


def check_experiment(pairs, records):
    times, skipped = [], 0
    for (case, expected, version), row in zip(experiment(pairs), records, strict=True):
        verify_request(case, row, LIMIT)
        hit = expected == "hit"
        target = dict(status=expected, source=case["term"].split("_")[0] if hit else None,
                      version=version, iri=OBO + case["term"] if hit else None)
        if row["result"] != target:
            raise ValueError(f"Unexpected exact lookup outcome for {case['query']}")
        if hit:
            times.append(dict(query=case["query"], p50ms=row["p50ms"], p95ms=row["p95ms"],
                              repetitions=row["repetitions"]))
        else:
            skipped += 1
    return dict(hits=len(times), skipped=skipped, timings=times)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("store", type=Path)
    cli.add_argument("responses", type=Path, nargs="?")
    cli.add_argument("--experiment", action="store_true")
    cli.add_argument("--require-first", action="store_true",
                     help="Fail unless indexed and pinned paths both rank the unique identifier first")
    args = cli.parse_args()
    if args.require_first and (args.experiment or args.responses is None):
        cli.error("--require-first needs paired search responses")
    pairs = list(controls(args.store, json.loads(CASES.read_bytes())))
    if args.responses is None:
        cases = ((case for case, _, _ in experiment(pairs)) if args.experiment
                 else (case for pair in pairs for case in pair))
        for case in cases:
            print(json.dumps(request(case, LIMIT)))
    else:
        records = read(args.responses)
        result = check_experiment(pairs, records) if args.experiment else compare(pairs, records, args.require_first)
        print(json.dumps(result, sort_keys=True))
