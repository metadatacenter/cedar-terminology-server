"""Freeze release-bound inference evidence without reading evaluation judgments."""
import argparse
from collections import Counter, defaultdict
from contextlib import closing
import json
from pathlib import Path
import sqlite3

from preference_cases import digest, require, rows

ALIASES = {"oboInOwl:hasExactSynonym", "skos:altLabel", "ncit:P90", "ncit:FULL_SYN"}
EXACT = ("skos:exactMatch", "owl:equivalentClass", "owl:sameAs",
         "http://www.w3.org/2004/02/skos/core#exactMatch",
         "http://www.w3.org/2002/07/owl#equivalentClass", "http://www.w3.org/2002/07/owl#sameAs")


def check_header(path, expected):
    with path.open("rb") as stream:
        h = stream.read(100)
    keys = ["fileChangeCounter", "pageCount", "schemaCookie", "versionValidFor"]
    token = {key: int.from_bytes(h[i:i+4], "big") for key, i in zip(keys, [24, 28, 40, 92])}
    token.update(pageSize=int.from_bytes(h[16:18], "big") or 65536, fileSize=path.stat().st_size)
    wal = Path(str(path)+"-wal")
    require(token == expected and not (wal.exists() and wal.stat().st_size), "Changed " + path.name)


def connect(path):
    db = sqlite3.connect(path.resolve().as_uri()+"?mode=ro", uri=True)
    db.execute("BEGIN")
    return db


def resolve_alias(index, source, label):
    """Only a unique active claimant in the whole source may receive an exact alias."""
    if len(label) < 3 or not any(c.isalpha() for c in label):
        return None
    expr = 'value : "' + label.replace('"', '""') + '" AND ont : o' + source.encode().hex()
    names = index.execute("""SELECT t.iri, n.property, n.value, n.lang FROM name_fts f
        JOIN name n ON n.name_id=f.rowid JOIN term t ON t.term_id=n.term_id
        WHERE name_fts MATCH ? AND t.acronym=? AND t.obsolete=0""", (expr, source))
    owners = set()
    found = False
    for iri, prop, value, lang in names:
        if " ".join(value.split()).casefold() != label:
            continue
        owners.add(iri)
        if len(owners) > 1:
            return None
        if prop in ALIASES and (lang or "").lower().split("-")[0] in ("", "en"):
            found = True
    return next(iter(owners)) if found else None


def mappings(db, iri):
    """Only named, direct equivalences. Genus, replacements and subclass edges are excluded."""
    if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='relation'").fetchone():
        return set()
    params = ",".join("?" for _ in EXACT)
    result = set()
    for a, b in [("subject_id", "object_id"), ("object_id", "subject_id")]:
        sql = f"""SELECT y.iri FROM concept x JOIN relation r ON r.{a}=x.id
                  JOIN concept y ON r.{b}=y.id WHERE x.iri=? AND r.predicate IN ({params})
                  AND y.obsolete=0 AND y.iri<>x.iri"""
        result.update(v for v, in db.execute(sql, (iri, *EXACT)))
    return result


def evidence(store, index, versions, training, stats):
    # Look up only training keys. An active saved IRI must never vote for a different alias owner.
    by_source = defaultdict(lambda: defaultdict(set))
    for row in training:
        by_source[row["source"].upper()][row["iri"]].add(row["label"])
    aliases, equivalents = defaultdict(set), defaultdict(set)
    for source, version in sorted(versions.items()):
        keys = by_source.get(source.upper())
        if not keys:
            continue
        path = store/"snapshots"/source/(version+".sqlite")
        require(path.resolve().is_relative_to((store/"snapshots").resolve()), "Invalid release path")
        with closing(connect(path)) as db:
            stats["source_snapshots"] += 1
            for iri, labels in keys.items():
                links = mappings(db, iri)
                if len(links) == 1:
                    equivalents[source, next(iter(links))].add(iri)
                    stats["direct_mappings"] += 1
                elif links:
                    stats["ambiguous_mappings"] += 1
                if db.execute("SELECT 1 FROM concept WHERE iri=? AND obsolete=0", (iri,)).fetchone():
                    stats["live_ids"] += 1
                    continue
                stats["inactive_or_missing_ids"] += 1
                for label in labels:
                    target = resolve_alias(index, source, label)
                    if target:
                        aliases[source, target].add(label)
                        stats["unique_aliases"] += 1
    return aliases, equivalents


def prepare(store, capture, plan, output):
    meta = json.loads((plan/"manifest.json").read_text())
    require(meta["capture"] == digest(capture/"manifest.json"), "Wrong capture")
    manifest = json.loads((capture/"manifest.json").read_text())
    ctx = manifest["servingContext"]
    config = ctx["rankingConfig"]
    require(config["rankingEnabled"] and not config["definitionBeforePrior"], "Unsupported ranking config")
    catalog, index = store/"catalog.sqlite", store/"search-index.sqlite"

    def verify():
        check_header(catalog, ctx["catalogHeaderToken"])
        check_header(index, ctx["indexHeaderToken"])
        require(digest(capture/"evidence.jsonl") == manifest["evidenceSha256"], "Changed definitions")
        for key in ("training", "groups"):
            require(meta[key] == digest(plan/(key+".jsonl")), "Wrong " + key)

    verify()
    stats = Counter()
    with closing(connect(catalog)) as cat, closing(connect(index)) as db:
        versions = dict(db.execute("SELECT acronym,version_id FROM indexed_snapshot"))
        priors = {s: (v, retired) for s, v, retired in cat.execute(
            "SELECT acronym,prior_score,retired FROM ontology_prior WHERE computed_at=? AND formula_version=?",
            (ctx["rankingComputedAt"], ctx["rankingFormulaVersion"]))}
        aliases, equivalents = evidence(store, db, versions, rows(plan/"training.jsonl"), stats)
    output.mkdir(mode=0o700)
    groups = iter(rows(plan/"groups.jsonl"))
    group = next(groups, None)
    with (output/"signals.jsonl").open("x") as out:
        for batch in rows(capture/"evidence.jsonl"):
            while group and group["id"].rsplit("/", 1)[0] == batch["id"]:
                key = group["id"].rsplit("/", 1)[1]
                facts = iter(batch["evidence"].get(key, []))
                values = []
                for row in group["rows"]:
                    s, iri = row["source"], row["iri"]
                    require(versions.get(s) == row["version"] and s in priors, "Stale source or prior")
                    prior, retired = priors[s]
                    defined = False
                    if not row["obsolete"]:
                        fact = next(facts, None)
                        require(fact and (fact["source"], fact["iri"]) == (s, iri), "Misaligned evidence")
                        defined = bool((fact["definition"] or "").strip())
                    score = int(1000*(prior + (config["definitionBonus"] if defined else 0)) + 0.5)/1000
                    values.append(dict(score=score, retired=bool(retired), aliases=sorted(aliases[s, iri]),
                                       equivalents=sorted(equivalents[s, iri])))
                require(next(facts, None) is None, "Excess evidence")
                print(json.dumps(dict(id=group["id"], values=values)), file=out)
                stats["groups"] += 1
                group = next(groups, None)
    require(group is None and stats["groups"] == meta["counts"]["replayed"], "Incomplete groups")
    verify()
    info = dict(plan=digest(plan/"manifest.json"), signals=digest(output/"signals.jsonl"), counts=stats)
    (output/"manifest.json").write_text(json.dumps(info, indent=2))
    print(dict(stats), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("store", "capture", "plan", "output"):
        parser.add_argument(arg, type=Path)
    parser.add_argument("--folds", action="store_true")
    args = parser.parse_args()
    if args.folds:
        args.output.mkdir(mode=0o700)
        for i in range(5):
            prepare(args.store, args.capture, args.plan/str(i), args.output/str(i))
    else:
        prepare(args.store, args.capture, args.plan, args.output)
