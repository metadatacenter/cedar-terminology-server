"""Summarize local public metadata responses. Never send private data to a provider."""
from collections import Counter, defaultdict
from hashlib import sha256
import json
from pathlib import Path
import re
import sys

from audit_store import readonly

# Restrict expansion to explicitly reviewed fields and CURIE namespaces.
PREFIXES = {"assay": {"EFO"}, "disease": {"MONDO", "PATO"}, "organism": {"NCBITaxon"},
            "tissue": {"UBERON", "CL"}, "go": {"GO"}}


def expand(field, value):
    prefix, sep, local = value.partition(":")
    if sep and prefix in PREFIXES[field] and re.fullmatch("[0-9]+", local):
        base = "http://www.ebi.ac.uk/efo/" if prefix == "EFO" else "http://purl.obolibrary.org/obo/"
        return base + prefix + "_" + local


def observations(name, data):
    if name == "collections":
        for c in data:
            if c["visibility"] != "PUBLIC" or c.get("is_pre_analysis"):
                continue
            unit = (c.get("doi") or c["collection_id"]).strip().lower()
            for d in c["datasets"]:
                if d.get("is_pre_analysis"):
                    continue
                for field in ("tissue", "assay", "disease", "organism"):
                    for item in d.get(field) or []:
                        ids = item["ontology_term_id"].split(" || ")
                        labels = (item.get("label") or "").split(" || ")
                        if len(ids) != len(labels):
                            yield field, unit, None, None
                            continue
                        for identifier, label in zip(ids, labels):
                            yield field, unit, expand(field, identifier), label
    elif name == "biosamples":
        for sample in data["_embedded"]["samples"]:
            for field, items in sample["characteristics"].items():
                for item in items:
                    for iri in item.get("ontologyTerms") or []:
                        yield field, sample["accession"], iri, None
    elif name == "quickgo":
        for r in data["results"]:
            if "NOT" in (r.get("qualifier") or "").split("|"):
                continue
            yield r["goEvidence"], r["reference"], expand("go", r["goId"]), None
    else:
        raise ValueError(name)


def assess(index, records):
    counts, by_field, units, labels = Counter(), Counter(), defaultdict(set), defaultdict(set)
    field_units = defaultdict(set)
    for field, unit, iri, label in records:
        counts["annotations"] += 1
        by_field[field] += 1
        if not iri or not unit:
            counts["unmapped"] += 1
            continue
        units[iri].add(unit)
        field_units[field, iri].add(unit)
        if label:
            labels[iri].add(label.casefold().strip())
    counts["distinct_iris"] = len(units)
    eligible = {}
    for iri, independent in units.items():
        hits = list(index.execute("SELECT acronym,pref_label FROM term INDEXED BY term_by_iri "
                                  "WHERE iri=? AND obsolete=0", (iri,)))
        if not hits:
            continue
        counts["exact_live"] += 1
        counts["multiple_sources"] += int(len({a for a, _ in hits}) > 1)
        if labels[iri]:
            # Require an unambiguous preferred-label agreement in the defining source.
            names = {(name or "").casefold().strip() for a, name in hits
                     if a.casefold() == iri.rsplit("/", 1)[-1].split("_")[0].casefold()}
            if len(labels[iri]) != 1 or names != labels[iri]:
                counts["label_or_owner_unconfirmed"] += 1
                continue
            counts["confirmed_label"] += 1
            if len(independent) >= 2:
                eligible[iri] = len(independent)
    by_context = defaultdict(dict)
    for (field, iri), observations_for_term in field_units.items():
        if iri in eligible and len(observations_for_term) >= 2:
            by_context[field][iri] = len(observations_for_term)
    return dict(counts=counts, fields=by_field, supported=eligible, by_context=by_context)


def run(directory, store):
    index = readonly(store / "search-index.sqlite")
    out = {}
    for name in ("collections", "biosamples", "quickgo"):
        raw = (directory / (name + ".json")).read_bytes()
        data = json.loads(raw)
        result = assess(index, observations(name, data))
        result.update(sha256=sha256(raw).hexdigest(), size=len(raw))
        if name == "collections":
            result.update(collections=len(data), datasets=sum(len(c["datasets"]) for c in data))
        else:
            result.update(records=len(data["results"] if name == "quickgo" else data["_embedded"]["samples"]))
        out[name] = result
    return out


if __name__ == "__main__":
    print(json.dumps(run(*map(Path, sys.argv[1:])), indent=2))
