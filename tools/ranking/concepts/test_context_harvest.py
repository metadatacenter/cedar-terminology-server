import json
import unittest

from context_harvest import harvest, text
from context_cases import echoes


class ExampleSnapshot:
    def artifacts(self, types):
        if "template" in types:
            fields = {}
            for key, vc in [
                    ("choice", {"classes": [{"uri": "A"}, {"uri": "Z"}]}),
                    ("open", {"ontologies": [{"acronym": "O"}]}),
                    ("fixed", {"branches": [{}], "defaultValue": {"uri": "A"}})]:
                fields[key] = {"items": {"schema:name": key, "_valueConstraints": vc}}
            yield {"type": "template"}, json.dumps({
                "@id": "template", "schema:name": "Test", "properties": {
                    "group": {"items": {"properties": fields, "_ui": {"propertyLabels": {"open": "Label"}}}}
                }})
        else:
            answer = {"@id": "B", "rdfs:label": "hidden"}
            for parent in ("template", "other"):
                yield {"type": "instance"}, json.dumps({
                    "schema:isBasedOn": parent,
                    "group": [{"choice": answer, "open": [answer, answer], "fixed": answer}]
                })


class HarvestTest(unittest.TestCase):
    def test_open_repeated_nested_fields_and_explicit_classes_remain_separate(self):
        rows, counts = harvest(ExampleSnapshot(), {"A", "B"})
        self.assertEqual(rows, {("authored", "choice", "test"): {"A"},
                                ("recorded", "label open", "test"): {"B"}})
        self.assertEqual(counts["matched_open_answers"], 2)
        self.assertEqual(counts["matched_explicit_classes"], 1)

    def test_target_echo_requires_whole_phrase(self):
        self.assertTrue(echoes("B-cell", ("isolated B CELL type", "")))
        self.assertFalse(echoes("cell", ("cellular", "cells")))
        self.assertFalse(echoes("B cell", ("B", "cell")))
        self.assertEqual(text("Sample", "Sample", "from https://example.com/Secret"), "sample from")


class BatchTest(unittest.TestCase):
    def test_controls_preserve_query_and_kind_and_exclude_keys(self):
        import tempfile
        from pathlib import Path
        from context_cases import prepare, digest, rows
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            manifest = {"snapshot": "fixture"}
            traces, matches = [], []
            for query in ("one", "two"):
                traces.append(dict(id=query, query=query, candidate=[{"group": {"label": "target"}}]))
                for kind in ("authored", "recorded"):
                    for n in ("a", "b"):
                        matches.append(dict(id=query, field=query+n, template=kind, kind=kind, ranks=[1]))
            for key, name, data in (("matches", "matches", matches), ("trace", "refined-trace", traces),
                                    ("evidence", "evidence", [])):
                path = root/(name+".jsonl")
                path.write_text("".join(json.dumps(r)+"\n" for r in data))
                manifest[key] = digest(path)
            (root/"manifest.json").write_text(json.dumps(manifest))
            prepare(root, root, root/"out", 5, within_query=True)
            for batch in rows(root/"out/inputs.jsonl"):
                self.assertNotIn("target", json.dumps(batch))
                for item in batch["items"]:
                    self.assertEqual(set(item), {"field", "template", "controls"})
                    for f, t in item["controls"]:
                        self.assertTrue(f.startswith(batch["query"]))
                        self.assertEqual(t, item["template"])
