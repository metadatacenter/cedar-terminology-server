"""One ephemeral opt-in picker at a time. Only counters leave the process."""
from collections import Counter
import json
from dataclasses import dataclass
from pathlib import Path
import sys

from field_signals import lexical
from third_shadow import compare, lookup, peer, propose


def shadow(label, previous, had_pick, request, response, evidence):
    if previous:
        return compare(request, response, previous, evidence, "graduated")
    if had_pick:
        return None, "correction"
    hint = lexical(dict(label=label, prop=None), request, response, {})["name_definition"]
    if not hint:
        return None, "no_unique_overlap"
    index, reason = propose(request, response, [], evidence, hint, .12)
    return index, reason.replace(" ", "_")


def impact(index, rank):
    if index is not None and rank == index:
        return "gain"
    if index is not None and rank == 2:
        return "loss"
    return "unchanged"


@dataclass
class Pick:
    choice: dict
    kind: str
    outcome: str
    rank: int
    exposure: str | None
    prior: str | None


class Trial:
    def __init__(self, label, evidence):
        self.label = label
        self.evidence = evidence
        self.draft = []
        self.counts = Counter()
        self.session = None
        self.presentation = None
        self.invalid = False

    def show(self, request, response):
        self.presentation = None
        if self.invalid:
            return
        q = request["query"]
        if (not q.isascii() or len(q) < 3 or response.get("query") != q or response.get("errors")
                or request.get("types") != ["class"] or request.get("offset", 0) != 0
                or request.get("sources") or set(request) - {"query", "types", "limit", "offset"}):
            return
        hits = [(h["sourceAcronym"], h["termIri"]) for h in response["results"]["class"]["collection"]
                if h["termLabel"].lower() == q.lower()]
        if not hits:
            return
        previous = [p.choice for p in self.draft]
        index, reason = shadow(self.label, previous, bool(self.session), request, response, self.evidence)
        self.presentation = (q, hits, index, reason)
        self.counts["exact_presentations"] += 1

    def pick(self, event, displayed, visible=None):
        if self.invalid or not self.presentation:
            self.invalid = True
            return
        q, hits, index, reason = self.presentation
        self.presentation = None
        session, rank = event.get("sessionId"), event.get("shownRank")
        if (not session or self.session not in (None, session) or event.get("query") != q
                or event.get("surface") != "termFold" or event.get("narrowed") is not False
                or event.get("offset") != 0 or event.get("foldSize") != len(hits)
                or type(rank) is not int or not 0 <= rank < len(hits)
                or displayed != [a for a, _ in hits]
                or hits[rank] != (event.get("sourceAcronym"), event.get("termIri"))):
            self.invalid = True
            return
        source, iri = hits[rank]
        prior = peer([p.choice for p in self.draft])
        if not self.session:
            kind = "first"
            self.counts["initial_" + reason] += 1
            self.counts["initial_control_top3"] += int(rank < 3)
            self.counts["initial_control_4_5"] += int(rank in (3, 4))
            self.counts["initial_control_beyond5"] += int(rank > 4)
        elif not self.draft:
            kind = "correction"
        elif not prior:
            kind = "mixed"
        elif source == prior:
            kind = "stay"
        elif prior in displayed:
            kind = "switch_present"
        else:
            kind = "switch_absent"
        exposure = "absent" if kind == "switch_absent" else None
        if kind == "switch_present":
            exposure = "unknown"
            if isinstance(visible, list) and len(visible) == len(hits) and all(type(v) is bool for v in visible):
                exposure = "visible" if any(v and a == prior for a, v in zip(displayed, visible)) else "obscured"
            self.counts["switch_pick_prior_" + exposure] += 1
        self.session = session
        self.draft.append(Pick(dict(source=source, iri=iri), kind, impact(index, rank), rank, exposure, prior))
        self.counts["picks"] += 1
        self.counts["moves"] += int(index is not None)

    def remove(self, index):
        self.presentation = None
        if not 0 <= index < len(self.draft):
            self.invalid = True
            return
        removed = self.draft.pop(index)
        self.counts["removed_" + removed.kind] += 1

    def finish(self, applied):
        # Do not count an unverified partial session, even if some choices matched.
        if self.invalid or (applied is not None and applied != [p.choice for p in self.draft]):
            return {"excluded": 1}
        state = "cancelled" if applied is None else "applied"
        result = self.counts.copy()
        result[state + "_fields"] += 1
        for position, pick in enumerate(self.draft):
            result[state + "_" + pick.kind] += 1
            if applied is None:
                continue
            result[pick.kind + "_" + pick.outcome] += 1
            if pick.kind == "first":
                band = "top3" if pick.rank < 3 else "4_5" if pick.rank < 5 else "beyond5"
                result["retained_first_" + band] += 1
            if pick.exposure:
                # Link the exact retained pick to its own earlier-source visibility.
                # The author may have removed that earlier constraint before Done.
                if any(c["source"] == pick.prior for c in applied[:position]):
                    result["retained_switch_" + pick.exposure] += 1
                else:
                    result["prior_removed"] += 1
        return dict(result)


def main(store):
    evidence = lookup(store)
    trial = None
    for line in sys.stdin:
        msg = json.loads(line)
        op = msg["op"]
        answer = {}
        if op == "start":
            trial = Trial(msg["label"], evidence)
        elif op == "show":
            trial.show(msg["request"], msg["response"])
        elif op == "pick":
            trial.pick(msg["event"], msg.get("displayed"), msg.get("visible"))
        elif op == "remove":
            trial.remove(msg["index"])
        elif op == "end":
            answer = trial.finish(msg["applied"])
            trial = None
        else:
            raise ValueError("unexpected picker event")
        print(json.dumps(answer), flush=True)


if __name__ == "__main__":
    main(Path(sys.argv[1]))
