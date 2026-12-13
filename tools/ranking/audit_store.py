"""Audit an offline ranking store. Source text markers are leads, never proof of definitions."""
import argparse
import collections
import contextlib
import gzip
import hashlib
import json
import sqlite3
import zipfile
from pathlib import Path


def readonly(path):
    return sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)


def raw_status(directory, digest):
    if not digest:
        return "missing hash"
    for suffix in (".gz", ".raw"):
        path = directory / (digest + suffix)
        if path.is_file():
            break
    else:
        return "no hash-named download"
    # Search bounded chunks and tolerate markers spanning chunk boundaries.
    markers = (b"IAO_0000115", b"skos:definition", b"<P97>", b"<P325>", b"<DEFINITION>",
               b"definitionNote", b"dc:description", b"dcterms:description", b"\ndef: ")
    found = set()
    with contextlib.ExitStack() as stack:
        stream = stack.enter_context(gzip.open(path) if suffix == ".gz" else path.open("rb"))
        if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
            return "hash mismatch"
        stream.seek(0)
        if zipfile.is_zipfile(stream):
            z = stack.enter_context(zipfile.ZipFile(stream))
            if len(z.namelist()) != 1:
                return "inspect archive master"
            stream = stack.enter_context(z.open(z.namelist()[0]))
        else:
            stream.seek(0)
        tail = b""
        while chunk := stream.read(1024 * 1024):
            block = tail + chunk
            found.update(m.decode().strip() for m in markers if m in block)
            if b"definition" in block.lower():
                found.add("definition text")
            tail = block[-64:]
    return ", ".join(sorted(found)) or "no known marker"


def definition_key(prop, lang, value):
    # Mirror SnapshotStore.servedDefinition, including Java String ordering.
    ranks = {"IAO:0000115": 0, "skos:definition": 1, "NCIT:DEFINITION": 2,
             "dcterms:description": 3, "dc:description": 4}
    return (0 if lang.lower().startswith("en") else 2 if lang else 1,
            ranks.get(prop, 5), value.encode("utf-16-be"))


def inspect_snapshot(path, idx, acr):
    best = {}
    with contextlib.closing(readonly(path)) as snap:
        if snap.execute("SELECT 1 FROM sqlite_master WHERE name='definition'").fetchone():
            for iri, prop, lang, value in snap.execute("""
                    SELECT iri,property,lang,value FROM definition d JOIN concept c
                    ON c.id=d.concept_id WHERE c.obsolete=0"""):
                key = definition_key(prop, lang or "", value)
                if iri not in best or key < best[iri][0]:
                    best[iri] = (key, value)
    defined = dict(idx.execute("""SELECT iri,definition FROM term WHERE acronym=?
                    AND obsolete=0 AND definition IS NOT NULL""", (acr,)))
    mismatch = sum(best[i][1] != defined.get(i) for i in best) + len(defined.keys() - best.keys())
    return len(best), sum(bool(v.strip()) for v in defined.values()), mismatch


def audit(root, cat, idx):
    stats = collections.defaultdict(dict)
    for a, kind, val in cat.execute("SELECT acronym, signal_kind, value FROM ontology_signal WHERE period=''"):
        stats[a][kind] = val if kind == "obo_active" else int(val)
    indexed = dict(idx.execute("SELECT acronym,version_id FROM indexed_snapshot"))
    prefixes = collections.defaultdict(list)
    for a, prefix in cat.execute("SELECT acronym,prefix FROM ontology_base_prefix ORDER BY prefix"):
        prefixes[a].append(prefix)
    for a, v, filename, sha, backend, ns in cat.execute("""
            SELECT acronym,version_id,file_path,file_hash,backend,raw_namespace
            FROM snapshot JOIN version_tag USING(acronym,version_id)
            JOIN ontology_source USING(acronym) WHERE tag='latest' ORDER BY acronym"""):
        s = stats[a]
        live = s.get("snapshot_non_obsolete_count")
        native = s.get("snapshot_native_count")
        snapshot, shown, diff = inspect_snapshot(root / filename, idx, a)
        try:
            raw = raw_status(root / "snapshots" / a / "raw", sha)
        except (OSError, ValueError, zipfile.BadZipFile, EOFError) as err:
            raw = type(err).__name__
        if indexed.get(a) != v or diff or shown != s.get("snapshot_total_def_count"):
            action = "reconcile release, served definition and index"
        elif shown:
            action = "compare coverage with earlier releases" if shown != live else "complete"
        elif raw.startswith(("no hash", "missing")):
            action = "locate or refetch exact release"
        elif raw == "no known marker":
            action = "verify format and source predicates"
        elif raw == "definition text":
            action = "review custom predicates without treating comments as definitions"
        else:
            action = "verify archive and replay extractor"
        sample = idx.execute("SELECT iri FROM term WHERE acronym=? AND obsolete=0 ORDER BY term_id LIMIT 1",
                             (a,)).fetchone()
        yield dict(acronym=a, version=v, backend=backend, sha256=sha, templates=s.get("cedar_template_count", 0),
                   live=live, native=native, snapshot=snapshot, indexed=shown, differences=diff,
                   example=sample[0] if sample else None, raw=raw, action=action, namespace=ns,
                   prefixes=prefixes[a], portal_retired=s.get("portal_retired"), obo_active=s.get("obo_active"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("store", type=Path)
    root = parser.parse_args().store
    with contextlib.closing(readonly(root / "catalog.sqlite")) as cat, \
            contextlib.closing(readonly(root / "search-index.sqlite")) as idx:
        for row in audit(root, cat, idx):
            print(json.dumps(row), flush=True)
