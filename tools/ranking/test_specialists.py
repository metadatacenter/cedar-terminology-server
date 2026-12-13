import collections
import unittest

from displaced import overlap, packet
from specialists import move_first, peer_source, record_field


class SpecialistTests(unittest.TestCase):
    def test_same_iri_including_mirrors_does_not_predict_itself(self):
        self.assertIsNone(peer_source([("A", "x"), ("B", "x")], "x"))
        self.assertIsNone(peer_source([("A", "y"), ("B", "z")], "x"))

    def test_preceding_excludes_later_values(self):
        counts = collections.defaultdict(collections.Counter)
        record_field(counts, "class", [("A", "first"), ("B", "middle"), ("C", "later")])
        self.assertEqual(counts["preceding", "class", "B", "middle"], {"A": 1})
        self.assertEqual(counts["preceding", "class", "A", "first"], {None: 1})
        self.assertEqual(counts["all_peers", "class", "B", "middle"], {None: 1})

    def test_stable_window_preserves_releases_and_repeated_sources(self):
        hits = [(s, str(i), "v") for i, s in enumerate("AAABB")]
        self.assertEqual(move_first(hits, "B", 3), hits)
        self.assertEqual(move_first(hits, "B", 5), [hits[3], *hits[:3], hits[4]])
        self.assertEqual(move_first(hits, None, 5), hits)

    def test_label_overlap_is_not_identity(self):
        result = overlap({"one": "a", "two": " b "}, {"one": "c", "three": "B"})
        self.assertEqual(result, dict(common_iris=1, common_labels=1, same_iri_changed_label=1))

    def test_packet_omits_historical_order_and_answer(self):
        cases = [dict(panel="class", query="x", historical=dict(iri="A"),
                      leaders=[dict(candidate=dict(iri="B"))])]
        row, = packet(cases, {"class": {"x": ["field"]}}, "one")
        self.assertNotIn("historical", row)
        self.assertEqual({c["iri"] for c in row["candidates"]}, {"A", "B"})
        self.assertTrue(all(c["grade"] is None for c in row["candidates"]))
