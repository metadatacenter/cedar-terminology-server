"""Bounded local shadow comparison. Input contains only the request, response and pre-query state."""
import json
from pathlib import Path
import sys
import time

from signal_replay import context, lookup, ordered


def peer(previous):
    if not previous:
        return None
    sources = {p.get("source") for p in previous}
    if len(sources) != 1 or any(p.get("version") or not p.get("iri") for p in previous):
        return None
    return next(iter(sources))


# The original protected rule uses 2 as a sentinel large enough to win any
# verified within-tier comparison. These are shadow policies, never served weights.
POLICIES = {
    "protected": (2, 2),
    "graduated": (.06, .12),
    "smaller_first": (.03, .12),
    "strong_repeat": (.06, 2),
    "repeat_only": (0, 2),
}


def bonus(previous, policy):
    if not peer(previous):
        return 0
    distinct = len({p["iri"] for p in previous})
    return POLICIES[policy][int(distinct >= 2)]


def compare(request, response, previous, evidence, policy="protected"):
    """Never accept a target or a later selection as a feature. Return indices, not edited rows."""
    return propose(request, response, previous, evidence, peer(previous), bonus(previous, policy))


def propose(request, response, previous, evidence, source, amount):
    """Evaluate a separately inferred source without inventing earlier choices."""
    q = request["query"]
    if (not q.isascii() or len(q) < 3 or response.get("query") != q or request.get("sources")
            or request.get("offset", 0) != 0 or request.get("types") != ["class"]
            or set(request) - {"query", "types", "limit", "offset"} or response.get("errors")):
        return None, "scope"
    if not source or (previous and not peer(previous)):
        return None, "no single prior source"
    if not amount:
        return None, "waiting for another choice"
    hits = [h for h in response["results"]["class"]["collection"] if h["termLabel"].lower() == q.lower()]
    if any(not h["termLabel"].isascii() for h in response["results"]["class"]["collection"]):
        # Only an exact ASCII group is supported by this local probe. A related Unicode
        # label must not be folded into the group without the picker policy.
        import unicodedata
        if any(not h["termLabel"].isascii() and
               unicodedata.normalize("NFKC", h["termLabel"]).casefold() == q.lower()
               for h in response["results"]["class"]["collection"]):
            return None, "uncertain label"
    window = hits[:5]
    index = next((i for i, h in enumerate(window) if h["sourceAcronym"] == source), -1)
    if index < 3:
        return None, "already visible or outside window"
    blocks = {s["sourceAcronym"]: s for s in response["sources"]}
    if len(blocks) != len(response["sources"]):
        return None, "ambiguous source"
    prior = {p["iri"] for p in previous}
    rows = []
    for h in window:
        a = h["sourceAcronym"]
        s = blocks.get(a, {})
        version = (s.get("version") or {}).get("id")
        if (s.get("served") != "local" or s.get("sourceSystem") != "bioportal"
                or h.get("sourceSystem") != s.get("sourceSystem") or not s.get("authority")
                or h.get("termType") != "class" or h.get("matchType") != "termLabel"
                or h.get("obsolete") is not False or not version or h["termIri"] in prior):
            return None, "unsafe row"
        rows.append((a, h["termIri"], version))
    facts = [evidence(h, "class", q.lower()) for h in rows]
    candidate = ordered(rows, facts, context(rows, source, amount), protect_two=True)
    # A partial improvement from fifth to fourth is deliberately ignored. Only
    # change the visible top three when the boosted score strictly beats third.
    if candidate[2] == rows[2] and amount < 2:
        ceiling = ordered(rows, facts, context(rows, source, 2), protect_two=True)
        return None, "bonus insufficient" if ceiling[2] != rows[2] else "priority or release guard"
    if candidate == rows:
        return None, "priority or release guard"
    if candidate != rows[:2] + [rows[index]] + rows[2:index] + rows[index+1:]:
        raise ValueError("invalid promotion")
    return index, "promote"


def observe(record, evidence, policy="protected"):
    start = time.perf_counter_ns()
    try:
        index, reason = compare(record["request"], record["response"], record["previous"], evidence, policy)
    except Exception:
        # An invalid or unavailable shadow input cannot change the answer delivered to the picker.
        index, reason = None, "comparison error"
    return dict(index=index, reason=reason, ms=(time.perf_counter_ns()-start)/1e6)


if __name__ == "__main__":
    evidence = lookup(Path(sys.argv[1]))
    for line in sys.stdin:
        record = json.loads(line)
        decision = observe(record, evidence)
        if "--graduated" in sys.argv[2:]:
            decision["graduated"] = observe(record, evidence, "graduated")
        print(json.dumps(decision), flush=True)
