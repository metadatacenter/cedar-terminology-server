"""Scientific controls for the shipped provisional corpus."""
import json
from pathlib import Path
import tempfile
import unittest

from evaluate import ValidationError, load_corpus, normalize_label

HERE = Path(__file__).resolve().parent


class CorpusContract(unittest.TestCase):
    def test_split_is_disjoint_even_across_alias_and_pair_labels(self):
        labels = {"dev": set(), "test": set()}
        topics = {"dev": set(), "test": set()}
        for row in load_corpus(HERE / "corpus.jsonl"):
            self.assertTrue(row.topic_family)
            topics[row.split].add(row.topic_family)
            group = labels[row.split]
            group.add(normalize_label(row.query))
            group.update(row.relevant_norms)
            group.update(row.undesirable_norms)
            if row.exact_first_norm:
                group.add(row.exact_first_norm)
            for pair in row.preferences:
                group.update([pair.preferred_norm, pair.dispreferred_norm])
                self.assertNotIn(pair.preferred_norm, row.undesirable_norms)
                self.assertNotIn(pair.dispreferred_norm, row.preferred_norms)
        self.assertTrue(topics["dev"] and topics["test"])
        self.assertFalse(topics["dev"] & topics["test"])
        self.assertFalse(labels["dev"] & labels["test"])
        probes = json.loads((HERE.parent / "eval-queries.json").read_text(encoding="utf-8"))
        self.assertFalse(labels["test"] & {normalize_label(q["query"]) for q in probes["queries"]})

    def test_reject_duplicate_json_keys_and_non_finite_numbers(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "queries"
            for field in ['"query":"other"', '"metadata":NaN', '"extra":{"field":0,"field":2}']:
                path.write_text('{"id":"x","query":"cell","category":"c","split":"dev",' + field + '}')
                with self.assertRaises(ValidationError):
                    load_corpus(path)


if __name__ == "__main__":
    unittest.main()
