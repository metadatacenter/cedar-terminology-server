"""Construct a public-vocabulary task bank and private independently shuffled review packets."""
import collections
import json
from pathlib import Path
import random
import sys

# Each seed supplies a field concept. The panel changes what the author needs to accomplish.
DOMAINS = {
    "clinical": ("patient record", "melanoma|asthma|diabetes|hypertension|blood pressure|fever|diagnosis|myocardial infarction|MI|pain|glucose|lymphoma|neoplasm|allergy|medication|headache|diab|hépatite"),
    "anatomy": ("comparative anatomy specimen", "heart|liver|kidney|brain|lung|artery|tissue|bone|cell|eye|skin|blood|muscle|neuron|hepa|cardiac organ|UBERON:0000948|foie"),
    "experimental": ("laboratory protocol", "assay|PCR|microscopy|sequencing|mass spectrometry|sample|specimen|reagent|antibody|centrifugation|protein|RNA|DNA|extraction|instrument|chromatography|flow cytometry|assay kit"),
    "environmental": ("environmental monitoring site", "soil|water|lake|forest|habitat|biome|river|ocean|sediment|wetland|climate|salinity|groundwater|estuary|rainfall|air quality|ecosys|freshwater"),
    "agricultural": ("crop trial", "rice|maize|wheat|soybean|seed|root|leaf|plant|yield|fertilizer|crop|cultivar|irrigation|germination|trait|corn|barley|pest"),
    "units": ("measurement unit", "kilogram|meter|gram|second|liter|millimeter|micrometer|degree Celsius|kelvin|mole|percent|milligram|kg|mg|mL|kilo|UO:0000009|metre"),
    "metadata": ("research data catalog", "title|creator|identifier|license|date|author|dataset|publisher|language|format|subject|description|contributor|collection|resource|access rights|DOI|café"),
}
PURPOSE = {"class": "Choose a controlled value", "branch": "Select a subtree of permitted values",
           "ontology": "Find a vocabulary for this field", "narrow": "Retain relevant matches in one source"}


def cases():
    for domain, (context, terms) in DOMAINS.items():
        for i, q in enumerate(terms.split("|")):
            for panel, purpose in PURPOSE.items():
                yield dict(id=f"{domain}-{i}-{panel}", domain=domain, panel=panel, query=q,
                           field=f"{purpose} for {context}, topic {q}.", scope="all current sources")
    for panel in PURPOSE:
        yield dict(id="absent-" + panel, domain="metadata", panel=panel, query="zzunmatched329",
                   field=PURPOSE[panel] + " for a local identifier.", scope="all current sources")
    yield dict(id="literature-heart", domain="metadata", panel="class", query="heart",
               field="Choose a subject heading for indexing a biomedical paper.", scope="all current sources")


def requests():
    for q in sorted({c["query"] for c in cases()}):
        yield dict(query=q, types=["class", "branch", "ontology"], limit=5)
        yield dict(query=q, types=["ontology"], ontologyOrder="matches", limit=5)


def pool(case, runs):
    kind = case["panel"]
    choices = {}
    for run in runs:
        key = case["query"], kind == "narrow"
        for fold in run[key]["ontology" if kind == "narrow" else kind]:
            for hit in fold["hits"][:5]:
                item = {k: hit[k] for k in ("source", "version", "label", "iri", "path", "descendants") if k in hit}
                choices[json.dumps(item, sort_keys=True)] = item
    return [choices[k] for k in sorted(choices)]


def packets(directory, filenames):
    if not filenames:
        raise ValueError("supply at least one replay")
    runs = []
    for filename in filenames:
        with open(filename) as f:
            runs.append({(r["request"]["query"], r["request"]["ontologyOrder"] == "matches"):
                         r["results"] for r in map(json.loads, f)})
    matrix = collections.Counter()
    tasks = []
    for case in cases():
        choices = pool(case, runs)
        matrix[case["domain"], case["panel"], bool(choices)] += 1
        tasks.append(dict(case, candidates=[dict(x, grade=None) for x in choices],
                          acceptableIRIs=None, preferredSources=None, noResultCorrect=None, notes=""))
    # Give both reviewers the same stratified subset, plus all missing-result controls and heart tasks.
    sample = [t for i, t in enumerate(tasks) if (i // 4) % 6 == 0 or t["query"] in ("heart", "zzunmatched329")]
    for name, selected in [("bank", tasks), ("reader1", sample), ("reader2", sample)]:
        rng = random.Random(name)
        rng.shuffle(selected)
        with (directory / (name + ".jsonl")).open("w") as out:
            for task in selected:
                rng.shuffle(task["candidates"])
                print(json.dumps(task, ensure_ascii=False), file=out)
    print("cases", len(tasks), "paired sample", len(sample))
    for domain in DOMAINS:
        print(domain, {p: (matrix[domain, p, True], matrix[domain, p, False]) for p in PURPOSE})


if __name__ == "__main__":
    if len(sys.argv) == 1:
        for request in requests():
            print(json.dumps(request))
    else:
        packets(Path(sys.argv[1]), sys.argv[2:])
