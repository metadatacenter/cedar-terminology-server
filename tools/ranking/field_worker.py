"""Feed synthetic field metadata only to the local comparison after the picker receives results."""
import json
from pathlib import Path
import sys

from field_replay import evaluate
from field_signals import MappedClasses, lexical
from third_shadow import lookup, observe

# Pick by scenario, before any choices are known. Paired scenarios share the same field.
FIELDS = {
    "time": dict(label="Age unit", prop="http://purl.obolibrary.org/obo/UO_0000003"),
    "sex": dict(label="Biological sex", prop="http://purl.obolibrary.org/obo/PATO_0000047"),
    "country": dict(label="Country", prop=None),
}


def main(store):
    evidence = lookup(store)
    classes = MappedClasses(store, {f["prop"] for f in FIELDS.values() if f["prop"]})
    for line in sys.stdin:
        record = json.loads(line)
        field = FIELDS[record["scenario"]]
        request, response = record["request"], record["response"]
        hits = [(h["sourceAcronym"], h["termIri"]) for h in response["results"]["class"]["collection"]
                if h["termLabel"].lower() == request["query"].lower()]
        versions = {s["sourceAcronym"]: s["version"]["id"] for s in response["sources"]}
        hints = lexical(field, request, response, {})
        hints.update(classes.hints(field["prop"], hits, versions))
        indices = evaluate(record["previous"], record, hints, evidence)
        answer = observe(record, evidence)
        answer["graduated"] = observe(record, evidence, "graduated")
        answer["field"] = {k: indices["field_" + k] for k in ("class_ancestor", "name_definition", "name_parent")}
        print(json.dumps(answer), flush=True)


if __name__ == "__main__":
    main(Path(sys.argv[1]))
