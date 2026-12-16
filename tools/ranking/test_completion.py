import copy
import json
import unittest

import completion
import identifier_paths as paths

VERSION = "a"*64
CASE = dict(scope="all", category="shared", query="epithelial cell", term="CL_0000066",
            preferOver="CL_0000082")


def folded(case, limit, entries):
    groups = []
    for i, hits in enumerate(entries, 1):
        groups.append(dict(key=str(i), position=i, hits=[
            dict(iri=completion.OBO+id_, source=source, version=VERSION, row=j)
            for j, (source, id_) in enumerate(hits, 1)]))
    return dict(request=completion.request(case, limit), results={"class": groups})


class Completion(unittest.TestCase):
    def test_case_inventory(self):
        cases = json.loads(completion.CASES.read_bytes())
        self.assertEqual(30, len({json.dumps(completion.request(case, 10)) for case in cases}))
        self.assertEqual({"identifier", "exact", "shared", "prefix", "synonym"}, {c["category"] for c in cases})

    def test_imports_are_distinct_from_the_intended_source(self):
        hits = [[("OTHER", "CL_0000066"), ("CL", "CL_0000066")], [("CL", "CL_0000082")]]
        a, b = folded(CASE, 1, hits[:1]), folded(CASE, 2, hits)
        result = completion.score([CASE], [a], [b], 1, 2)
        row, = result["cases"]
        self.assertEqual((1, 2, "preferred"), (row["rank"], row["row"], row["preferredOrder"]))
        self.assertTrue(row["samePrefix"])
        a["results"]["class"][0]["hits"].pop()
        stats = completion.score([CASE], [a], [b], 1, 2)["totals"]["all"]
        self.assertEqual(1, stats["otherSourceOnly"])
        self.assertEqual(1, stats["prefixDifferences"])
        self.assertEqual(1, stats["lostFromPrefix"])
        self.assertEqual(0, stats["firstPage"]["mrr"])

    def test_inverted_order_and_missing_targets_do_not_disappear(self):
        hits = [[("CL", "CL_0000082")], [("CL", "CL_0000066")]]
        a, b = folded(CASE, 1, hits[:1]), folded(CASE, 2, hits)
        stats = completion.score([CASE], [a], [b], 1, 2)["totals"]["all"]
        self.assertEqual(1, stats["inversions"])
        self.assertEqual(0, stats["lostFromPrefix"])
        self.assertEqual(1, stats["firstPage"]["misses"])
        self.assertEqual(.5, stats["reference"]["mrr"])

    def test_pin_scope_and_request_integrity_apply_to_every_hit(self):
        case = dict(CASE, scope="pinned", version=VERSION)
        valid = folded(case, 2, [[("CL", "CL_0000066")], [("CL", "CL_0000082")]])
        for update in ({"version": "b"*64}, {"source": "EX"}, {"row": 2}):
            bad = copy.deepcopy(valid)
            bad["results"]["class"][1]["hits"][0].update(update)
            with self.assertRaises(ValueError):
                completion.page(case, bad, 2)
        valid["request"]["query"] = "other"
        with self.assertRaises(ValueError):
            completion.page(case, valid, 2)
        with self.assertRaises(ValueError):
            completion.score([case], [], [], 1, 2)

    def test_prefix_equality_cannot_hide_a_loss_on_both_pages(self):
        def result(hits):
            pages = [folded(CASE, n, hits) for n in (1, 2)]
            return dict(caseDigest="same", **completion.score([CASE], [pages[0]], [pages[1]], 1, 2))
        baseline = result([[("CL", "CL_0000066")]])
        empty = result([])
        self.assertEqual(0, empty["totals"]["all"]["prefixDifferences"])
        loss, = completion.regressions(baseline, empty)
        self.assertEqual(["rank", "fullRank"], loss["reasons"])
        self.assertFalse(completion.regressions(empty, baseline))
        with self.assertRaises(ValueError):
            completion.regressions(baseline, dict(empty, caseDigest="different"))

    def test_controls_check_the_returned_source_even_on_an_empty_page(self):
        case = dict(CASE, scope="source")
        pinned = dict(case, scope="pinned", version=VERSION)
        def control(c, hits):
            return dict(request=completion.request(c, paths.LIMIT), response=dict(
                query=c["query"], sources=[dict(sourceAcronym="CL", version=dict(id=VERSION))],
                results={"class": dict(currentOffset=0, collection=hits)}))
        empty = control(case, [])
        found = control(pinned, [dict(sourceAcronym="CL", type="class", termIri=completion.OBO+case["term"])])
        pairs = [(case, pinned)]
        self.assertEqual(1, paths.compare(pairs, [empty, found])["snapshotHits"])
        for invalid in ([empty], [found, empty], [empty, found, found]):
            with self.assertRaises(ValueError):
                paths.compare(pairs, invalid)
        empty["response"]["sources"][0]["version"]["id"] = "b"*64
        with self.assertRaises(ValueError):
            paths.compare(pairs, [empty, found])

    def test_exact_probe_must_abstain_on_pins_and_return_the_selected_release(self):
        case = dict(CASE, scope="source", query="CL:0000066")
        pairs = [(case, dict(case, scope="pinned", version=VERSION))]
        rows = []
        for stimulus, status, version in paths.experiment(pairs):
            hit = status == "hit"
            result = dict(status=status, version=version, source="CL" if hit else None,
                          iri=completion.OBO + case["term"] if hit else None)
            rows.append(dict(request=completion.request(stimulus, paths.LIMIT), result=result,
                             p50ms=1, p95ms=2, repetitions=10))
        self.assertEqual(1, paths.check_experiment(pairs, rows)["hits"])
        with self.assertRaises(ValueError):
            paths.check_experiment(pairs, rows[:-1])
        rows[1]["result"] = rows[0]["result"]
        with self.assertRaises(ValueError):
            paths.check_experiment(pairs, rows)

    def test_identifier_gate_checks_both_paths_and_the_reason_for_the_first_hit(self):
        case = dict(CASE, scope="source", query="CL:0000066")
        pair = (case, dict(case, scope="pinned", version=VERSION))
        source = dict(sourceAcronym="CL", sourceSystem="bioportal", served="local", version=dict(id=VERSION))
        hit = dict(sourceAcronym="CL", sourceSystem="bioportal", type="class",
                   termIri=completion.OBO+case["term"], matchType="identifier")
        def rows():
            return [dict(request=completion.request(c, paths.LIMIT), response=dict(
                query=c["query"], sources=[source], results={"class": dict(
                    currentOffset=0, totalCount=2, collection=[hit])})) for c in pair]
        self.assertEqual(1, paths.compare([pair], rows(), require_first=True)["indexHits"])
        for path in (0, 1):
            for wrong in ([], [hit, hit], [dict(hit, termIri="urn:other"), hit], [dict(hit, matchType="termLabel")],
                          [dict(hit, sourceSystem="elsewhere")], [dict(hit, matchedLabels=[{"label": "wrong"}])]):
                bad = rows()
                bad[path]["response"]["results"]["class"]["collection"] = wrong
                with self.assertRaises(ValueError):
                    paths.compare([pair], bad, require_first=True)


if __name__ == "__main__":
    unittest.main()
