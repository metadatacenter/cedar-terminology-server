import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from inspect_orders import flags, summarize, write_report


def score(label, position, **kwargs):
    group = dict(identifier=False, obsolete=False, exactAlias=False, label=label)
    group.update(kwargs)
    return dict(group=group, position=position)


class InspectionTest(unittest.TestCase):
    def test_flagging_exempts_identifiers_and_separates_missing_evidence(self):
        self.assertEqual(["empty"], flags("missing", []))
        rows = [score("123", 1, identifier=True, obsolete=True), score("cell", 2),
                score("1234", 4, exactAlias=True), score("no cell", 5), score("other", 8)]
        self.assertEqual(["indirect promotion", "number", "possible negation"], flags("cell", rows))
        self.assertFalse(flags("123", [score("1234", 1)]))
        self.assertFalse(flags("no cell", [score("no cell seen", 1)]))
        self.assertEqual(["retired"], flags("cell", [score("old cell", 1, obsolete=True)]))

    def test_embedded_labels_are_inert_and_round_trip(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "orders.html"
            cases = [dict(query="</script><script>bad()</script>β", changes=["v1@5"],
                          flags=[[], ["number"], []])]
            write_report(cases, path)
            text = path.read_text()
            self.assertEqual(text.count("</script>"), 1)
            embedded = text.split("const data = ", 1)[1].split(";\n", 1)[0]
            self.assertEqual(json.loads(embedded), cases)
            self.assertEqual(summarize(cases), {"queries": 1, "v1@5": 1, "v1 number": 1})
            with self.assertRaises(FileExistsError):
                write_report(cases, path)


if __name__ == "__main__":
    unittest.main()
