"""Independent RDF scan of selected originals. Writes predicate counts, never literal text."""
from collections import Counter
from contextlib import ExitStack, closing
import gzip
import hashlib
import json
from pathlib import Path
import sys
import zipfile
from urllib.parse import urljoin
import xml.etree.ElementTree as ET

from audit_store import readonly


def original(stack, directory, digest):
    for suffix in (".gz", ".raw"):
        p = directory / (digest + suffix)
        if p.is_file():
            break
    else:
        raise FileNotFoundError("no original")
    stream = stack.enter_context(gzip.open(p) if suffix == ".gz" else p.open("rb"))
    if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
        raise ValueError("digest mismatch")
    stream.seek(0)
    magic = stream.read(4)
    stream.seek(0)
    if magic.startswith(b"PK"):
        archive = stack.enter_context(zipfile.ZipFile(stream))
        files = [m for m in archive.infolist() if not m.is_dir()]
        if len(files) != 1:
            raise ValueError("select archive master")
        stream = stack.enter_context(archive.open(files[0]))
    elif magic.startswith(b"\x1f\x8b"):
        stream = stack.enter_context(gzip.GzipFile(fileobj=stream))
    return stream


def owl_xml(stream, live):
    """Look only at literal annotations directly on named subjects."""
    prefixes = {}
    matched = set()
    counts = Counter()
    owl = "{http://www.w3.org/2002/07/owl#}"

    parser = ET.iterparse(stream, events=("start", "end"))
    _, root = next(parser)
    base = root.get("{http://www.w3.org/XML/1998/namespace}base", "")

    def iri(node):
        if node.tag == owl + "IRI" or "IRI" in node.attrib:
            value = node.get("IRI") or node.text or ""
            return base.partition("#")[0] + value if value.startswith("#") else urljoin(base, value)
        value = node.get("abbreviatedIRI") or node.text or ""
        prefix, _, local = value.partition(":")
        if prefix in prefixes:
            return prefixes[prefix] + local
        return None

    for event, node in parser:
        if event == "start":
            continue
        if node.tag == owl + "Prefix":
            prefixes[node.get("name", "").rstrip(":")] = node.get("IRI")
        elif node.tag == owl + "Class":
            subject = iri(node)
            if subject in live:
                matched.add(subject)
        elif node.tag == owl + "AnnotationAssertion" and len(node) >= 3:
            prop, subject, value = node[-3:]
            key = iri(subject)
            if key in live:
                matched.add(key)
                if value.tag == owl + "Literal" and (value.text or "").strip() and iri(prop):
                    counts[iri(prop)] += 1
            node.clear()
    return matched, counts


def xml_fallback(stream, live):
    """For invalid RDF, count direct XML literal leads only. Never feed this to ingestion."""
    rdf = "{http://www.w3.org/1999/02/22-rdf-syntax-ns#}"
    matched = set()
    counts = Counter()
    parser = ET.iterparse(stream, events=("start", "end"))
    _, root = next(parser)
    base = root.get("{http://www.w3.org/XML/1998/namespace}base", "")
    for event, node in parser:
        if event != "end":
            continue
        subject = node.get(rdf + "about")
        if subject is None and node.get(rdf + "ID"):
            subject = "#" + node.get(rdf + "ID")
        if subject:
            subject = urljoin(base, subject)
            if subject in live:
                matched.add(subject)
                for prop in node:
                    if not len(prop) and (prop.text or "").strip():
                        counts[prop.tag.lstrip("{").replace("}", "")] += 1
            node.clear()
    return matched, counts


def scan(root, cat, acronym):
    import pyoxigraph as rdf

    version, digest, path = cat.execute("""
        SELECT version_id,file_hash,file_path FROM snapshot JOIN version_tag USING(acronym,version_id)
        WHERE tag='latest' AND acronym=?""", (acronym,)).fetchone()
    with closing(readonly(root / path)) as db:
        live = {iri for iri, in db.execute("SELECT iri FROM concept WHERE obsolete=0")}
    with ExitStack() as stack:
        stream = original(stack, root / "snapshots" / acronym / "raw", digest)
        start = stream.read(16384).removeprefix(b"\xef\xbb\xbf").lstrip()
        stream.seek(0)
        if b"<Ontology " in start or b"<Ontology\n" in start:
            matched, literals = owl_xml(stream, live)
            return dict(version=version, sha256=digest, live=len(live), matched=len(matched),
                        syntax="OWL/XML", literals=literals)
        fmt = rdf.RdfFormat.RDF_XML if start.startswith((b"<?xml", b"<rdf:", b"<!", b"<Ontology")) else rdf.RdfFormat.TURTLE
        matched = set()
        literals = Counter()
        try:
            for triple in rdf.parse(stream, format=fmt, base_iri="urn:cedar:local:"):
                if not isinstance(triple.subject, rdf.NamedNode) or triple.subject.value not in live:
                    continue
                matched.add(triple.subject.value)
                if isinstance(triple.object, rdf.Literal) and triple.object.value.strip():
                    literals[triple.predicate.value] += 1
        except SyntaxError:
            if fmt != rdf.RdfFormat.RDF_XML:
                raise
            stream.seek(0)
            matched, literals = xml_fallback(stream, live)
            fmt = "XML only (invalid or unsupported RDF)"
        return dict(version=version, sha256=digest, live=len(live), matched=len(matched),
                    syntax=str(fmt), literals=literals)


if __name__ == "__main__":
    root = Path(sys.argv[1])
    cat = readonly(root / "catalog.sqlite")
    for a in sys.argv[2:]:
        try:
            result = scan(root, cat, a)
        except (ValueError, SyntaxError, OSError, EOFError, zipfile.BadZipFile) as e:
            result = dict(error=type(e).__name__, line=getattr(e, "lineno", None))
        print(json.dumps(dict(acronym=a, **result)), flush=True)
