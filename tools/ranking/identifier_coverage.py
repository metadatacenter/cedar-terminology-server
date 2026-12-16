"""Sample one absolute, live identifier per aligned source and check both picker tabs."""
import argparse
from collections import Counter
from contextlib import closing
from dataclasses import dataclass
import json
from pathlib import Path
import re

from audit_store import readonly
from completion import read


@dataclass(frozen=True)
class Sample:
    source: str
    version: str
    iri: str
    label: str
    branch: bool

    def request(self):
        return dict(query=self.iri, types=["class", "branch"], sources=[dict(sourceAcronym=self.source)],
                    limit=1, offset=0)


def samples(catalog, index, counts):
    current = dict(catalog.execute("SELECT acronym,version_id FROM version_tag WHERE tag='latest'"))
    for source, version in index.execute("SELECT acronym,version_id FROM indexed_snapshot ORDER BY acronym"):
        counts["indexed"] += 1
        if current.get(source) != version:
            counts["unaligned"] += 1
            continue
        for iri, label, children in index.execute("""
                SELECT iri,pref_label,has_children FROM term
                WHERE acronym=? AND obsolete=0 AND pref_label IS NOT NULL AND trim(pref_label)!=''
                ORDER BY term_id""", (source,)):
            # An RDF blank-node label is scoped to a document and cannot identify a term across releases.
            if iri.startswith("_:"):
                counts["blankNodesPassedOver"] += 1
                continue
            if not re.fullmatch(r"[A-Za-z][A-Za-z0-9+.\-]*:\S+", iri):
                counts["otherKeysPassedOver"] += 1
                continue
            yield Sample(source, version, iri, label, bool(children))
            break
        else:
            counts["noEligibleTerm"] += 1


def check(sample, row):
    request, response = row["request"], row["response"]
    expected = sample.request()
    source, = request["sources"]
    if (source.get("sourceSystem") is not None or source.get("version") is not None
            or source["sourceAcronym"] != sample.source or response["query"] != sample.iri
            or any(request[k] != v for k, v in expected.items() if k != "sources")
            or any(v is not None for k, v in request.items() if k not in expected)):
        raise ValueError("Unexpected request, source or query")
    block, = response["sources"]
    if (block["sourceAcronym"] != sample.source or block.get("served") != "local"
            or not block.get("sourceSystem") or block["version"]["id"] != sample.version):
        raise ValueError("Wrong release or source")
    for kind, prefix in (("class", "term"), ("branch", "termBase")):
        page = response["results"][kind]
        hits = page["collection"]
        if (page["currentOffset"] != 0 or page["totalCount"] < len(hits)
                or page.get("distinctLabelCount") is None or bool(page["distinctLabelCount"]) != bool(hits)
                or any(h["sourceAcronym"] != sample.source or h["sourceSystem"] != block["sourceSystem"]
                       or h["type"] != kind for h in hits)):
            raise ValueError("Expected a grouped indexed page from the selected source")
        positions = [i for i, hit in enumerate(hits) if hit[prefix + "Iri"] == sample.iri]
        if kind == "branch" and not sample.branch:
            if positions:
                raise ValueError("Leaf returned as a branch")
            continue
        if (positions != [0] or hits[0]["matchType"] != "identifier" or hits[0].get("matchedLabels")
                or hits[0][prefix + "Label"] != sample.label or hits[0]["obsolete"] is not False):
            raise ValueError("Wrong exact " + kind + " hit")
        if kind == "class" and hits[0]["hasChildren"] is not sample.branch:
            raise ValueError("Inconsistent branch eligibility")


def survey(cases, rows, counts):
    for sample, row in zip(cases, rows, strict=True):
        try:
            check(sample, row)
        except (KeyError, TypeError, ValueError) as exc:
            raise ValueError(f"Failed identifier check for {sample.source}") from exc
        counts["verified"] += 1
        counts["branches" if sample.branch else "leaves"] += 1
    if not counts["verified"]:
        raise ValueError("No eligible cases")
    return dict(counts)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("store", type=Path)
    cli.add_argument("responses", type=Path, nargs="?")
    args = cli.parse_args()
    with closing(readonly(args.store / "catalog.sqlite")) as catalog, \
            closing(readonly(args.store / "search-index.sqlite")) as index:
        counts = Counter()
        cases = samples(catalog, index, counts)
        if args.responses is None:
            for sample in cases:
                print(json.dumps(sample.request()))
        else:
            print(json.dumps(survey(cases, read(args.responses), counts), sort_keys=True))
