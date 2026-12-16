import copy
import unittest

from page_costs import compare


class PageTrials(unittest.TestCase):
    def setUp(self):
        self.trial = dict(width=2, cycles=1, request=dict(query="cell", limit=10),
                          serialPageDigests=["a"*64, "b"*64], batches=[], summary={})
        for shape, count in (("single", 1), ("same", 2), ("mixed", 2)):
            for offset in (0, 10):
                offsets = [offset, 10-offset] if shape == "mixed" else [offset] * count
                self.trial["batches"].append(dict(shape=shape, offsets=offsets, callMs=[2]*count,
                                                  processCpuMs=3, wallMs=4, allOverlapped=count == 2))
            self.trial["summary"][shape] = dict(batches=2, calls=count*2, processCpuMeanMs=3,
                overlapping=2 if count == 2 else 0, callP50ms=2, callP95ms=2, batchWallP50ms=4, batchWallP95ms=4)

    def test_complete_and_balanced(self):
        result, = compare([[self.trial], [copy.deepcopy(self.trial)]])
        self.assertEqual([1, 1], [trial["mixedToSameCpu"] for trial in result["trials"]])

    def test_rejects_changes_and_mismeasurements(self):
        for mutate in (
            lambda t: t["serialPageDigests"].reverse(),
            lambda t: t["batches"].pop(),
            lambda t: t["batches"][0].update(allOverlapped=True),
            lambda t: t["batches"][-1].update(allOverlapped=1),
            lambda t: t["batches"][0].update(wallMs=1),
            lambda t: t["batches"][1].update(processCpuMs=float("nan")),
            lambda t: t["batches"][-1].update(offsets=[10,10]),
            lambda t: t["summary"]["mixed"].update(processCpuMeanMs=0),
        ):
            other = copy.deepcopy(self.trial)
            mutate(other)
            with self.assertRaises(ValueError):
                compare([[self.trial], [other]])
        with self.assertRaises(ValueError):
            compare([[self.trial], []])

    def test_cpu_measurements_belong_to_one_server_and_transport(self):
        target = dict(mode="local-http", pid=99, started="2026-12-13T12:55:00Z")
        live = dict(self.trial, target=target)
        self.assertEqual(target, compare([[live], [live]])[0]["target"])
        offline = dict(self.trial, target=dict(mode="offline"))
        self.assertEqual(offline["target"], compare([[self.trial], [offline]])[0]["target"])
        for other in (offline, dict(live, target=dict(target, pid=100)),
                      dict(live, target=dict(target, started="later")), dict(live, target=dict(mode="local-http"))):
            with self.assertRaises(ValueError):
                compare([[live], [other]])
            with self.assertRaises(ValueError):
                compare([[live, other], [live, other]])


if __name__ == "__main__":
    unittest.main()
