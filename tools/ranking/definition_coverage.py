"""Follow audit_store with exact subject checks for RDF/XML and previous-release coverage."""
import argparse
import collections
import contextlib
import gzip
import hashlib
import json
from pathlib import Path
import sqlite3
import sys
import zipfile
import xml.etree.ElementTree as ET

from audit_store import readonly

ABOUT = "{http://www.w3.org/1999/02/22-rdf-syntax-ns#}about"
PREDICATES = {
    "{http://purl.obolibrary.org/obo/}IAO_0000115",
    "{http://www.geneontology.org/formats/oboInOwl#}hasDefinition",
    "{http://www.ebi.ac.uk/efo/}definition",
    "{http://www.radlex.org/RID/}Definition",
    "{http://purl.bioontology.org/NEMO/ontology/NEMO_annotation_properties.owl#}definition",
    "{http://purl.bioontology.org/NEMO/ontology/NEMO_annotation_properties.owl#}onto_definition",
    "{http://www.w3.org/2004/02/skos/core#}definition",
    "{http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#}P97",
    "{http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#}P325",
    "{http://purl.org/dc/terms/}description",
    "{http://purl.org/dc/elements/1.1/}description",
    "{http://bioportal.bioontology.org/ontologies/FISHO#}definition",
    "{http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#}ALT_DEFINITION",
    "{http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#}DEFINITION",
    "{http://ncicb.nci.nih.gov/xml/owl/EVS/ctcae5.owl#}ALT_DEFINITION",
    "{http://ncicb.nci.nih.gov/xml/owl/EVS/ctcae5.owl#}DEFINITION",
    "{http://opendata.inra.fr/ATOL/}definitionByCirad",
    "{http://purl.bioontology.org/net/brunel/panda#}hasDefinition",
    "{http://purl.bioontology.org/ontology/phenX/}Definition",
    "{http://purl.obolibrary.org/obo/}Definition",
    "{http://purl.obolibrary.org/obo/LMMA/LMMA.owl#}definition",
    "{http://purl.org/autism-ontology/1.0/autism-rules.owl#}has_definition",
    "{http://purl.org/imbi/ru-meta.owl#}definition",
    "{http://purl.org/stemnet/HLA#}definition",
    "{http://purl.org/stemnet/MHC#}definition",
    "{http://rds.posccaesar.org/2008/07/OWL/ISO-15926-2_2003_annotations#}definition",
    "{http://www.CareLex.org/2012/carelex.owl#}Definition",
    "{http://www.loc.gov/mads/rdf/v1#}definitionNote",
    "{http://www.lungmap.net/ontologies/database#}definition",
    "{http://www.pepathway.org/peo/1.2#}Definitions",
    "{http://www.phoc.org.cn/pmo/class/}Definition",
    "{http://www.stkos-ontology/domain/plantbiodiversity#}definition",
    "{http://www.w3.org/ns/prov#}definition",
    "{https://bioportal.bioontology.org/ontologies/STMSO#}definition",
}


def annotations(stream, live):
    # Direct literals only. Keep descriptions and other possible predicates separate.
    counts = collections.Counter()
    concepts = set()
    file_bases = {i.partition("#")[0] for i in live if i.startswith("file:/") and "#" in i}
    stack = []
    for event, node in ET.iterparse(stream, events=("start", "end")):
        if event == "start":
            stack.append(node)
            continue
        stack.pop()
        if stack and node.text and node.text.strip():
            iri = stack[-1].get(ABOUT)
            if iri and iri.startswith("#") and len(file_bases) == 1:
                iri = next(iter(file_bases)) + iri
            if iri in live:
                if node.tag in PREDICATES:
                    counts[node.tag] += 1
                    if not node.tag.endswith("}description"):
                        concepts.add(iri)
                elif "defin" in node.tag.lower() and not node.tag.endswith("}isDefinedBy"):
                    counts["inspect " + node.tag] += 1
        node.clear()
        if stack:
            stack[-1].remove(node)
    return dict(predicates=counts, direct_definitions=len(concepts))


def inspect(root, cat, row, all_sources=False):
    a, v = row["acronym"], row["version"]
    result = {}
    prior = cat.execute("""SELECT file_path,version_id FROM snapshot WHERE acronym=? AND version_id!=?
                        AND released_at < (SELECT released_at FROM snapshot WHERE acronym=? AND version_id=?)
                        ORDER BY released_at DESC,version_id LIMIT 1""", (a, v, a, v)).fetchone()
    if prior:
        with contextlib.closing(readonly(root / prior[0])) as old:
            if old.execute("SELECT 1 FROM sqlite_master WHERE name='definition'").fetchone():
                live, = old.execute("SELECT count(*) FROM concept WHERE obsolete=0").fetchone()
                defined, = old.execute("""SELECT count(DISTINCT concept_id) FROM definition
                    JOIN concept ON concept.id=concept_id WHERE obsolete=0""").fetchone()
                result.update(previous=prior[1], previous_live=live, previous_defined=defined)
    if row["indexed"] or not (all_sources or row["templates"]):
        return result
    raw = root / "snapshots" / a / "raw"
    for suffix in (".gz", ".raw"):
        path = raw / (row["sha256"] + suffix)
        if path.is_file():
            break
    else:
        return dict(result, review="locate original")
    with contextlib.ExitStack() as stack:
        stream = stack.enter_context(gzip.open(path) if suffix == ".gz" else path.open("rb"))
        if hashlib.file_digest(stream, "sha256").hexdigest() != row["sha256"]:
            return dict(result, review="verify original hash")
        stream.seek(0)
        magic = stream.read(4)
        stream.seek(0)
        if magic.startswith(b"PK"):
            archive = stack.enter_context(zipfile.ZipFile(stream))
            if len(archive.namelist()) != 1:
                return dict(result, review="identify archive master")
            stream = stack.enter_context(archive.open(archive.namelist()[0]))
        elif magic.startswith(b"\x1f\x8b"):
            stream = stack.enter_context(gzip.GzipFile(fileobj=stream))
        if not stream.read(512).removeprefix(b"\xef\xbb\xbf").lstrip().startswith(b"<"):
            return dict(result, review="inspect alternate serialization")
        stream.seek(0)
        filename, = cat.execute("SELECT file_path FROM snapshot WHERE acronym=? AND version_id=?", (a, v)).fetchone()
        with contextlib.closing(readonly(root / filename)) as db:
            live = {i for i, in db.execute("SELECT iri FROM concept WHERE obsolete=0")}
        try:
            result.update(annotations(stream, live))
        except ET.ParseError:
            return dict(result, review="inspect XML syntax or alternate serialization")
    if result["direct_definitions"]:
        return dict(result, review="recover missed direct definitions")
    if result["predicates"]:
        return dict(result, review="adjudicate descriptive/custom predicates")
    return dict(result, review="no recognized direct literal, inspect indirect annotations")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--all-sources", action="store_true")
    args = parser.parse_args()
    root = args.root
    cat = readonly(root / "catalog.sqlite")
    for row in map(json.loads, sys.stdin):
        try:
            extra = inspect(root, cat, row, args.all_sources)
        except (sqlite3.Error, OSError, EOFError, zipfile.BadZipFile) as error:
            extra = dict(review=type(error).__name__)
        print(json.dumps({**row, **extra}), flush=True)
