"""Sampling, review integrity and diagnostic-corpus regression tests."""
import csv
import tempfile
import unittest
from collections import Counter
from pathlib import Path

import evaluate as ev
import review_pool as rp


def run_order(candidate="acbde", baseline="abcde"):
    return {"q": ev.ReplayRow("q", "=query", tuple(baseline), tuple(candidate),
                              tuple(baseline), tuple(candidate))}


class ReviewPool(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.corpus = [ev.CorpusQuery("q", "=query", "test", "dev")]
        self.items = rp.pool(self.corpus, [run_order()])

    def test_pool_is_blind_and_deterministic(self):
        self.assertEqual(Counter(i["stratum"] for i in self.items), {"change": 1, "control": 1})
        self.assertEqual(self.items, rp.pool(self.corpus, [run_order(), run_order()]))
        self.assertFalse(rp.pool(self.corpus, [run_order()], split="test"))
        rp.export(self.items, self.root / "pool")
        with (self.root / "pool/review.csv").open() as stream:
            rows = list(csv.DictReader(stream))
        self.assertEqual(set(rows[0]), {"query", "category", "option_a", "option_b",
                                        "review_id", "reason", "verdict"})
        self.assertEqual(rows[0]["query"], "'=query")
        self.assertTrue(all(not row["verdict"] and not row["reason"] for row in rows))
        with self.assertRaises(FileExistsError):
            rp.export(self.items, self.root / "pool")

    def test_cutoff_crossing_in_either_order_and_prior_judgment(self):
        # e enters rank 2 from rank 5. b moves outside the cutoff.
        q = ev.CorpusQuery("q", "=query", "test", "dev",
                           preferences=(ev.PreferencePair("E ", "c", "reason"),))
        runs = [run_order("aebcd"), run_order("acbde")]
        items = rp.pool([q], runs, depth=2)
        self.assertEqual(items, rp.pool([q], runs[::-1], depth=2))
        self.assertEqual({"".join(sorted((x["option_a"], x["option_b"]))) for x in items},
                         {"be", "de", "bc"})

    def test_neither_winner_is_an_option(self):
        items = rp.pool(self.corpus, [run_order("edcba")])
        self.assertEqual(len(items), 3)
        for row in items:
            self.assertFalse(set("ae") & {row["option_a"], row["option_b"]})

    def test_inconsistent_baseline(self):
        with self.assertRaises(ev.ValidationError):
            rp.pool(self.corpus, [run_order(), run_order(baseline="acbde")])

    def votes(self, name, choices):
        path = self.root / name
        with path.open("w", newline="") as stream:
            writer = csv.DictWriter(stream, fieldnames=rp.COLUMNS)
            writer.writeheader()
            for item, choice in zip(self.items, choices):
                writer.writerow(dict(rp.visible(item), verdict=choice, reason="rationale"))
        return path

    def test_consensus_preserves_disagreement_and_unfinished(self):
        first = self.votes("left", ["B", "a"])
        second = self.votes("right", ["b", "b"])
        counts = rp.adjudicate(self.corpus, self.items, [first, second], self.root / "out")
        self.assertEqual(counts, {"directional": 1, "conflict": 1})
        query, = ev.load_corpus(self.root / "out/consensus.jsonl")
        pair, = query.preferences
        self.assertEqual(pair.preferred, self.items[0]["option_b"])
        for choice in ("tie", "", "both_poor", "unclear"):
            reviews = [self.votes(f, [choice, ""]) for f in ("x", "y")]
            dest = self.root / ("partial-" + choice)
            rp.adjudicate(self.corpus, self.items, reviews, dest)
            self.assertFalse((dest / "consensus.jsonl").exists())
            self.assertTrue((dest / "unresolved.json").exists())

    def test_tampering_and_missing_votes(self):
        path = self.votes("one", ["a", "a"])
        with self.assertRaises(ev.ValidationError):
            rp.adjudicate(self.corpus, self.items, [path, path], self.root / "out")
        for field in ("=query", "rationale", self.items[0]["review_id"]):
            path = self.votes("one", ["a", "a"])
            path.write_text(path.read_text().replace(field, ""))
            with self.assertRaises(ev.ValidationError):
                rp.decisions(self.items, path)
        for choices in (["a"], ["a", "unknown"]):
            with self.assertRaises(ev.ValidationError):
                rp.decisions(self.items, self.votes("one", choices))


if __name__ == "__main__":
    unittest.main()
