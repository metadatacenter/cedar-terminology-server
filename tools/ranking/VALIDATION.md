# Term-picker ranking evaluation protocol

Freeze the input manifest and these proposed gates before inspecting final results. Existing
goldens and the November reconstruction are development diagnostics. Neither is a held-out
test set. Do not train on blind review decisions. A separate final set requires verified project,
lineage and time metadata. Unknown membership blocks a claim of independence.

1. Require zero pin, source filter, leaf eligibility, release or repeated-page violations.
2. Require at least two percentage points more exact source and IRI hits in the first three
   visible rows of the intended fold, with a paired 95% lower bound above zero. Bootstrap
   queries together, including repeated targets. Report label placement independently.
3. Allow at most two points of top-three loss per domain and one point of graded nDCG@5 loss.
   Send domains with fewer than 30 cases or unresolved disagreements for review.
4. Require no increase in missing results on answerable tasks. A novel result on a deliberately
   unanswerable task requires review. Never discard a zero-hit task.
5. Compare warm, otherwise idle paired runs on identical requests and hardware. Require
   p95 no higher than 1.10 times reference p95 and p99 no higher than 1.20 times reference
   p99, after five warm-ups. Record p50 too. Concurrent runs are diagnostic only.

## Blind review

Use one packet per reviewer. Independently judge suitability for the stated field, even when
several choices are valid. For terms judge concept identity and provenance. For branches check
that the subtree contains the intended choices without inappropriate siblings. For discovery
judge vocabulary scope. For narrowing check that switching to the source retains useful matches.
Grade every candidate from 0 (wrong) through 1 (related), 2 (acceptable), 3 (preferred). Mark
every equally preferred answer 3. Record missing acceptable IRIs/sources and explain ambiguous
cases. A blank grade is pending. For an empty list explicitly assess whether no result is correct.
Pool additions, have both reviewers grade them, then resolve disagreements with written reasons
before reporting final scores. Keep candidate ranks, scores, model names and historical choices
out of both packets. Record exact agreement and quadratic weighted kappa before adjudication.

Use binary gain for the single reconstructed historical target and exponential gain for graded
judgments. Score missing targets as zero with an ideal ranking over the entire judged pool.
For narrowing report the fraction of sources graded at least 2 retained at five. Report
unanswerable cases separately. Never interpret a task count as an independent judgment count.
