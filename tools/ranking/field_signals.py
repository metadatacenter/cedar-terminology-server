"""Infer ontology preferences using fields from an earlier, local artifact snapshot."""
from collections import Counter, defaultdict
import re
from contextlib import closing

from audit_store import readonly
from field_evidence import normalize
from signal_replay import load_catalog_data, native

STOP = set("the and or with for of a an in to type name value field data please specify enter select add".split())


def tokens(name):
    return {w for w in normalize(name).split() if len(w) >= 3 and w not in STOP and not w.isdigit()}


def related(left, right):
    return bool(left and right and 2 * len(left & right) >= len(left | right))


def separate(case, ref, candidates):
    """Reject common identities, field paths and label-group answers before voting."""
    return (case["creator"] and ref["creator"] and case["structure"] != ref["structure"]
            and set(case["family"]).isdisjoint(ref["family"])
            and set(case["authors"]).isdisjoint(ref["authors"])
            and all(choice.get("iri") not in candidates for choice in ref["choices"]))


def consensus(records, with_scope=False, minimum=2):
    """One unambiguous vote per field creator. A tie produces no hint."""
    by_creator = defaultdict(set)
    for r in records:
        sources = {c["source"] for c in r["choices"] if c.get("source")}
        if with_scope:
            sources.update(r["scopes"])
        by_creator[r["creator"]].update(sources)
    counts = Counter(next(iter(v)) for v in by_creator.values() if len(v) == 1)
    if counts:
        name, n = counts.most_common(1)[0]
        if n >= minimum and 3*n >= 2*sum(counts.values()):
            return name
    return None


def properties(store):
    db = readonly(store / "search-index.sqlite")
    entries = defaultdict(set)
    labels = defaultdict(set)
    for iri, acronym, label in db.execute("SELECT iri,acronym,label FROM property_index WHERE obsolete=0"):
        entries[iri].add(acronym)
        if label:
            labels[iri].add(normalize(label))
    db.close()
    return entries, labels


class FieldSignals:
    def __init__(self, train, indexed):
        self.indexed = indexed
        self.by_token = defaultdict(set)
        self.by_name = defaultdict(set)
        self.by_iri = defaultdict(set)
        self.rows = train
        self.words = {}
        for i, field in enumerate(train):
            if not field["creator"]:
                continue
            if field["name"]:
                self.by_name[field["name"]].add(i)
            if field["kind"] == "external":
                self.by_iri[field["prop"]].add(i)
            self.words[i] = tokens(field["name"])
            for token in self.words[i]:
                self.by_token[token].add(i)

    def infer(self, case, candidates, offered):
        words = tokens(case["name"])
        exact = self.by_name.get(case["name"], set())
        near = set().union(*(self.by_token[w] for w in words))
        similar = {i for i in near if related(words, self.words[i])}
        mapped = self.by_iri.get(case["prop"], set())
        allowed = {i for i in exact | similar | mapped if separate(case, self.rows[i], candidates)}

        def vote(keys, **kwargs):
            return consensus((self.rows[i] for i in allowed & keys), **kwargs)

        # A property may occur in several ontologies. Never infer a unique source from a mirror.
        owners = self.indexed.get(case["prop"], set()) if case["kind"] == "external" else set()
        mentioned = {s for s in offered if len(s) >= 3 and re.search(
            r"(?<!\w)" + re.escape(normalize(s)) + r"(?!\w)", case["name"])}
        hints = dict(name=vote(exact), similar=vote(similar), property=vote(mapped),
                     name_with_scopes=vote(exact, with_scope=True),
                     property_with_scopes=vote(mapped, with_scope=True),
                     indexed=next(iter(owners)) if len(owners) == 1 else None,
                     acronym=next(iter(mentioned)) if len(mentioned) == 1 else None,
                     one_creator=vote(exact, minimum=1))
        # Primary signal is a learned association with an explicit term source.
        sources = {hints[k] for k in ("name", "property") if hints[k]}
        hints["combined"] = next(iter(sources)) if len(sources) == 1 else None
        flags = dict(raw_name=bool(exact), other_name=bool(exact & allowed),
                     other_similar=bool(similar & allowed), other_property=bool(mapped & allowed),
                     indexed=bool(owners), external=case["kind"] == "external")
        return hints, flags


def lexical(case, request, response, property_labels):
    """Match only distinctive context words outside the label the user typed."""
    query = request["query"]
    hits = [h for h in response["results"]["class"]["collection"]
            if h["termLabel"].lower() == query.lower()][:5]
    labels = property_labels.get(case["prop"], set())
    query_words = tokens(query)
    features = {"name": tokens(case["label"]),
                "property": tokens(next(iter(labels))) if len(labels) == 1 else set()}
    descriptors = {"parent": [], "definition": []}
    for h in hits:
        parents = [p.get("termLabel") or "" for p in h.get("path") or []]
        descriptors["parent"].append(tokens(" ".join(parents)))
        descriptors["definition"].append(tokens(h.get("definition")))
    out = {}
    for context, words in features.items():
        for kind, candidates in descriptors.items():
            overlaps = [len((words - query_words) & v) for v in candidates]
            best = max(overlaps, default=0)
            winner = None
            if best > 0 and overlaps.count(best) == 1:
                i = overlaps.index(best)
                a = hits[i]["sourceAcronym"]
                if not any(h["sourceAcronym"] == a for h in hits[:i]):
                    winner = a
            out[context + "_" + kind] = winner
    return out


def ancestor(db, mapped, term):
    """Positive evidence only. A class used as a field predicate is not a declared range."""
    return mapped != term and db.execute("""
        SELECT 1 FROM closure x JOIN concept a ON a.id=x.ancestor_id
        JOIN concept d ON d.id=x.descendant_id
        WHERE a.iri=? AND d.iri=? AND a.obsolete=0 AND d.obsolete=0
        """, (mapped, term)).fetchone() is not None


class MappedClasses:
    def __init__(self, store, iris):
        _, _, prefixes = load_catalog_data(store / "catalog.sqlite")
        with closing(readonly(store / "catalog.sqlite")) as db:
            self.files = {(a, v): store / path for a, v, path in db.execute(
                "SELECT acronym, version_id, file_path FROM snapshot")}
        self.owners = {}
        with closing(readonly(store / "search-index.sqlite")) as db:
            for iri in iris:
                owners = {a for a, in db.execute("SELECT acronym FROM term WHERE iri=? AND obsolete=0", (iri,))
                          if native(a, iri, prefixes)}
                if len(owners) == 1:
                    self.owners[iri] = next(iter(owners))

    def hints(self, iri, hits, versions):
        source = self.owners.get(iri)
        result = dict(class_source=source, class_ancestor=None)
        path = self.files.get((source, versions.get(source)))
        # Use the same source occurrence that propose() would promote.
        term = next((t for a, t in hits[:5] if a == source), None)
        if term and path:
            with closing(readonly(path)) as db:
                if ancestor(db, iri, term):
                    result["class_ancestor"] = source
        return result
