# Evaluating the order of concept labels

When an author searches for *melanoma*, should *Malignant melanoma* precede
*Melanoma Pathway*? What changes when the author explicitly types *melanoma pathway*?
This experiment evaluates those label choices before the author opens a group to
choose an ontology. A shared label does not establish semantic equivalence among its IRIs.

Start with the [replay commands](../README.md#compare-concept-ordering-between-labels).
The [Java experiment](../experiments/README.md#ordering-concepts-across-the-terms-tab)
uses the terminology server's first 100 Terms groups and explains every rank change.
The Python 3.11+ evaluator uses only the standard library and can run independently.

## What the corpus represents

The 289 public biomedical queries and 667 pair preferences are **provisional, machine-authored
hypotheses**. Candidate labels were sampled from targeted local terminology lookups. A
second pass removed unsupported positive grades, including cell processes offered as
cell types. Some queries have no agreed target and remain for coverage and future review.
A category is an intent hypothesis, not a fact about a user. A result can be useful for
discovery without being a valid substitute for another term.

The 16 categories include explicit pathway, measurement and terminology queries as
counterexamples to blanket demotion. Other cases cover synonyms, ambiguous strings,
punctuation and identifiers. Label-level identifier tests cannot establish that a hit
has the right IRI. Retain the server's identifier regressions as a separate gate.

The 205 development cases cover 14 topic families. The 84 test cases cover six others.
Families touching earlier development probes stay in development. The partitions have
no overlapping normalized query or judgment strings. The split is intentionally uneven.
For example, organism queries are development-only. The corpus was selected with access
to the local index and cannot estimate real traffic, clinical relevance or generalization
to other projects. Once a test case informs tuning, reserve a fresh family for confirmation.

Each JSONL record has a unique string `id`, `query`, `category` and `split` (dev or test).
The corpus also supplies `topic_family`, `intent_summary`, `judgment_status` and
`judgment_provenance`. Optional judgments include an `exact_first_label`, lists of
`preferred_labels`, `acceptable_labels`, `undesirable_labels` and a `preferences`
array. Each directed comparison names `preferred`, `dispreferred`, `reason` and
`pair_type`. Missing judgments should stay missing until reviewed.

## Inspect a comparison

Replay JSONL has exactly four keys per row. Both arrays must contain the same unique
labels after trimming edge whitespace and lowercasing. Internal spacing, punctuation and
diacritics are significant. Use the scorer inputs from `check_replay.py`, which verifies
the raw Java output before merging equivalent spellings. No missing query is allowed by
default. An empty pool and a missing query are distinct.

From this directory, try the small synthetic examples.

```bash
python3 -B -m unittest discover
python3 -B evaluate.py validate-corpus --corpus corpus.jsonl --strict-hygiene
python3 -B evaluate.py evaluate --corpus fixtures/synthetic_corpus.jsonl \
  --replay fixtures/synthetic_replay.jsonl --bootstrap 2000
```

Read coverage first. A comparison is evaluable only when both labels occur in the
retrieved pool. The report separates one-sided and wholly absent pairs. Micro accuracy
weights each observed pair equally. Macro accuracy averages per-query accuracy. Compare
these with the number of pairs whose relative order actually changed. A tie on every
judged pair can coexist with a substantially different top five.

Reciprocal rank rewards the first target. Hit rates report whether it appears by a given
position. Unconditional scores count a missing target as a miss. Conditional scores show
ordering given retrieval. Graded nDCG uses preferred and acceptable labels with higher
gain for preferred labels. Sparse judgments give unjudged results zero gain, so inspect
changes manually. Intrusions track explicitly discouraged results. The improvement and
regression lists are diagnostic triage, not a release criterion. Confidence intervals
resample paired queries and do not account for correlation within topic families or
errors in the judgments.

## Independent review

Use a new private output directory per export. Keep `*_key.jsonl` away from reviewers.
Share only the review packet. Author intent summaries can contain the proposed answer,
so packets omit that text. Give reviewers the query and category, randomize the
alternatives, and allow ties, uncertainty and rejection of both. Record the rationale
for disagreements before adjudication. Sampling changed lists is useful for diagnosing
differences and does not measure the overall frequency of improvement.

```bash
python3 -B evaluate.py export-review --mode pairs --corpus corpus.jsonl \
  --out-dir "$W/pairs"
python3 -B evaluate.py export-review --mode side-by-side --corpus corpus.jsonl \
  --split test --replay "$W/scoring/support.jsonl" --top-k 5 --seed 14122026 \
  --out-dir "$W/held-out"
```

The JSONL packet preserves exact display text. Use the key matching that export and
seed. Distinct exports may reuse review IDs. Keep expert judgments separate from
the original provisional expectations. See the [independent review protocol](../VALIDATION.md).

## Review results below first place

Use the [sensitivity report](SENSITIVITY.md) to measure lower-rank corrections,
regressions, cutoff crossings and unjudged movement.

Keep the original benchmark intact. Run the same validated replay a second time
with [below_first.jsonl](below_first.jsonl). This separate diagnostic sample adds
288 machine-authored preferences on 164 queries from the original split, including
78 on test queries. All 289 IDs remain so the same replay can be checked strictly.
An empty preference list contributes no evidence about quality.

These are **post-replay hypotheses**. We pooled reversals touching the top five
across the lexical, qualifiers, support and guarded variants, mixed in adjacent
comparisons with stable order, and considered the query, category and two labels
with ranks and model names hidden. A directional rationale was recorded for
162 changed pairs and 126 controls. Uncertain comparisons, conflicting grades
and cross-split label overlap were left out. The pair type describes the sampling
stratum across the original variants. A particular candidate can leave a
`change` pair untouched. Keep this sample separate in every comparison. Its
test topics remain distinct from development, but disagreement sampling and
machine preferences make it unsuitable for estimating population gains or
selecting a production model.

To collect independent judgments, set REPLAYS to the directory of validated
four-column scorer inputs and WORK to a **private** working directory. Use the
same inputs, depth, split and seed for export and import.

```bash
python3 -B review_pool.py --corpus corpus.jsonl --depth 5 --seed 1 \
  --replays "$REPLAYS"/*.jsonl --out "$WORK/packet"
# After two independent reviews
python3 -B review_pool.py --corpus corpus.jsonl --depth 5 --seed 1 \
  --replays "$REPLAYS"/*.jsonl --out "$WORK/reviewed" \
  --reviews "$WORK/first.csv" "$WORK/second.csv"
```

The sampler excludes previously judged pairs, the baseline winner and any new
winner. An inversion qualifies if either order places either label within the
cutoff. Each query also contributes at most one unjudged adjacent baseline pair
inside the cutoff whose order stays stable. Use `--split test` to limit both steps
to the test packet. Consensus retains all query IDs for strict replay validation.

Give each reviewer **only** a copy of `review.csv`. Keep the key, provisional
answers, and model outputs private. Import every column as text and preserve the
original rows. Choose which label to show earlier for the given query and category.
Enter `a` or `b` and a short reason, `tie`, `both_poor`, or `unclear`. Leave
unfinished rows blank. Do not infer which ontology or identifier a user should
select. Only matching directional votes with reasons enter `consensus.jsonl`.
Other outcomes remain in `unresolved.json`. No consensus file is produced without
directional agreement. Check reviewers' independence and resolve cycles or
split overlap before using a reviewed corpus. Run the same evaluator on the
consensus file separately from all provisional hypotheses.

## Stress test broad searches

Freeze queries before examining any candidate. From the server checkout, use a new
private directory for WORK, the local terminology store for STORE and its one-acronym
per line allowlist for SCOPE.

```bash
set -e
umask 077
C=tools/ranking/concepts
python3 -B "$C/broad_queries.py" "$STORE/search-index.sqlite" "$WORK/broad.jsonl"
tools/ranking/experiments/run.sh concepts "$STORE" "$SCOPE" "$WORK/broad.jsonl" "$WORK/capture"
python3 -B "$C/check_replay.py" "$WORK/capture" "$WORK/broad.jsonl" "$SCOPE"
```

The query generator takes a read-only transaction over active preferred labels from
twelve source acronyms. It selects simple English spellings of up to four words.
It excludes normalized queries from the original benchmark and removes duplicates
in selection order. The sample contains 20 anchors such as *cell*, *heart* and
*cancer*, 280 frequent words, 100 labels with explicit qualifier intent, 300
labels with many descendants, 150 leaf labels and 150 common five-letter
prefixes. Prefixes can themselves be words. Sources rotate for the three
label samples. Within-source ties and random selections use a seeded digest.
The source marks where a query came from. It never filters search results.

This is a diagnostic workload. Frequent here means frequent in selected terminology
labels. It says nothing about user traffic. Labels can be imported across sources,
topics can overlap with the development corpus, and sampling preferred labels
makes exact hits likely. Retain the input file and its hash because releases
change. There are no relevance grades in this file. Inspect broad queries,
explicit intent and partial input separately before drawing conclusions.

### Inspect returned labels

A verified four-variant capture can be rescored without visiting the store.
Use a new destination and confirm that each legacy comparison and trace is
identical to the original before interpreting the new variant.

```bash
tools/ranking/experiments/run.sh concepts --rescore "$WORK/capture" "$WORK/broad.jsonl" "$WORK/rescored"
for file in "$WORK"/capture/*.jsonl; do
  cmp "$file" "$WORK/rescored/$(basename "$file")"
done
python3 -B "$C/inspect_orders.py" "$WORK/rescored" "$WORK/broad.jsonl" "$SCOPE" \
  "$WORK/Orders.html" > "$WORK/orders.json"
```

Open the self-contained HTML locally. Filter by query, sample or changed
position range. The ten labels in each column are the raw display groups.
The report checks every case before rendering. It flags empty lists,
numeric labels, possible negation, retired results and promotions without
a literal substring or known exact alias in the first five. Treat these
as inspection prompts. For example, a retired result can legitimately
follow all available active groups. Movement and review counts describe
queries, not individual terms or users. Keep this unblinded report away
from anyone making independent judgments.
