"""Measure opportunity to continue with a source. No author or query data in output."""
from collections import Counter, defaultdict
import json
from pathlib import Path
import sys

from audit_store import readonly
from shadow_search import targets
from third_shadow import compare, lookup, peer
from shadow_cohort import apply
from usage_evidence import digest


def telemetry(db):
    """A session is a picker instance, never proof of a field or of an accepted choice."""
    counts = Counter()
    previous = {}
    for session, kind, source, term, limited, offset, pos, size, formula in db.execute("""
        SELECT session_id,surface,acronym,term_iri,narrowed,page_offset,shown_rank,
               fold_size,formula_version FROM picker_selection ORDER BY id"""):
        counts["events"] += 1
        if kind == "termFold":
            counts["terms"] += 1
        if (kind != "termFold" or not source or not term or not session or not formula
                or limited or offset != 0 or not 0 <= pos < size):
            previous.pop(session, None)
            continue
        counts["eligible_terms"] += 1
        if session in previous and previous[session][1] == formula:
            counts["session_pairs"] += 1
            counts["session_source_changes"] += int(previous[session][0] != source)
        previous[session] = (source, formula)
    return {k: counts[k] for k in ("events", "terms", "eligible_terms", "session_pairs", "session_source_changes")}


def classify(hits, target, prior, previous):
    keys = [(h["sourceAcronym"], h["termIri"]) for h in hits]
    if target not in keys:
        return "target_absent"
    choices = [i for i, h in enumerate(hits) if h["sourceAcronym"] == prior]
    if not choices:
        return "prior_absent"
    usable = [i for i in choices if hits[i].get("obsolete") is False
              and hits[i]["termIri"] not in previous and hits[i].get("matchType") == "termLabel"]
    if not usable:
        return "prior_already_chosen_or_ineligible"
    if keys[usable[0]][1] == target[1]:
        return "same_iri"
    if usable[0] < keys.index(target):
        return "prior_above"
    return "prior_below_top5" if usable[0] >= 5 else "prior_below_in_top5"


def indexed_match(db, source, query):
    if not db.execute("SELECT 1 FROM indexed_snapshot WHERE acronym=?", (source,)).fetchone():
        return "source_unindexed"
    # FTS retrieves candidates only. Verify exact name equality and active status in SQLite.
    phrase = 'value:"' + query.replace('"', '""') + '"'
    rows = db.execute("""
        SELECT lower(t.pref_label)=? FROM name_fts x JOIN name n ON n.name_id=x.rowid
          JOIN term t ON t.term_id=n.term_id
        WHERE name_fts MATCH ? AND lower(n.value)=? AND t.acronym=? AND t.obsolete=0
    """, (query, phrase, query, source))
    names = [r[0] for r in rows]
    if any(names):
        return "exact_preferred"
    return "other_exact_name" if names else "no_exact_name"


def availability(work, fields, live, index, evidence):
    tasks = {(a, iri): q for q, (a, iri, _), _ in targets(work) if q.isascii() and len(q) >= 3}
    groups = {}
    captures = {}
    with live.open() as f:
        for row in map(json.loads, f):
            req, res = row["request"], row["response"]
            q = req["query"]
            if (res.get("errors") or q in groups or q != res["query"]
                    or req != dict(query=q, types=["class"], limit=25, offset=0)):
                raise ValueError("unexpected capture")
            captures[q] = req, res
            groups[q] = [h for h in res["results"]["class"]["collection"] if h["termLabel"].lower() == q]
    if set(groups) != set(tasks.values()):
        raise ValueError("incomplete sample")
    counts = defaultdict(Counter)
    unique = set()
    checked = {}
    with fields.open() as f:
        for field in map(json.loads, f):
            history = []
            for choice in field["choices"]:
                key = choice.get("source"), choice.get("iri")
                prior = peer(history)
                if prior and key in tasks:
                    if key[0] == prior:
                        counts["occurrences"]["stays"] += 1
                    else:
                        counts["occurrences"]["switches"] += 1
                        earlier = {p["iri"] for p in history}
                        q = tasks[key]
                        kind = classify(groups[q], key, prior, earlier)
                        move, _ = compare(*captures[q], history, evidence, "graduated")
                        if move is not None:
                            hits = [(h["sourceAcronym"], h["termIri"]) for h in groups[q]]
                            if key in hits:
                                before, after = hits.index(key) + 1, apply(hits, move).index(key) + 1
                                counts["graduated_switch_moves"][f"{before}_to_{after}"] += 1
                            else:
                                counts["graduated_switch_moves"]["unretrieved"] += 1
                        counts["switches"][kind] += 1
                        if kind == "prior_absent":
                            pair = prior, tasks[key]
                            if pair not in checked:
                                checked[pair] = indexed_match(index, *pair)
                            counts["absent_index_check"][checked[pair]] += 1
                        counts["after_one" if len(earlier) == 1 else "after_multiple"][kind] += 1
                        identity = key, digest(history), field["name"], field["prop"]
                        if identity not in unique:
                            unique.add(identity)
                            counts["distinct_switches"][kind] += 1
                history.append(choice)
    return dict(counts)


if __name__ == "__main__":
    work, fields, live, store = map(Path, sys.argv[1:])
    db = readonly(store / "telemetry.sqlite")
    index = readonly(store / "search-index.sqlite")
    try:
        print(json.dumps(dict(local=telemetry(db), replay=availability(work, fields, live, index, lookup(store))), indent=2))
    finally:
        db.close()
        index.close()
