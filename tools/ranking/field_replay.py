"""Compare source predictions to saved terms and untouched local responses. Aggregate output only."""
from collections import Counter, defaultdict
import json
from pathlib import Path
import sys

from audit_store import readonly
from benchmark import paired, rank
from field_signals import FieldSignals, MappedClasses, properties, lexical
from shadow_cohort import apply, check_pins
from shadow_search import targets
from third_shadow import compare, lookup, peer, propose
from usage_evidence import digest


def inventory(fields, indexed):
    owners = [indexed.get(f["prop"], set()) for f in fields]
    return dict(n=len(fields), names=len({f["name"] for f in fields if f["name"]}),
                named=sum(bool(f["name"]) for f in fields),
                label_differs=sum(f["name"] != f["label"] for f in fields),
                creator_missing=sum(not f["creator"] for f in fields),
                property_kinds=Counter(f["kind"] for f in fields),
                distinct_properties=len({f["prop"] for f in fields if f["prop"]}),
                indexed=sum(bool(group) for group in owners), unique_provider=sum(len(group)==1 for group in owners))


def evaluate(previous, record, hints, evidence):
    args = (record["request"], record["response"], previous, evidence)
    existing = peer(previous)
    graduated = compare(*args, "graduated")[0]
    protected = compare(*args)[0]
    decisions = dict(control=None, graduated=graduated, protected=protected)
    # Test a veto separately from a new first-choice preference.
    for key, source in hints.items():
        oppose = source and existing and source != existing
        decisions["veto_"+key] = None if oppose else graduated
        decisions["first_"+key] = (propose(*args, source, .12)[0] if source and not previous else None)
        decisions["field_"+key] = (propose(*args, source, 2)[0] if source else None)
    if "combined" in hints:
        decisions["combined_policy"] = decisions["first_combined"] if not previous else decisions["veto_combined"]
    for short, key in (("ancestor", "class_ancestor"), ("definition", "name_definition"), ("parent", "name_parent")):
        if key in hints:
            decisions[short + "_first"] = graduated if previous else decisions["first_" + key]
    return decisions


def summary(rows):
    if not rows:
        return {"n": 0}
    sources, policies = rows[0]["hints"], rows[0]["ranks"]
    stats = dict(n=len(rows), flags=Counter(k for r in rows for k,v in r["flags"].items() if v),
                 hints={}, policies={})
    for key in sources:
        voted = [r for r in rows if r["hints"][key]]
        warning = [r for r in voted if r["prior"] and r["prior"] != r["hints"][key]]
        stats["hints"][key] = dict(votes=len(voted), exact=sum(r["hints"][key]==r["target"] for r in voted),
            offered=sum(r["hints"][key] in r["offered"] for r in voted),
            switches_flagged=sum(r["switch"] for r in warning), false_alarms=sum(not r["switch"] for r in warning),
            correct_alternative=sum(r["hints"][key]==r["target"] for r in warning))
    for key in policies:
        changes = [int(0<r["ranks"][key]<=3) - int(0<r["ranks"]["control"]<=3) for r in rows]
        stats["policies"][key] = dict(top3=sum(0<r["ranks"][key]<=3 for r in rows),
            moves=sum(r["moved"][key] for r in rows), wins=changes.count(1), losses=changes.count(-1))
    return stats


def run(work, store, train_path, test_path, live, pins):
    def read(path):
        with path.open() as f:
            return list(map(json.loads, f))
    train, fields = read(train_path), read(test_path)
    indexed, labels = properties(store)
    explicit = [f for f in fields if f["choices"]]
    classes = MappedClasses(store, {f["prop"] for f in explicit if f["kind"] == "external"})
    signals = FieldSignals(train, indexed)
    tasks = {(a, i): (q, v) for q, (a, i, v), _ in targets(work) if q.isascii() and len(q) >= 3}
    excluded = defaultdict(set)
    for (_, iri), (q, _) in tasks.items():
        excluded[q].add(iri)
    seen = {(f["name"], f["prop"], c.get("source"), c.get("iri")) for f in train for c in f["choices"]}
    records = read(live)
    inputs = {r["request"]["query"]:r for r in records}
    if not tasks or len(inputs) != len(records) or set(inputs) != set(excluded):
        raise ValueError("unpaired live capture")
    catalog = readonly(store / "catalog.sqlite")
    authorities = {(a,v):b for a,v,b in catalog.execute("SELECT acronym,version_id,backend FROM snapshot")}
    catalog.close()
    versions = {}
    groups = {}
    for q,r in inputs.items():
        data = r["response"]
        if data.get("query") != q or data.get("errors") or r["request"] != dict(
                query=q, types=["class"], limit=25, offset=0):
            raise ValueError("unexpected response or search scope")
        versions[q] = {s["sourceAcronym"]:s["version"]["id"] for s in data["sources"]}
        if any(authorities.get((s["sourceAcronym"],s["version"]["id"]))!=s.get("authority") for s in data["sources"]):
            raise ValueError("source mismatch")
        groups[q] = [(h["sourceAcronym"],h["termIri"]) for h in data["results"]["class"]["collection"]
                     if h["termLabel"].lower()==q.lower()]
    evidence = lookup(store)
    rows, distinct, unique, covered_fields = [], {}, {}, set()
    expected = defaultdict(set)
    for pos,field in enumerate(fields):
        previous = []
        for c in field["choices"]:
            target = c.get("source"), c.get("iri")
            if target in tasks:
                covered_fields.add(pos)
                a, iri = target
                q, version = tasks[target]
                if versions[q].get(a)!=version:
                    expected[q,a,version].add(iri)
                hits = groups[q]
                offered = {src for src,_ in hits}
                hints, flags = signals.infer(field, excluded[q] | {term for _,term in hits}, offered)
                flags["seen_in_train"] = (field["name"], field["prop"], a, iri) in seen
                hints.update(lexical(field, inputs[q]["request"], inputs[q]["response"], labels))
                hints.update(classes.hints(field["prop"], hits, versions[q]))
                decisions = evaluate(previous, inputs[q], hints, evidence)
                ranks = {}
                for name, index in decisions.items():
                    order = apply(hits,index)
                    if order[:2]!=hits[:2] or order[5:]!=hits[5:] or Counter(order[:5])!=Counter(hits[:5]):
                        raise ValueError("candidate changed protected rows")
                    ranks[name] = rank(order, target)
                prior = peer(previous)
                row = dict(query=q, target=a, offered=offered, hints=hints, flags=flags, prior=prior,
                           switch=bool(prior and prior!=a), first=not previous, ranks=ranks,
                           moved={k:v is not None for k,v in decisions.items()})
                rows.append(row)
                prefix = digest(previous)
                distinct[target,prefix,field["name"],field["prop"]] = row
                # Use only the preceding list for the primary cohort, as in the earlier replay.
                if target not in unique or prefix<unique[target][0]:
                    unique[target] = (prefix,row)
            previous.append(c)
    if unique.keys()!=tasks.keys():
        raise ValueError("missing saved contexts")
    primary = [unique[key][1] for key in tasks]
    mapped = [r for r in explicit if r["prop"] in classes.owners]
    earlier_names = {x["name"] for x in train if x["choices"]}
    same = sum(any(c.get("source") == classes.owners[r["prop"]] for c in r["choices"]) for r in mapped)
    pairs = [dict(query=r["query"], **r["ranks"]) for r in primary]
    results = dict(
               class_mappings=dict(fields=len(mapped), iris=len(classes.owners), same_source=same),
               fields=inventory(fields, indexed), terms=inventory(explicit, indexed),
               benchmark_fields=inventory([fields[i] for i in covered_fields],indexed),
               names_in_train=sum(f["name"] in earlier_names for f in explicit),
               pins=check_pins(pins,expected,evidence), queries=len(inputs), targets=summary(primary),
               all=summary(rows), distinct=summary(list(distinct.values())),
               new_associations=summary([r for r in rows if not r["flags"]["seen_in_train"]]),
               first=summary([r for r in rows if r["first"]]),
               prior=summary([r for r in rows if r["prior"]]),
               switches=summary([r for r in rows if r["switch"]]),
               graduated_moves=summary([r for r in rows if r["moved"]["graduated"]]),
               promotions=summary([r for r in rows if r["moved"]["protected"]]),
               comparison=paired(pairs, "graduated", "combined_policy"))
    results["vs_graduated"] = {k: paired(pairs, "graduated", k) for k in
                               ("definition_first", "parent_first", "ancestor_first")}
    return results


if __name__ == "__main__":
    print(json.dumps(run(*map(Path, sys.argv[1:])), indent=2))
