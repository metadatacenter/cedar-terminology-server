"""Evaluate optional signals within verified equal-priority exact-label groups, offline only."""
from collections import Counter, defaultdict
from functools import lru_cache
import json
import math
from pathlib import Path
import random
import re
import sys

from audit_store import readonly
from benchmark import compare, displayed, domain, quantiles, rank
from eval_ranking import is_defining, load_catalog_data
from usage_evidence import digest


def native(a, iri, prefixes):
    if iri == "http://vocab.fairdatacollective.org/gdmt/" or re.fullmatch("http://purl[.]org/m4m/[0-9]+", iri):
        return False
    return is_defining(a, iri, prefixes)


def lookup(store):
    _, priors, prefixes = load_catalog_data(store / "catalog.sqlite")
    catalog = readonly(store / "catalog.sqlite")
    releases = dict(catalog.execute("SELECT acronym,version_id FROM version_tag WHERE tag='latest'"))
    db = readonly(store / "search-index.sqlite")

    @lru_cache(None)
    def evidence(hit, kind, query):
        a, iri, version = hit
        if not version or releases.get(a) != version or a not in priors:
            return None
        records = list(db.execute("""
            SELECT obsolete,lower(pref_label),length(trim(definition))>0,descendant_count
            FROM term INDEXED BY term_by_iri WHERE iri=? AND acronym=?""", (iri, a)))
        if len(records) != 1:
            return None
        obsolete, label, defined, descendants = records[0]
        score, retired = priors[a]
        if obsolete or retired or label != query:
            return None
        if kind == "branch":
            score += .15 * min(1, math.log10(max(descendants, 1))/3)
        score += (.06 if kind == "branch" else .12) if defined else 0
        return native(a, iri, prefixes), score
    return evidence


def boost(n):
    """One family is insufficient. Shrink small counts, cap even very large collections."""
    return .12 * n / (n + 3) if n >= 2 else 0


def ordered(hits, facts, bonuses, *, protect_two=False):
    """Reorder only the first five within contiguous, independently verified tiers."""
    out = list(hits)
    i = 2 if protect_two else 0
    if len(facts) != len(bonuses) or len(facts) != min(len(hits), 5):
        raise ValueError("incorrect comparison window")
    while i < len(facts):
        if facts[i] is None:
            i += 1
            continue
        j = i+1
        while j < len(facts) and facts[j] is not None and facts[j][0] == facts[i][0]:
            j += 1
        def score(k):
            return math.floor(1000*(facts[k][1] + bonuses[k]) + .5)
        if any(bonuses[i:j]):
            # A discrepancy in reconstructing even the control means abstention.
            base = [math.floor(1000*f[1] + .5) for f in facts[i:j]]
            if base == sorted(base, reverse=True) and (not protect_two or i == 2):
                out[i:j] = [hits[k] for k in sorted(range(i, j), key=score, reverse=True)]
        i = j
    return out


def unanimous(rows, column):
    values = {row[column] for row in rows}
    return next(iter(values)) if len(values) == 1 else None


def context(hits, hint, amount):
    first = next((i for i, hit in enumerate(hits) if hit[0] == hint), None)
    return [amount if i == first else 0 for i in range(len(hits))]


def shuffle_check(hints, changes, iterations=1000):
    """Hold the number of hints and source mix fixed. Shuffle across distinct targets."""
    if len(hints) != len(changes) or not hints:
        raise ValueError("unaligned placebo")
    def total(values):
        return sum(delta.get(hint, 0) for hint, delta in zip(values, changes, strict=True))

    rng = random.Random(9471)
    sample = hints.copy()
    null = []
    for _ in range(iterations):
        rng.shuffle(sample)
        null.append(total(sample))
    observed = total(hints)
    return dict(iterations=iterations, observed=observed, median_and_range=quantiles(null, [.025, .5, .975]),
                at_least_observed=sum(x >= observed for x in null))


def scenarios(work, replay, allowed, kind):
    groups = json.loads((work / "groups.json").read_text())
    for t in json.loads((work / "tasks.json").read_text()):
        if t["kind"] != kind or t["exclusion"] or t["source"] not in allowed:
            continue
        q = t["query"]
        if len({h["acronym"] for h in groups[q] if kind == "class" or h["has_children"]} & allowed) < 2:
            continue
        fold = replay[q][kind]
        hits, _ = displayed(fold, t)
        if any(h.get("match") != "termLabel" for group in fold if group["key"] == q for h in group["hits"][:5]):
            raise ValueError("mixed match types")
        if any(a not in allowed for a, _, _ in hits):
            raise ValueError("out-of-scope candidate")
        yield q, (t["source"], t["iri"], t["version"]), hits


def evaluate(work, replay, store, history, current, external):
    if history["snapshot"] >= current["snapshot"]:
        raise ValueError("history must precede comparison snapshot")
    if history["replay"] != current["replay"] or history["replay"] != digest(replay.read_text()):
        raise ValueError("different replay inputs")
    runs = {}
    for line in replay.read_text().splitlines():
        r = json.loads(line)
        req = r["request"]
        if req["query"] in runs or req["sources"] or req["includeVersions"] or req["offset"]:
            raise ValueError("requires unique unscoped first-page queries")
        runs[req["query"]] = r["results"]
    allowed = set((work / "allowed.txt").read_text().splitlines())
    evidence = lookup(store)
    contexts = defaultdict(list)
    for kind, a, iri, family, peer, neighbor in current["observations"]:
        contexts[kind, a, iri].append((family, peer, neighbor))
    prior = {(kind, a, iri): set(v) for kind, a, iri, v in history["explicit"]}
    usage = {iri: set(v) for iri, v in history["usage"].items()}
    supported = external["collections"]["supported"]
    output = {}
    for kind in ("class", "branch"):
        tasks = list(scenarios(work, runs, allowed, kind))
        keys = [(kind, *target[:2]) for _, target, _ in tasks]
        hints = [unanimous(contexts[key], 1) for key in keys]
        hints = [a if a in allowed else None for a in hints]
        shuffled = hints.copy()
        random.Random(347).shuffle(shuffled)
        rows, coverage, changes, third_changes = [], Counter(), [], []
        for (q, target, hits), key, peer, placebo in zip(tasks, keys, hints, shuffled, strict=True):
            observed = contexts[key]
            if not observed:
                raise ValueError("cannot locate target in snapshot")
            neighbor = unanimous(observed, 2)
            if neighbor not in allowed:
                neighbor = None
            # Use one deterministic context per target for out-of-family usage counts.
            # Never let the number of copies of a template weight a target.
            family = min(r[0] for r in observed)
            # Sensitivity to the agreement filter: use one actual saved field, even
            # where another author had different surrounding choices.
            one_peer = min(observed, key=digest)[1]
            window = hits[:5]
            facts = [evidence(h, kind, q) for h in window]
            # The strong hint is a within-tier move, not a proposed score coefficient.
            deltas, third_deltas = {}, {}
            for source in {a for a, _, _ in window}:
                moved = ordered(hits, facts, context(window, source, 2))
                deltas[source] = int(target in moved[:3]) - int(target in hits[:3])
                third = ordered(hits, facts, context(window, source, 2), protect_two=True)
                third_deltas[source] = int(target in third[:3]) - int(target in hits[:3])
            third_changes.append(third_deltas)
            changes.append(deltas)
            supports = [len(prior.get((kind, a, iri), set()) - {family}) for a, iri, _ in window]
            signals = dict(control=[0]*len(window), peer06=context(window, peer, .06),
                           peer12=context(window, peer, .12), peer_top=context(window, peer, 2),
                           third_only=context(window, peer, 2),
                           one_field=context(window, one_peer, 2),
                           third_one_field=context(window, one_peer, 2),
                           shuffled=context(window, placebo, .12), neighbor=context(window, neighbor, .12),
                           explicit=list(map(boost, supports)))
            if kind == "class":
                for name, counts in (("instance", [len(usage.get(i, set()) - {family}) for _, i, _ in window]),
                                     ("cellxgene", [supported.get(i, 0) for _, i, _ in window])):
                    # A shared concept does not tell us which importing ontology to favor.
                    signals[name] = [boost(n) if f and f[0] else 0 for n, f in zip(counts, facts)]
            row = dict(query=q, target=target, domain=domain(target[0]), fresh=key not in prior,
                       first={}, leaders={})
            coverage["new_family_pairs"] += int(any(f not in prior.get(key, set()) for f, _, _ in observed))
            coverage["peer"] += int(bool(peer))
            coverage["neighbor"] += int(bool(neighbor))
            coverage["unverified_rows"] += facts.count(None)
            coverage["rows"] += len(facts)
            for name, bonuses in signals.items():
                protect = name in {"third_only", "third_one_field"}
                order = ordered(hits, facts, bonuses, protect_two=protect)
                if protect and (order[:2] != hits[:2] or (order != hits and order[2] == hits[2])):
                    raise ValueError("expected a single promotion to third")
                if Counter(order) != Counter(hits) or order[5:] != hits[5:]:
                    raise ValueError("changed candidate set or page")
                coverage[name + "_available"] += int(any(bonuses))
                coverage[name + "_moved"] += int(order != hits)
                row[name] = rank(order, target)
                row["first"][name] = order[0][0] if order else None
                row["leaders"][name] = order[:3]
            rows.append(row)
        scores = compare(rows, signals, "control")
        for name, score in scores.items():
            leaders = Counter(r["first"][name] for r in rows)
            score["first_hhi"] = round(sum((n/len(rows))**2 for n in leaders.values()), 5)
            score["top_source"] = leaders.most_common(1)
            score["by_source_domain"] = {}
            for group in sorted({r["domain"] for r in rows}):
                sample = [r for r in rows if r["domain"] == group]
                gains = [int(0 < r[name] <= 3) - int(0 < r["control"] <= 3) for r in sample]
                score["by_source_domain"][group] = dict(n=len(sample), wins=gains.count(1), losses=gains.count(-1))
        fresh = [r for r in rows if r["fresh"]]
        output[kind] = dict(coverage=coverage, scores=scores, shuffled_top=shuffle_check(hints, changes),
                            shuffled_third=shuffle_check(hints, third_changes),
                            unseen_target=compare(fresh, signals, "control") if fresh else {},
                            changes=[r for r in rows if any(r[n] != r["control"] for n in signals)])
    return output


if __name__ == "__main__":
    work, replay, store, *files = map(Path, sys.argv[1:])
    print(json.dumps(evaluate(work, replay, store, *(json.loads(p.read_text()) for p in files)), indent=2))
