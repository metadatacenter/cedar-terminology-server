"""Validate definition-only candidates against a frozen selection, including untouched older pins."""
import contextlib
import hashlib
import json
from pathlib import Path
import sys

from audit_store import inspect_snapshot, readonly


def require(condition, detail):
    if not condition:
        raise ValueError(detail)


def verify_db(db, name):
    db.execute("PRAGMA cache_size=-768000")
    require(db.execute("PRAGMA integrity_check").fetchall() == [("ok",)], name + " integrity")
    require(not db.execute("PRAGMA foreign_key_check").fetchone(), name + " foreign keys")
    print(name, "ok", flush=True)


def fingerprint(db, table):
    digest = hashlib.sha256()
    for row in db.execute("SELECT * FROM " + table):
        digest.update(json.dumps(row).encode())
    return digest.hexdigest()


def verify(base, candidate, sources=("NCIT", "UBERON")):
    cat, other = (readonly(root / "catalog.sqlite") for root in (base, candidate))
    idx = readonly(candidate / "search-index.sqlite")
    verify_db(other, "catalog")
    for table in ("version_tag", "snapshot"):
        require(fingerprint(cat, table) == fingerprint(other, table), table)
    latest = dict(other.execute("SELECT acronym,version_id FROM version_tag WHERE tag='latest'"))
    require(latest == dict(idx.execute("SELECT acronym,version_id FROM indexed_snapshot")), "index drift")
    priors = dict(other.execute("SELECT acronym,prior_score FROM ontology_prior WHERE formula_version='v1'"))
    require(set(priors) == set(latest) and all(0 <= p <= 1 for p in priors.values()), "prior coverage")
    print(len(latest), min(priors.values()), max(priors.values()),
          idx.execute("SELECT sum(term_count) FROM indexed_snapshot").fetchone())
    for a in sources:
        require(a in latest, "unknown repair target " + a)
        for v, filename in cat.execute("SELECT version_id,file_path FROM snapshot WHERE acronym=?", (a,)):
            left, right = base / filename, candidate / filename
            if latest[a] != v:
                with left.open("rb") as x, right.open("rb") as y:
                    require(hashlib.file_digest(x, "sha256").digest() == hashlib.file_digest(y, "sha256").digest(),
                            "changed historical pin " + filename)
                continue
            with contextlib.closing(readonly(left)) as old, contextlib.closing(readonly(right)) as new:
                verify_db(new, a)
                for table in ("concept", "label", "edge", "root", "closure"):
                    require(fingerprint(old, table) == fingerprint(new, table), a + " " + table)
                print(a, new.execute("""SELECT count(*),count(DISTINCT concept_id),count(DISTINCT
                    CASE WHEN obsolete=0 THEN concept_id END) FROM definition JOIN concept ON concept_id=id""").fetchone())
                print(a, new.execute("""SELECT property,count(*) FROM definition GROUP BY property""").fetchall())
            selected, shown, diff = inspect_snapshot(right, idx, a)
            require(diff == 0 and selected == shown and shown > 0, a + " definitions")
            print(a, "indexed", shown, "prior", priors[a], flush=True)
            for row in idx.execute("""SELECT iri,pref_label,substr(definition,1,88) FROM term WHERE acronym=?
                                    AND lower(pref_label) IN ('heart','liver') AND obsolete=0""", (a,)):
                print(*row)
    verify_db(idx, "index")


if __name__ == "__main__":
    verify(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3:] or ("NCIT", "UBERON"))
