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
