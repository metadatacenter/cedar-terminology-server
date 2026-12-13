"""Pair local shadow and control outcomes on saved field prefixes. Keep output private."""
from collections import Counter, defaultdict
import json
from pathlib import Path
import sys

from audit_store import readonly
from benchmark import domain, quantiles, rank, paired
from shadow_search import targets
from third_shadow import POLICIES, observe, lookup, peer
from usage_evidence import Snapshot, acronym_of, digest
from cedar_ontology_usage import collect_constraints


def contexts(archive, wanted):
    out = defaultdict(list)
    for _, body in Snapshot(archive).artifacts(["template", "element"]):
        records = []
        collect_constraints(json.loads(body), records, {})
        for field in records:
            prefix = []
            for c in field["valueConstraints"]["classes"]:
                if not isinstance(c, dict):
                    prefix.append({})
                    continue
                a, iri = acronym_of(c.get("source")), c.get("uri")
                # Keep every earlier entry, including conflicts and repeats. The current
                # and future choices are never provided to the comparison.
                if (a, iri) in wanted:
                    out[a, iri].append(prefix.copy())
                prefix.append(dict(source=a, iri=iri, version=c.get("version") or c.get("versionId")))
    return out


def score(rows, name):
    control = [r["control"] for r in rows]
    shadow = [r[name] for r in rows]
    return dict(n=len(rows), control=sum(0 < i <= 3 for i in control),
                shadow=sum(0 < i <= 3 for i in shadow), misses=control.count(0),
                **paired(rows, "control", name))


def check_pins(path, expected, evidence):
    verified, first = set(), 0
    with path.open() as f:
        for record in map(json.loads, f):
            request, response = record["request"], record["response"]
            selected, = request["sources"]
            q, a, v = request["query"], selected["sourceAcronym"], selected["version"]["id"]
            source, = response["sources"]
            key = q, a, v
            if (response.get("query") != q or source["sourceAcronym"] != a or source["version"]["id"] != v
                    or key in verified or key not in expected or response.get("errors")):
                raise ValueError("unexpected pinned response")
            hits = response["results"]["class"]["collection"]
            if any(h["sourceAcronym"] != a for h in hits):
                raise ValueError("scope violation")
            iris = [h["termIri"] for h in hits]
            if not expected[key].issubset(iris):
                raise ValueError("pinned identifier absent")
            first += int(iris[0] in expected[key])
            probe = dict(request=request, response=response, previous=[dict(source=a, iri="other")])
            for policy in POLICIES:
                result = observe(probe, evidence, policy)
                if result["reason"] != "scope" or result["index"] is not None:
                    raise ValueError("pinned response not protected")
            verified.add(key)
    if expected.keys() != verified:
        raise ValueError("missing pin checks")
    return dict(verified=len(verified), first=first)


def compare_policies(rows):
    out = {}
    for name in POLICIES:
        stats = score(rows, name)
        moves = [r for r in rows if r["moves"][name]]
        stats.update(promotions=len(moves), switches=sum(r["switch"] for r in moves),
                     by_source=Counter(r["promoted"] for r in moves),
                     gains_by_source_domain=Counter(r["domain"] for r in moves if 0 < r[name] <= 3 < r["control"]))
        out[name] = stats
    out["graduated_vs_protected"] = paired(rows, "protected", "graduated")
    return out


def apply(hits, index):
    if index is None:
        return hits
    if index not in (3, 4) or index >= len(hits):
        raise ValueError("invalid promotion")
    return hits[:2] + [hits[index]] + hits[2:index] + hits[index+1:]


def run(work, archive, store, path, pins):
    tasks = [(q, hit) for q, hit, _ in targets(work) if len(q) >= 3]
    prior = contexts(archive, {hit[:2] for q, hit in tasks})
    catalog = readonly(store / "catalog.sqlite")
    authorities = {(a, v): provider for a, v, provider in catalog.execute(
        "SELECT acronym,version_id,backend FROM snapshot")}
    checked = 0
    inputs = {}
    with path.open() as f:
        for record in map(json.loads, f):
            q = record["request"]["query"]
            if q in inputs:
                raise ValueError("duplicate request")
            for source in record["response"]["sources"]:
                key = source["sourceAcronym"], source["version"]["id"]
                if key not in authorities or source["authority"] != authorities[key]:
                    raise ValueError("authority or snapshot changed since capture")
                checked += 1
            inputs[q] = record
    if set(inputs) != {q for q, _ in tasks}:
        raise ValueError("incomplete or mismatched sample")
    evidence = lookup(store)
    expected = defaultdict(set)
    reasons = Counter()
    times, rows, unique, examples = [], [], [], []
    distinct = {}
    decisions = Counter()
    graduated_times = []
    for q, (source, iri, frozen) in tasks:
        record = inputs[q]
        data = record["response"]
        releases = {s["sourceAcronym"]: (s.get("version") or {}).get("id") for s in data["sources"]}
        hits = [(h["sourceAcronym"], h["termIri"]) for h in data["results"]["class"]["collection"]
                if h["termLabel"].lower() == q]
        target = source, iri
        version_matches = releases.get(source) == frozen
        if not version_matches:
            expected[q, source, frozen].add(iri)
        sample = []
        if not prior[target]:
            raise ValueError("missing historical target")
        for prefix in prior[target]:
            probe = dict(request=record["request"], response=data, previous=prefix)
            comparisons = {name: observe(probe, evidence, name) for name in POLICIES}
            report = comparisons["protected"]
            primary = comparisons["graduated"]
            decisions[primary["reason"]] += 1
            graduated_times.append(primary["ms"])
            if any(c["reason"] == "comparison error" for c in comparisons.values()):
                raise ValueError("comparison failed")
            reasons[report["reason"]] += 1
            times.append(report["ms"])
            index = report["index"]
            candidate = apply(hits, index)
            if index is not None:
                if not (index in (3, 4) and candidate[:2] == hits[:2] and candidate[5:] == hits[5:]
                        and Counter(candidate) == Counter(hits)):
                    raise ValueError("ranking invariants failed")
            before, after = rank(hits, target), rank(candidate, target)
            support = len({p.get("iri") for p in prefix})
            row = dict(query=q, control=before, shadow=after, twice=after if support >= 2 else before,
                       stable=version_matches, moved=index is not None, support=support)
            hint = peer(prefix)
            row.update(domain=domain(source), promoted=hint, switch=bool(hint and hint != source), moves={},
                       context="none" if not prefix else "mixed" if not hint else "one" if support == 1 else "repeated")
            for name, decision in comparisons.items():
                chosen = decision["index"]
                if chosen is not None and chosen != index:
                    raise ValueError("bonus moved an ineligible row")
                row[name] = rank(apply(hits, chosen), target)
                row["moves"][name] = chosen is not None
            if row["repeat_only"] != row["twice"]:
                raise ValueError("support mismatch")
            distinct[target, digest(prefix)] = row
            if index is not None:
                examples.append(dict(**row, target=source, displaced=hits[2][0]))
            rows.append(row)
            sample.append((digest(prefix), row))
        # One vote per distinct target. A checksum over the prefix fixes the choice without
        # inspecting its outcome, earlier counts, or the saved answer.
        unique.append(min(sample, key=lambda x: x[0])[1])
    if reasons["comparison error"]:
        raise ValueError("shadow comparison failed")
    def summary(group):
        return dict(single=score(group, "shadow"), two_distinct=score(group, "twice"),
                    promotions=sum(r["moved"] for r in group),
                    promotions_two=sum(r["moved"] and r["support"] >= 2 for r in group))
    policies = {label: compare_policies(sample) for label, sample in (
        ("targets", unique), ("all", rows), ("distinct_prefixes", list(distinct.values())),
        ("same_release", [r for r in unique if r["stable"]]),
        ("changed_release", [r for r in unique if not r["stable"]]),
        ("one", [r for r in rows if r["context"] == "one"]),
        ("repeated", [r for r in rows if r["context"] == "repeated"]),
        ("switches", [r for r in rows if r["switch"]])) if sample}
    return dict(policies=policies, graduated_reasons=decisions,
                graduated_ms=quantiles(graduated_times, [.5, .95, .99, 1]), queries=len(inputs), pins=check_pins(pins, expected, evidence), source_blocks_checked=checked,
                promotions_by_source=Counter(r["promoted"] for r in examples),
                gains_by_source_domain=Counter(domain(r["target"]) for r in examples
                                               if 0 < r["shadow"] <= 3 < r["control"]),
                targets=summary(unique), all_occurrences=summary(rows),
                unchanged_release=summary([r for r in unique if r["stable"]]),
                changed_or_unavailable=summary([r for r in unique if not r["stable"]]),
                reasons=reasons, comparison_ms=quantiles(times, [.50, .95, .99, 1]),
                http_ms=quantiles([x["ms"] for x in inputs.values()], [.50, .95, .99, 1]),
                changes=examples)


if __name__ == "__main__":
    print(json.dumps(run(*map(Path, sys.argv[1:])), indent=2))
