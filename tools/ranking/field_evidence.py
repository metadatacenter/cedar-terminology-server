"""Private field context harvest for offline experiments. Never submit field text to a service."""
import json
from pathlib import Path
import re
import sys
import unicodedata
from urllib.parse import urlsplit

from usage_evidence import Snapshot, acronym_of, digest


def normalize(text):
    text = unicodedata.normalize("NFKC", text or "")
    text = re.sub(r"(?<=[a-z])(?=[A-Z])", " ", text)
    return " ".join(re.findall(r"[^\W_]+", text.casefold()))


def property_kind(iri):
    if not iri:
        return "missing_or_ambiguous"
    parts = urlsplit(iri)
    if parts.hostname and any(parts.hostname == root or parts.hostname.endswith("." + root)
                              for root in ("metadatacenter.org", "metadatacenter.net")):
        return "cedar"
    return "external" if parts.scheme else "unresolved"


def links(node):
    return {digest(node[key]) for key in ("@id", "pav:derivedFrom", "pav:previousVersion") if node.get(key)}


def sources(field):
    vc = field["_valueConstraints"]
    out = []
    for item in vc.get("classes") or []:
        if not isinstance(item, dict):
            out.append({})
            continue
        src = item.get("source")
        display = re.search(r"\(([^()\s/]+)\)\s*$", src or "")
        a = display[1] if display else acronym_of(src)
        out.append(dict(source=a if a != "Unknown Ontology" else None, iri=item.get("uri"),
                        version=item.get("version") or item.get("versionId")))
    return out


def walk(container, lineage, creators, path=()):
    props = container.get("properties") or {}
    mappings = ((props.get("@context") or {}).get("properties") or {})
    labels = (container.get("_ui") or {}).get("propertyLabels") or {}
    for key, raw in props.items():
        if key.startswith("@") or not isinstance(raw, dict):
            continue
        child = raw.get("items", raw)
        if not isinstance(child, dict):
            continue
        here = (*path, key)
        family = lineage | links(child)
        owner = child.get("pav:createdBy")
        authors = creators | ({digest(owner)} if owner else set())
        vc = child.get("_valueConstraints") or {}
        if any(vc.get(k) for k in ("classes", "branches", "ontologies", "valueSets")):
            choices = sources(child)
            values = (mappings.get(key) or {}).get("enum") or []
            iri = values[0] if len(values) == 1 and isinstance(values[0], str) else None
            name = normalize(child.get("schema:name"))
            label = normalize(labels.get(key)) or name or normalize(key)
            scopes = {acronym_of(v.get("acronym") or v.get("source"))
                      for k in ("branches", "ontologies") for v in vc.get(k) or [] if isinstance(v, dict)}
            yield dict(scopes=sorted(s for s in scopes if s), name=name, label=label, key=normalize(key), prop=iri, kind=property_kind(iri),
                       path=digest(here), family=sorted(family), authors=sorted(authors),
                       creator=digest(owner) if owner else None, choices=choices,
                       branch=bool(vc.get("branches")), ontology=bool(vc.get("ontologies")),
                       value_set=bool(vc.get("valueSets")))
        if "properties" in child and not vc.get("classes"):
            yield from walk(child, family, authors, here)


def harvest(archive):
    for entry, body in Snapshot(archive).artifacts(["template", "element"]):
        doc = json.loads(body)
        owner = doc.get("pav:createdBy")
        fields = list(walk(doc, links(doc), {digest(owner)} if owner else set()))
        structure = digest(sorted(f["path"] for f in fields))
        for field in fields:
            field.update(structure=structure, artifact=entry["type"])
            yield field


if __name__ == "__main__":
    for row in harvest(Path(sys.argv[1])):
        print(json.dumps(row, separators=(",", ":")))
