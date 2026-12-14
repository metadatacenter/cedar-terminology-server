# How much ranking change can we detect below first place?

A search for *melanoma* can keep the same first result while *Malignant melanoma*
moves ahead of *Melanoma Pathway*. Top-one accuracy cannot detect this. Even
pairwise accuracy will miss it if every judgment involves the first result.
Start with **how many reversals have judgments**, then examine corrections and
regressions separately. Equal totals can mask substantial movement.

## Reproduce a comparison

From this directory, point `REPLAYS` at the four-key JSONL scorer inputs from
[replay validation](../README.md#compare-concept-ordering-between-labels).
Use a separate private `WORK` directory for the outputs. Python 3.11 or newer
with the standard library is sufficient.

```bash
set -e
umask 077
python3 -B -m unittest discover
for sample in corpus below_first; do
  python3 -B evaluate.py validate-corpus --corpus "$sample.jsonl" --strict-hygiene
  for file in "$REPLAYS"/*.jsonl; do
    base="$WORK/$sample/$(basename "$file" .jsonl)"
    python3 -B sensitivity.py --corpus "$sample.jsonl" --replay "$file" \
      --out "$base.json" --markdown "$base.md"
  done
done
```

`corpus.jsonl` is the original benchmark. `below_first.jsonl` contains separate
[post-replay comparisons](README.md#review-results-below-first-place) on the same
queries. Compare both with the same baseline. Never pool them to claim an
improvement. The second sample deliberately targets disagreements. The report
also accepts a separate reviewed consensus file.

The evaluator shares the strict loaders in `evaluate.py`. A replay must preserve
the same normalized labels in both orders, with no duplicates. Equality trims
both ends and lowercases. Internal whitespace, punctuation and accents matter.
The default limit is 100 labels per list. Use `--max-labels 0` to remove the
limit, bearing in mind that counting all inversions takes quadratic time.
Missing queries fail unless explicitly allowed by `--allow-partial-replay`.
In that case inspect replay coverage before comparing any scores. Empty retrieved
pools and missing queries are counted separately.

## Read the report

JSON contains `splits.all`, `splits.dev` and `splits.test`. Each has a
`summary` and breakdowns `by_category`. For individual cases, inspect
`per_query` in split and ID order. Each available comparison below first place
includes both ranks before and after, the direction, and the rationale.

1. **Count the evidence.** Under `pair_accounting`, unavailable pairs have
   only the preferred label, only the other label, or neither. They earn no
   credit and stay outside the accuracy denominator. The baseline divides the
   remaining pairs into those involving its winner and those with both labels
   at positions 2 or lower. This partition stays fixed even if a candidate
   promotes a new winner. Check `rank_one` for changes to the winner.
2. **Count what moved.** Under `below_first_inversions`, every reversal of two
   labels below the baseline winner counts once, including unjudged reversals.
   The scopes cover the top 3, 5, 10 and entire pool. A reversal touches the
   top K if at least one label was there in either order. Scopes overlap.
   The judged count for the entire pool equals `below_first.reversed`.
   A zero denominator yields a null share. Each query includes up to ten
   unjudged examples touching the top ten. Use the blind packet for review.
3. **Locate the movement.** `below_first.depth_bands` groups pairs by their
   earlier baseline rank, using 2–5, 6–10 and 11+. Under `crossings_at_k`,
   a pair straddles K if just one label appears in the top K. A boundary
   swap requires both labels to cross in opposite directions. A swap of
   positions 2 and 3 touches the top five without crossing its boundary.
   Entry and exit counts are per judged pair. A query contributes to
   `unique_queries_with_crossing` only when a label crosses the boundary.
4. **Assess direction.** A correction puts the preferred label first within
   the pair. A regression breaks a previously satisfied preference. Micro
   accuracy weights each available pair equally. Macro accuracy gives each
   query with evidence equal weight. `by_pair_type` separates disagreement
   hypotheses from controls in the supplemental sample. Read both the
   counts and query coverage before interpreting a change.
5. **Check concentration.** `leave_one_query_out` identifies the minimum and
   maximum micro accuracy changes after omitting each evaluable query in turn.
   With fewer than two such queries the range is undefined. Paired bootstrap
   intervals resample whole evaluable queries, keeping all their comparisons
   together. Defaults are 2,000 draws and seed 20260401. Change them with
   `--bootstrap` and `--seed`, or use `--bootstrap 0` to disable uncertainty
   estimates. The two-sided sign test counts queries improving or regressing,
   ignoring ties. It does not test the size of the micro accuracy change.

The intervals describe variability among these queries. They cannot account for
shared topic families, choice of queries, selection on disagreement, multiple
model comparisons or mistakes in provisional labels. For a decision about
serving order, collect independent judgments and repeat on fresh topics before
using any candidate with real users.
