import copy
import unittest

from check_replay import check_case, unique_labels


class GuardrailTest(unittest.TestCase):
    def setUp(self):
        self.result = dict(id="a", query="cell", baseline=["retired", "Cell", "old"],
                           candidate=["retired", "Cell", "old"])
        self.trace = dict(candidate=[
            dict(group=dict(label=name, owners=0, members=1, identifier=i == 1, obsolete=i != 2),
                 position=i, tier=tier, cost=i * 4, lexical=0, qualifier=0, support=0)
            for i, (name, tier) in enumerate(zip(self.result["baseline"], (0, 1, 3)), 1)
        ])

    def test_evaluator_equivalence_is_separate_from_raw_group_identity(self):
        self.assertEqual(["MS", "M.S.", "M S"], unique_labels(["MS", "ms\u00a0", "M.S.", "M S"]))

    def test_retired_identifier_can_lead(self):
        self.assertEqual(3, len(check_case(self.result, self.trace, 100)))

    def test_consistent_looking_reorder_cannot_displace_identifier(self):
        self.result["candidate"].reverse()
        self.trace["candidate"].reverse()
        with self.assertRaisesRegex(ValueError, "priority inversion"):
            check_case(self.result, self.trace, 100)

    def test_tampered_trace(self):
        for i, field, value in ((0, "tier", 3), (1, "tier", 2), (2, "tier", 1),
                                (0, "cost", 1), (1, "position", 1)):
            trace = copy.deepcopy(self.trace)
            trace["candidate"][i][field] = value
            with self.subTest(i=i, field=field), self.assertRaises(ValueError):
                check_case(self.result, trace, 100)


if __name__ == "__main__":
    unittest.main()
