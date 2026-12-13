import json
import sqlite3
import unittest

from prospective import Trial, impact
from switch_availability import classify, telemetry


class ProspectiveTest(unittest.TestCase):
    def setUp(self):
        self.trial = Trial("Time unit", lambda *_: (True, .5))
        self.request = dict(query="year", types=["class"], offset=0)
        self.sources = [dict(sourceAcronym=a, sourceSystem="bioportal", served="local",
                             authority="authority", version={"id": a}) for a in "ABCDE"]
        self.hits = [dict(termLabel="Year", termIri="urn:"+a, termType="class",
                          sourceSystem="bioportal", matchType="termLabel", obsolete=False,
                          sourceAcronym=a, definition="time unit" if a == "D" else "") for a in "ABCDE"]
        self.response = dict(query="year", sources=self.sources, results={"class": {"collection": self.hits}})

    def pick(self, rank=3, order="ABCDE", visible=None, **override):
        hit = self.hits[rank]
        event = dict(query=self.request["query"], surface="termFold", narrowed=False, offset=0, foldSize=5,
                     shownRank=rank, sessionId="private-id", termIri=hit["termIri"], sourceAcronym=hit["sourceAcronym"])
        event.update(override)
        self.trial.pick(event, list(order), visible)
        return dict(source=hit["sourceAcronym"], iri=hit["termIri"])

    def test_shadow_frozen_before_pick_and_output_only_counts(self):
        self.trial.show(self.request, self.response)
        self.hits[3]["definition"] = ""
        chosen = self.pick()
        result = self.trial.finish([chosen])
        self.assertEqual(result["first_gain"], 1)
        self.assertTrue(all(type(n) is int for n in result.values()))
        for raw in ("year", "Time unit", "private-id", "urn:"):
            self.assertNotIn(raw, json.dumps(result))

    def test_removed_or_cancelled_not_counted_as_kept(self):
        self.trial.show(self.request, self.response)
        self.pick()
        self.trial.remove(0)
        self.trial.show(self.request, self.response)
        chosen = self.pick(2)
        result = self.trial.finish([chosen])
        self.assertEqual(result["removed_first"], 1)
        self.assertEqual(result["correction_unchanged"], 1)
        self.assertNotIn("first_gain", result)
        self.assertNotIn("applied_correction", self.trial.finish(None))

    def test_stale_mismatched_or_pinned_draft_is_excluded(self):
        self.trial.show(self.request, self.response)
        chosen = self.pick()
        self.assertEqual(self.trial.finish([{**chosen, "version": "pin"}]), {"excluded": 1})
        self.pick()
        self.assertEqual(self.trial.finish(None), {"excluded": 1})

    def test_bad_selection_invalidates_whole_field(self):
        for override in [dict(order="ABCED"), dict(sessionId=""), dict(shownRank=2),
                         dict(termIri="wrong"), dict(offset=1), dict(foldSize=6), dict(query="month"),
                         dict(narrowed=True), dict(surface="branchFold")]:
            self.trial = Trial("unit", lambda *_: (True, .5))
            self.trial.show(self.request, self.response)
            chosen = self.pick(**override)
            self.assertEqual(self.trial.finish([chosen]), {"excluded": 1})

    def test_session_rotation_or_scope_cannot_join(self):
        self.trial.show(self.request, self.response)
        self.pick()
        self.trial.show(self.request, self.response)
        self.pick(1, sessionId="another")
        self.assertEqual(self.trial.finish(None), {"excluded": 1})
        self.trial = Trial("unit", None)
        self.trial.show(dict(self.request, sources=["D"]), self.response)
        self.pick()
        self.assertEqual(self.trial.finish(None), {"excluded": 1})

    def test_rendered_source_can_be_out_of_view_and_removed(self):
        self.trial.show(self.request, self.response)
        first = self.pick()
        self.request["query"] = self.response["query"] = "week"
        for hit in self.hits:
            hit.update(termLabel="week", termIri=hit["termIri"] + "-week")
        self.trial.show(self.request, self.response)
        self.pick(2, visible=[True, True, True, False, False])
        self.trial.remove(1)
        result = self.trial.finish([first])
        self.assertEqual(result["switch_pick_prior_obscured"], 1)
        self.assertEqual(result["removed_switch_present"], 1)
        self.assertNotIn("applied_switch_present", result)

    def test_impact_counts_only_crossing_third(self):
        self.assertEqual([impact(4, i) for i in range(6)],
                         ["unchanged", "unchanged", "loss", "unchanged", "gain", "unchanged"])

    def test_source_presence_is_distinct_from_availability(self):
        target = "C", "urn:C"
        self.assertEqual(classify(self.hits, target, "X", set()), "prior_absent")
        self.assertEqual(classify(self.hits, target, "A", set()), "prior_above")
        self.assertEqual(classify(self.hits, target, "D", set()), "prior_below_in_top5")
        self.assertEqual(classify(self.hits, target, "A", {"urn:A"}), "prior_already_chosen_or_ineligible")
        self.hits[0]["termIri"] = "urn:C"
        self.assertEqual(classify(self.hits, target, "A", set()), "same_iri")

    def test_session_pairs_do_not_cross_boundaries(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.execute("""CREATE TABLE picker_selection(id INTEGER PRIMARY KEY, session_id, surface, acronym,
                      term_iri, narrowed, page_offset, shown_rank, fold_size, formula_version)""")
        for session, source, scope, formula in [("a","X",0,1), ("b","Z",0,1), ("a","Y",0,1),
                                                ("a","X",1,1), ("a","X",0,1), ("a","Y",0,2)]:
            db.execute("INSERT INTO picker_selection VALUES(NULL,?,'termFold',?,'term',?,0,0,1,?)",
                       (session,source,scope,formula))
        self.assertEqual(telemetry(db), dict(events=6, terms=6, eligible_terms=5, session_pairs=1,
                                              session_source_changes=1))
