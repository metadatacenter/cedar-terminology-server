"""Score displayed rows, compare the legacy evaluator and isolate ranking rules on identical folds."""
import collections
import json
import math
from pathlib import Path
import random
import sys

from audit_store import readonly
from eval_ranking import is_defining, load_catalog_data, order_hits

HERE = Path(__file__).resolve().parent
# Proxy strata only. The chosen vocabulary is not independent evidence of user intent.
PROXIES = {
    "clinical": "NCIT MESH LOINC ID-AMR HL7 DOID GALEN MONDO HP SNOMEDCT",
    "anatomy": "UBERON FMA HRAVS BTO NIFSTD BIRNLEX",
    "environmental": "ENVTHES ELTER_CL SWEET ENVO GAZ",
    "experimental": "OBI BAO EFO EDAM MS CHEBI PATO NMR GO",
    "units": "UO QUDT OM UCUM",
    "agricultural": "PO TO AGROVOC AGRO FOODON",
    "metadata": "SIO FDC-GDMT GDMT BIBFRAME GFF-M4M BIBLIOTEK-O DATACITE-VOCAB",
}


def domain(a):
    return next((k for k, values in PROXIES.items() if a in values.split()), "unclassified")


def quantiles(data, fractions):
    ordered = sorted(data)
    return [round(ordered[max(0, math.ceil(p * len(data)) - 1)], 4) for p in fractions]


def paired(records, first, second, iterations=2000):
    groups = collections.defaultdict(list)
    for r in records:
        groups[r["query"]].append(int(0 < r[second] <= 3) - int(0 < r[first] <= 3))
    differences = [d for g in groups.values() for d in g]
    clusters = [(sum(g), len(g)) for g in groups.values()]
    rng = random.Random(737)
    ratios = []
    if any(differences):
        for _ in range(iterations):
            sums, sizes = zip(*rng.choices(clusters, k=len(clusters)))
            ratios.append(100 * sum(sums) / sum(sizes))
    return dict(wins=differences.count(1), losses=differences.count(-1),
                delta_pp=round(100 * sum(differences) / len(records), 4),
                ci95_pp=quantiles(ratios or [0], [.025, .975]))


def metrics(ranks):
    n = len(ranks)
    return dict(n=n, misses=ranks.count(0), first=ranks.count(1),
                top3=sum(0 < r <= 3 for r in ranks), top10=sum(0 < r <= 10 for r in ranks),
                mrr=round(sum(1/r for r in ranks if r) / n, 5),
                ndcg5=round(sum(1/math.log2(1+r) for r in ranks if 0 < r <= 5) / n, 5))


def compare(rows, names, reference):
    return {name: dict(**metrics([r[name] for r in rows]), **paired(rows, reference, name)) for name in names}


def rank(items, target):
    return next((i for i, item in enumerate(items, 1) if item == target), 0)


def displayed(groups, task):
    for fold in groups:
        if fold["key"] == task["query"]:
            return [(h["source"], h["iri"], h.get("version")) for h in fold["hits"]], fold["position"]
    return [], 0


def ordering(hits, scores, retired, prefixes, branch, mode, repaired):
    enriched = {"NCIT", "UBERON"} if mode == "both" else {mode} if mode in {"NCIT", "UBERON", "CHMO"} else set()

    def key(h):
        a, iri = h["acronym"], h["iri"]
        if mode == "alpha":
            return a, iri
        defined = (a, iri) in repaired if a in enriched else h["has_def"]
        desc = h["descendant_count"] if branch and mode != "no_breadth" else 0
        breadth = .15 * min(1., math.log10(max(1, desc)) / 3)
        bonus = (.06 if branch else .12) if defined and mode != "no_bonus" else 0.
        effective = scores[a] + bonus + breadth
        owner = mode != "no_owner" and is_defining(a, iri, prefixes)
        return (h["obsolete"], retired[a], not owner, h["best_match"], -math.floor(1000*effective + .5),
                not defined, -desc, a, iri)
    return [(h["acronym"], h["iri"]) for h in sorted(hits, key=key)]


def load_runs(work):
    runs, latency = {}, {}
    expected = [json.loads(line)["query"] for line in (work / "requests.jsonl").read_text().splitlines()]
    for name in ("reference", "legacy", "candidate"):
        with (work / (name + ".jsonl")).open() as f:
            rows = list(map(json.loads, f))
        if [r["request"]["query"] for r in rows] != expected:
            raise ValueError("missing or reordered queries in " + name)
        runs[name] = {r["request"]["query"]: r["results"] for r in rows}
        latency[name] = quantiles([r["ms"] for r in rows[5:]], [.5, .95, .99])
    return runs, latency


def golden(run):
    cases = json.loads((HERE / "eval-queries.json").read_text())["queries"]
    ranks, unique = [], []
    for case in cases:
        q = case["query"]
        fold = next((g for g in run[q]["class"] if g["key"] == q.lower()), None)
        sources = [h["source"] for h in fold["hits"]] if fold else []
        for seq, target in [(sources, ranks), (dict.fromkeys(sources), unique)]:
            target.append(next((i for i, a in enumerate(seq, 1) if a in case["expectedTop"]), 0))
    return dict(cases=len(cases), first=ranks.count(1), visible_top3=sum(0 < r <= 3 for r in ranks),
                distinct_top3=sum(0 < r <= 3 for r in unique))


def evaluate(work):
    runs, latency = load_runs(work)
    tasks = json.loads((work / "tasks.json").read_text())
    groups = json.loads((work / "groups.json").read_text())
    scores = json.loads((work / "variants.json").read_text())
    base = work / "base/catalog.sqlite"
    _, priors, prefixes = load_catalog_data(base)
    versions = dict(readonly(base).execute("SELECT acronym,version_id FROM version_tag WHERE tag='latest'"))
    retired = {a: r for a, (_, r) in priors.items()}
    for mode, path in [("v1", base), ("both", work / "repair/catalog.sqlite")]:
        if scores[mode] != dict(readonly(path).execute("SELECT acronym,prior_score FROM ontology_prior")):
            raise ValueError("prior drift " + mode)
    scores["equal"] = dict.fromkeys(priors, .5)
    scores["visits"] = {a: json.loads(c).get("visits", .5) for a, c in
                        readonly(base).execute("SELECT acronym,components_json FROM ontology_prior")}
    idx = readonly(work / "repair/search-index.sqlite")
    repaired = set(idx.execute("""SELECT acronym,iri FROM term WHERE acronym IN ('NCIT','UBERON')
                                 AND length(trim(definition))>0"""))
    if (work / "chmo/catalog.sqlite").exists():
        scores["CHMO"] = dict(readonly(work / "chmo/catalog.sqlite").execute(
            "SELECT acronym,prior_score FROM ontology_prior"))
        repaired.update(readonly(work / "chmo/search-index.sqlite").execute(
            "SELECT acronym,iri FROM term WHERE acronym='CHMO' AND length(trim(definition))>0"))
    modes = list(scores) + ["alpha", "no_owner", "no_bonus", "no_breadth"]
    output = dict(latency_ms=latency, golden={n: golden(run) for n, run in runs.items()})
    details = []
    for kind in ("class", "branch"):
        branch = kind == "branch"
        rows = []
        for task in tasks:
            if task["kind"] != kind or task["exclusion"]:
                continue
            q = task["query"]
            target = task["source"], task["iri"]
            hh = [h for h in groups[q] if not branch or h["has_children"]]
            row = dict(task, domain=domain(target[0]))
            orders = {}
            for mode in modes:
                order = ordering(hh, scores.get(mode, scores["v1"]), retired, prefixes, branch, mode, repaired)
                row[mode] = rank(order, target)
                orders[mode] = order
            py = order_hits(hh, "ranked", priors, prefixes, False, .06 if branch else .12, .15 if branch else 0.)
            row["python_diff"] = [(h["acronym"], h["iri"]) for h in py] != orders["v1"]
            for name, mode in [("reference", "v1"), ("candidate", "both"), ("legacy", "alpha")]:
                hits, label = displayed(runs[name][q][kind], task)
                row[name + "_label"] = label
                row[name + "_row"] = rank(hits, (*target, task["version"]))
                row[name + "_distinct"] = rank(dict.fromkeys(a for a, _, _ in hits), target[0])
                row[name + "_top"] = hits[0][0] if hits else None
                row[name + "_diff"] = hits != [(a, i, versions[a]) for a, i in orders[mode]]
            rows.append(row)
        details.extend(rows)
        slices = {}
        for key in ("source", "domain"):
            slices[key] = {}
            for value in sorted({r[key] for r in rows}):
                subset = [r for r in rows if r[key] == value]
                slices[key][value] = {n: metrics([r[n + "_row"] for r in subset]) for n in ("reference", "candidate")}
        output[kind] = dict(
            variants=compare(rows, modes, "v1"),
            labels=compare(rows, [n + "_label" for n in runs], "reference_label"),
            displayed=compare(rows, [n + "_row" for n in runs], "reference_row"),
            distinct={n: metrics([r[n + "_distinct"] for r in rows]) for n in runs},
            discrepancies={n: sum(r[n + "_diff"] for r in rows) for n in [*runs, "python"]},
            leaders={n: collections.Counter(r[n + "_top"] for r in rows).most_common(5) for n in runs},
            label_order_changes=sum(
                [f["key"] for f in result[kind]] != [f["key"] for f in runs["legacy"][q][kind]]
                for q, result in runs["reference"].items() if kind in result),
            macro_source_top3={n: sum(v[n]["top3"] / v[n]["n"] for v in slices["source"].values()) /
                               len(slices["source"]) for n in ("reference", "candidate")},
            slices=slices)
    (work / "details.json").write_text(json.dumps(details))
    return output


if __name__ == "__main__":
    print(json.dumps(evaluate(Path(sys.argv[1])), indent=2))
