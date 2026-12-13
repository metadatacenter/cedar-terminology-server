"""Triage zero-native sources with explicit claims. These results never change the served catalog."""
import collections
import json
from pathlib import Path
import sys

from audit_store import readonly

# Reviewed local source aliases. See README for registry evidence and scheme caveats.
ALIASES = {
    "http://semanticscience.org/resource/SIO_": "SIO",
    "https://semanticscience.org/resource/SIO_": "SIO",
    "http://purl.obolibrary.org/obo/MOD_": "MOD",
    "https://purl.obolibrary.org/obo/MOD_": "MOD",
}


def claims(rows):
    prefixes = collections.defaultdict(set)
    for row in rows:
        for prefix in row["prefixes"]:
            if prefix not in ("http://purl.obolibrary.org/obo/", "https://purl.obolibrary.org/obo/"):
                prefixes[prefix].add(row["acronym"])
    for prefix, owner in ALIASES.items():
        prefixes[prefix].add(owner)
    # Use a trie to avoid comparing every IRI with all catalog prefixes.
    tree = {}
    for prefix, names in prefixes.items():
        node = tree
        for char in prefix:
            node = node.setdefault(char, {})
        node[None] = names
    return tree


def classify(tree, acronym, iri):
    owners = set()
    node = tree
    for char in iri:
        if char not in node:
            break
        node = node[char]
        owners.update(node.get(None, ()))
    if len(owners) != 1:
        return "ambiguous" if owners else "unknown"
    alias = {"PSIMOD": "MOD", "APOLLO-SV": "APOLLO_SV"}.get(acronym, acronym)
    return "owner" if alias in owners else "import"


def inventory(idx, rows):
    tree = claims(rows)
    for row in rows:
        if row["native"]:
            continue
        a = row["acronym"]
        counts, examples = collections.Counter(), {}
        for iri, in idx.execute("SELECT iri FROM term WHERE acronym=? AND obsolete=0 ORDER BY term_id", (a,)):
            category = classify(tree, a, iri)
            counts[category] += 1
            examples.setdefault(category, iri)
        yield dict(source=a, backend=row["backend"], version=row["version"], templates=row["templates"],
                   counts=counts, examples=examples, namespace=row["namespace"])


if __name__ == "__main__":
    index = readonly(Path(sys.argv[1]) / "search-index.sqlite")
    for result in inventory(index, list(map(json.loads, sys.stdin))):
        print(json.dumps(result))
