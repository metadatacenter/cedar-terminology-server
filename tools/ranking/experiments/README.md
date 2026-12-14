# Offline terminology experiments

Use Java 17 and the shaded application JAR from the checkout under test. This directory
is outside the serving reactor. The runner resolves one local application JAR or accepts
an absolute `CEDAR_SERVER_JAR`. The Maven wrapper runs offline, so provision the normal
Maven build and test plugins first. Run from this directory.

```bash
./run.sh test
./run.sh pinned "$snapshot" "$new_output_directory" "$authority" "$acronym" "$version_id" 5
```

## Short searches in a pinned release

Choose an authorized standalone, immutable snapshot with its matching authority, acronym
and normalized release hash. Do not pass a live database with a journal. Use a fresh
private output directory per run. Keep the snapshot, auxiliary files and results outside
Git. The pilot retains a copy, both alternatives and a report. Allow several times the
input size in disk space. Start with a medium release before testing a very large one.
The builder holds postings in memory. The runner caps the Java heap at 1 GiB.

The replay builds the standard SnapshotLabelIndex next to the private copy and waits for
verification. It compares the current server's SnapshotStore against an experimental
replacement index containing trigrams, short substring postings, identifier suffixes,
prefixes and whole-word postings. A bounded search can finish early only when the best
rank tiers supply enough classes and independently enough branches. Candidate matches
still go through SQLite predicates. The experimental SQL is independent of the server
and can drift. Keep the differential tests and rerun the pilot on every server change.

`readonly-pilot-results.json` is written after successful checks. Each row records
the selected plan, result sizes and paired median times. The first comparison warms
both sides. Measured repetitions alternate the execution order. Every repetition checks
the complete ordered lists of classes and branches. File digests detect source changes.
The supplied authority and acronym describe the selected input. This tool cannot
establish that the operator selected the correct catalog entry.

Compare candidate and baseline SQLite file sizes as alternatives. The candidate already
includes trigrams. Report their difference separately from the ratio to snapshot bytes.
A fallback scan is a cost of the strategy. Synthetic test frequencies do not estimate
the share of real short searches. Before adopting an index, measure that share and
evaluate the latency, storage and rebuild costs over the releases that would need it.
No production lookup reads these files.

## Frequently typed queries

```bash
./run.sh prefixes "$CEDAR_HOME/cedar-term" "$new_output_directory" 5
```

Use a stable store with the usual catalog, search index and release files. The command
opens both databases read-only and creates a new output directory. It checks their file
identity, size, timestamp and journal status between queries. Do not run a refresh, a
ranking update or a snapshot replacement during a trial. Keep the results private.

This variant of precomputed group heads limits the build to the ten literal inputs
in `PrefixReplay`. It streams one page at a time through the server's ranked search
implementation. SQLite stores the first 25 ordered label groups separately for classes
and branches, including every member of each selected group. A query for ten groups
reads ten complete groups. It never fetches ten individual terms and then folds them.
The projection retains source, release, import and match evidence. The first-page
preview has no counts, hierarchy, full definitions, source actions or paging links.

Only a corpus-wide class and branch request for a listed string, with no language,
history, alternate ordering or offset and a page size of 10 or 25, can use the preview.
A longer prefix, another source scope or a pin must use full search. A stored empty page
is distinct from a miss. The trial can read only the index it built in this process.
It has no serving interface or reusable cross-generation cache.

`results.json` reports build time and bytes, group and member counts, and paired
median times after warm-up. Every read must equal a fresh projection of full search
at the requested page size, including member order. This tests known-query latency
and storage only. It cannot estimate the share of real traffic covered, the cost of
refresh under load, or time to visible suggestions. Full search does more work.

## Ordering concepts across the Terms tab

Run `./run.sh concepts STORE ALLOWLIST CORPUS NEW_DIRECTORY` with the same shaded server
JAR as the baseline. Use a quiescent local store containing the catalog, index and served
snapshots. Supply one allowed acronym per line and a JSONL file with unique string `id`
and nonempty `query` per row. Keep outputs outside Git. Only the query is passed to the
ranker. Record the checkout and JAR identity alongside the run.

The control is the unmodified version-aware search service with ranking enabled, Terms
only, no vocabulary filter, and the first 100 distinct labels. Each competing model sees
exactly these groups in the same order, including all members. An omitted group cannot
be recovered by this experiment. The output describes display order, never a preferred
ontology within the group or an answer recommendation. Exact identifier groups come
first, then exact active preferred labels, other active groups, and retired-only groups.
A group with live and retired sources remains active. Retired sources supply no bonuses.

The cost starts at four times the one-based baseline position. Lower costs win inside
each tier. Equal costs retain baseline order. Each variant adds one hypothesis.

* **lexical** finds the query as consecutive whole words in the preferred label. Add one
  per extra word up to six, subtract five for a suffix match and four for an exact captured
  alias. An exact alternative label can therefore compete with a declared exact synonym.
  Hidden labels are excluded from the bonus. The extra lookup of typed names is offline only.
* **qualifiers** adds twenty for an unrequested category word such as *pathway* or
  *terminology* in such a label. The penalty applies once. It is an English lexical
  heuristic. A query explicitly containing *pathway* incurs no penalty for that word.
* **support** additionally subtracts up to four for extra defining sources. Count distinct
  defining acronyms and cap by distinct defining IRIs. Repeated imports and unknown
  ownership contribute nothing. This is a proxy for agreement, since separate publishers
  may share upstream material. Historical clicks supply no evidence here.

Each variant produces a JSONL comparison (`id`, `query`, `baseline`, `candidate`) and a
`-trace.jsonl` file showing each group's original position, member count, evidence, costs,
and resulting order. Only accept a completed run with a manifest. The manifest binds the
corpus and scope hashes to the serving context, including source releases and ranking
signals. The replay checks for changes to those inputs before writing results.
It neither activates a ranking policy nor writes to the terminology store.

**guarded** is a separate, conservative alternative. Leave the baseline untouched unless
a label ending in the query has an exact alias, support from at least two defining
sources, and no unrequested qualifier. Move that label ahead of at most five immediately
preceding groups bearing extra qualifiers. It can cross neither a protected tier nor a
plain synonym. For example, *pH Meter* should not leapfrog *Metre* for *meter* merely
because the query is a suffix.

### Reuse captured label groups

For changes that only reorder existing groups, run
`./run.sh concepts --rescore CAPTURE CORPUS NEW_DIRECTORY`. First check the
capture with `concepts/check_replay.py` and the original allowlist. The Java
command requires a complete manifest and matching corpus, restores baseline
positions from the lexical trace, checks that the lexical control is reproducible,
and recomputes all variants without contacting the store. The new manifest
retains the original serving context and records the source trace hash. Check
the derived directory again and compare unchanged variants with the originals.
Keep both directories private. A hash recorded on reuse does not authenticate
the original evidence. Recapture after any retrieval, evidence, scope or index
change or when evaluating a different server build.

### Refined qualifier candidate

**refined** is an offline alternative to **qualifiers**. The same input groups,
tier protection, position cost and tie breaker apply. None of the variants changes
the running server, picker, grouping, or source order within a label.

* A suffix alone earns no bonus. The original suffix reward could promote a
  narrower subtype or a negated finding over the more general alias. When the
  exact live label is missing, a matching sequence of multiple tokens or a
  single word wrapped in single quotes earns five cost units of credit.
* Add 28 for letterless labels containing digits on queries with letters.
  Identifier hits remain protected. Add 20 for a matching phrase with an
  unrequested negation. These costs are bounded, so short lists can still
  contain a code. A label without letters can also be a useful scientific value.
* Add 20 for an unrequested category on a literal phrase match when the query has
  a live exact label or the group has an exact alias. This protects partial
  searches. Include trailing *service type* and simple plural category names.
  Exempt *assay*, which can be part of the name of a method. An explicit
  request for a category is respected.
* For a single word of at least four characters with a live exact first label
  backed by five defining sources, add 20 to an unsupported *has* relation
  unless requested. In the first ten groups, a simple plural or two-word
  phrase starting with the query can move over at most six adjacent weaker
  groups if it is an exact alias backed by three defining sources. Stop at
  unpenalized groups with two defining sources, except that the plural may
  cross a two-word compound containing the query. Original order resolves
  ties among similarly supported labels. Multiple imports of a single
  definition do not count as independent corroboration.

These thresholds are exploratory. Alias collisions, unrelated senses,
negation scope and language-specific inflections require separate review.
The test topics used to investigate regressions have become development
evidence. Reserve fresh topics and independent judgments for confirmation.

### Inspect the evidence behind a group

Run the normal concepts capture with an optional trailing `--evidence` to
record `evidence.jsonl` alongside the original traces. It binds each active
member's source, IRI, ownership flag, definition and up to three indexed
display parents to the one-based original group position. The first parent
is the nearest. Traversal stops at a cycle or retired intermediate node.
These are display paths, which may omit other parents and mix relation types.
A missing link is inconclusive. Store captures privately. The additional
lookups are for offline analysis only. Label-only rescoring does not copy
the member file.

From this directory, validate the manifest and summarize the evidence with
`python3 -B ../concepts/evidence_coverage.py CAPTURE CORPUS ALLOWLIST`.
Each cutoff counts active alternatives in the refined order, excluding the
winner and protected tiers. A path link requires a defining member's ancestor
IRI to match a defining IRI of the exact live winning label. The two-source
count requires at least two different source acronyms and at least two
different linked child IRIs. Neither test establishes independent curation,
a specific relation type or a user's intended meaning.

### Test semantic signals below the winner

Use the same corpus and the directory captured with `--evidence`. Supply a
judgment file in the concept corpus format with the same IDs and queries.
An empty preference list retains the query for movement counts. Keep all
outputs private. From this directory run

```sh
./run.sh semantic CAPTURE CORPUS NEW_REPLAY 24
python3 -B ../concepts/semantic_evaluation.py NEW_REPLAY CORPUS JUDGMENTS NEW_SUMMARY
```

The replay rebuilds the REFINED order and checks it against the saved trace.
Only an active exact label in first place can anchor a change. The offline
candidate scores the first 16 groups and can promote a group by up to six
places, preserving the winner, identifier, exact and obsolete tiers. It
compares individual defining members, excludes query stems from definition
overlap and uses at most two display parent steps. A shared IRI is direct
evidence. Other promotions require multiple defining sources and distinct
IRIs for the anchor. Definition overlap measures shared words and can
reward boilerplate. Paths can reward a narrow subtype over a synonym.

Read `summary.json` by split and category. EMPTY must reproduce REFINED.
IDENTITY retains IRIs alone. HIERARCHY withholds definitions under the
combined rule, which requires text to promote a path match. PATHS_ONLY
separately allows a promotion with linked children from multiple defining
sources and distinct child IRIs. DEFINITIONS withholds paths. FULL uses
all signals. SHUFFLED permutes paths and definitions together within
each query among nonwinning defining members with the same availability,
preserving identities, ownership and the winner. Small strata may stay
unchanged. The example requests 24 additional seeds, giving 25 controls
in `controls.json` including SHUFFLED.

`changes.jsonl` lists changed FULL cases, the first ten labels on each side,
decisions keyed by original group position and flips of comparable pairs.
`scoring.jsonl` contains every case for the below-first sensitivity report.
Count changed top fives separately from corrected and broken preferences.
Only observed pairs below the winner are scored. Use independent judgments
on fresh topics before drawing conclusions about relevance.

### Compare field and template context on frozen results

From this directory, use a private CEDAR snapshot, the same query corpus
and the matching concepts capture made with `--evidence`. All output
directories must be new. Keep snapshots, inputs, targets, outputs and
review materials on the local machine. Only publish aggregate findings.

```sh
umask 077
python3 -B ../concepts/evidence_coverage.py CAPTURE CORPUS ALLOWLIST
python3 -B ../concepts/context_harvest.py SNAPSHOT.tar.zst CAPTURE HARVEST
python3 -B ../concepts/context_cases.py CAPTURE HARVEST CASES --within-query --repeats 25
./run.sh context CAPTURE CASES REPLAY FULL
python3 -B ../concepts/context_evaluation.py CASES REPLAY SCORES
```

For a broad capture containing the corresponding labels, add
`--scenarios ../concepts/fixtures/context_scenarios.jsonl` to context_cases.
The file pairs opposite intents chosen after inspecting the baseline.
Use it to diagnose behavior, never as a general relevance estimate.
All queries also receive two fixed stress contexts for movement counts.

The harvest matches active returned IRIs to explicit class targets in
templates and to recorded answers in open branch or ontology fields.
It excludes defaults, explicit lists, value sets and actions from the
recorded cohort. It uses the template ID and nested schema path to join
answers, then collapses repeated field and template text within each
cohort and query. The matching IRIs may come from different members of a
single group. This estimates rediscovery of familiar groups conditional on
retrieval. Search sessions, permitted membership and the meaning intended
by the original author are unknown. Versions and source restrictions are
not replayed. Do not interpret this test as a CEE recommendation benchmark.

The Java replay receives normalized field labels, names and descriptions
and template names and descriptions. It has no target file input. Short
acronyms can lose case in normalization. The scorer preserves the winner
and protected tiers, moving eligible groups within the first 21 results
by up to six positions. It weights informative field words more strongly
than template words and discounts terms common across the candidate pool.
It pools text from defining members within each group, which can blend
senses. One indirect template word alone cannot trigger a promotion.
The optional mode is FULL by default. EMPTY uses only group labels,
HIERARCHY adds parent labels, DEFINITIONS adds definition text instead.

Read `summary.json` by cohort and mode. The historical hit at k means at
least one group containing a known target in the first k results. Count
both entries and exits. The no_echo subset excludes cases containing a
complete target label in either input. Contrast subsets require distinct
target sets for the same query and cohort. The query_delta5 interval
resamples queries with equal weight, keeping all their cases together.
Within-query controls shuffle whole field/template pairs within each
query and cohort. Singleton contexts cannot move and repeated target
sets may be uninformative. Omitting `--within-query` shuffles across
queries within each cohort. Compare observed results to both the original
ranking and the shuffle distribution. Inspect individual moves in
`changes.jsonl`. Its zero-based index points to the context within the
matching inputs row. Rank numbers in results are one-based REFINED ranks.

### Do nearby fields help beyond field and template context?

Use the same frozen capture, snapshot, context cases and saved FULL replay
as above. From this directory run the following with private output paths.

```sh
umask 077
python3 -B ../concepts/neighbor_cases.py SNAPSHOT.tar.zst CASES SIBLINGS --match-counts
./run.sh context CAPTURE SIBLINGS NEW_REPLAY REPEATED
python3 -B ../concepts/neighbor_evaluation.py SIBLINGS REPLAY NEW_REPLAY NEW_SCORES
python3 -B ../concepts/neighbor_coverage.py SNAPSHOT.tar.zst CAPTURE SIBLINGS REPLAY --replay NEW_REPLAY
```

The extractor reads schema metadata for fields under the same parent.
It excludes the target and recognizable copies by name or lineage.
Each distinct sibling name votes once per source across its classes,
branches and ontologies. A repeated source has at least two such votes.
For cases with identical target field text and template text the extractor
keeps shared names and minimum source counts across matching copies.
It does not infer what had already been populated or selected at search time.
Neither sibling answer text nor the target's own ontology selections enter
the ranker. The optional coverage audit separately reads historical IRIs.
Use its replay option only with REPEATED.

Run separate replays and scoring directories for each policy.

| Policy | Candidate order |
|---|---|
| NEIGHBORS | Bounded adjustments for sibling text and defining source affinity after the existing context boosts |
| REPEATED | Move the first four eligible groups defined by a repeated source into the earliest eligible slots |
| REPEATED_WITH_NAMES | Apply sibling text adjustments before REPEATED |
| REPEATED_ONE, REPEATED_TWO, REPEATED_THREE | Move at most one, two or three such groups |
| REPEATED_NEAR | Restrict the search for such groups to the first 20 |
| ANY_SOURCE | Allow a single sibling to nominate a source |

Deep policies inspect the returned groups, up to 100. They preserve the
winner, identifier, exact, obsolete and qualifier-penalized slots, and
relative order within the promoted and remaining eligible groups.
A direct context boost can be displaced. Cost decisions describe the order
before the source partition. The order array records final REFINED ranks.
This experiment neither filters candidate membership nor chooses a member
within a grouped label.

In the summary, names and sources isolate each signal. Selected is the
requested policy. All scores are incremental to the saved FULL replay.
The evaluator checks the baseline in every case and requires a permutation
preserving first place. The two hypothetical stress settings have repeated
sources and contribute only movement counts. The earlier opposite-intent
scenarios lack siblings and test fallback. For historical cases, controls
shuffle entire sibling profiles within query and provenance while retaining
the original field and template. With --match-counts they also preserve
the number of distinct repeated sources. The different_repeated_sources
slice has another source set to compare at that count. If none exists,
that shuffle cannot test whether the particular repeated source helped.
Omit --match-counts for the broader control. Inspect entries, exits, deep
promotions, full-label echoes and source concentration before interpreting
a change in hit rate. No result here is a live search acceptance test.

### Which ontology should lead when a label expands?

The source replay keeps label groups fixed and changes the order of rows
inside a group. The baseline is the server order that the Terms picker
retains when folding rows by label. Use private directories and a read-only
snapshot. The capture includes source acronyms, IRIs, match types, import
flags, obsolete status and served version IDs in response order.

```sh
umask 077
./run.sh concepts STORE ALLOWLIST CORPUS CAPTURE --members
python3 -B ../concepts/source_cases.py harvest SNAPSHOT.tar.zst CAPTURE HISTORY
python3 -B ../concepts/source_cases.py prepare CAPTURE HISTORY SIBLINGS SOURCE_CASES
./run.sh sources CAPTURE SOURCE_CASES SOURCE_REPLAY FOCUSED_NEAR
python3 -B ../concepts/source_evaluation.py CAPTURE SOURCE_CASES SOURCE_REPLAY SCORES
```

Build SIBLINGS as above with --match-counts and captures with identical
active evidence and refined traces. Keep the two standard stress settings
in their original order. The Java replay reads ranking inputs only. The
separate scorer joins targets and checks baseline membership and source
order. Use fresh output directories for each replay. The final argument
selects which policy gets shuffle controls and the two stress settings.
Every historical trial also evaluates all the other policies.

| Policy | Information used inside the group |
|---|---|
| FIELD | Field and template words matched to definitions and parent labels |
| NAMES | Sibling names alone |
| SOURCES | Bounded score adjustment from sibling source votes |
| FULL | Text and votes together |
| SINGLE | Unique leading source in the active defining prefix, one vote sufficient |
| REPEAT | As above, at least two votes required |
| NEAR | REPEAT restricted to the first five original rows |
| FOCUSED | One vote suffices when there are at most two sibling votes in total, otherwise require two |
| FOCUSED_NEAR | FOCUSED restricted to the first five original rows |

The direct promotion policies move just the first row of the winning
source. They preserve relative order within each ontology. The replay
abstains on identifiers, mixed match types and missing releases. Imported,
unknown and obsolete rows keep their positions. It never changes the IRI,
release, membership, paging, browser selection or a live service.

Use authored as the primary cohort. A saved class requires its source and
IRI together, plus the version if pinned. Recorded is a secondary proxy
restricted to an IRI offered by just one active source in a multi-source
group. Count missing or ambiguous cases separately. Results distinguish
first distinct ontology, first exact row, top three distinct ontologies,
reciprocal rank, and changes weighted by query or distinct target.
Repeated template choices are not independent search sessions.
Order and target indices are zero-based. Ranks in changes.jsonl start at one.

Default controls inherit sibling swaps within query, cohort and repeated
source count. For a separate comparison add --cross-template to prepare
and replay in a fresh directory. This draws other normalized template
texts within cohort, total source votes and repeated source count. It
allows different queries and retains the original profile if no donor is
available. Both controls keep the target field, template and candidate
list fixed. Neither establishes real author intent or guards against
shared conventions across related templates.

### Test source choices on independent template families

Freeze FOCUSED_NEAR before opening a new evaluation cohort. Use the same snapshot,
allowlist and serving context as the earlier study. CAPTURE, HISTORY, SOURCE_CASES
and SOURCE_REPLAY are the existing directories above. Keep all inputs and generated
files in a private directory. They may contain schema text, saved choices and identifiers.

```bash
set -e
umask 077
python3 -B ../concepts/family_cases.py harvest SNAPSHOT.tar.zst HISTORY PLAN
./run.sh concepts STORE ALLOWLIST PLAN/queries.jsonl EXACT --members
python3 -B ../concepts/family_cases.py prepare PLAN EXACT CAPTURE TRIALS
./run.sh sources EXACT TRIALS RANKED FOCUSED_NEAR
python3 -B ../concepts/family_evaluation.py PLAN EXACT TRIALS RANKED held-out.json
python3 -B ../concepts/family_evaluation.py PLAN CAPTURE SOURCE_CASES SOURCE_REPLAY previous.json --historical
```

The plan connects templates transitively by lineage, embedded field and element
lineage, normalized template name or identical normalized field paths. It excludes
every family containing a template in the earlier harvest, including recorded
matches. The creator check additionally excludes families with missing creator
metadata or a creator in the excluded families. These are proxies for independence.
Similar projects can still cross families, and shared fields can join unrelated projects.

Replay saved class preferred labels of 2–150 characters containing a letter.
Each family, label, source, IRI and pin combination contributes once. Across
copies only common sibling votes survive. Eligibility requires an exact label
after case and whitespace normalization and an active source and IRI pair in
a group with competing sources. Inspect TRIALS/manifest.json for exclusions.
The two counts of IRIs found under another label are subsets of the exclusions.

Compare server order with the frozen rule, then compare the rule with sibling
votes from other families on the identical search and label. The rule uses only
votes and the fixed group, so each donor prediction on that group is reusable.
Each eligible donor family contributes one deterministic profile. Unsupported
rows stay outside the donor comparison. The same-count subset matches total
votes and number of repeated sources. The expanded comparison adds eligible
development donors. The broader control pools held-out donors across queries
with matching counts. A benefit there may reflect shared subject matter.

Inspect disagreements where different families actually saved different sources
for the same label. The popularity comparison counts each other family once,
splitting its vote among its saved sources. It falls back to server order on ties
or missing evidence. This is a retrospective benchmark. The switched subset is
defined by popularity missing the target, so also compare against server order.
Intervals resample recipient families with predictions and donor pools held fixed.
They do not estimate uncertainty from the choice of donors or shared projects.
Treat the largest-gain-source exclusion as exploratory. Saved templates cannot
establish the words typed or which neighbors existed at selection time.

### Replay historical source preferences

Use the independent family PLAN and EXACT capture above. BROAD is the original
broad search capture with --members. Keep all generated files private. The
following commands run from tools/ranking/experiments. Use new output paths.

```bash
set -e
umask 077
python3 -B ../concepts/preference_cases.py EXACT FIXED --plan PLAN
./run.sh preferences FIXED RANKED_HISTORY
python3 -B ../concepts/preference_evaluation.py FIXED RANKED_HISTORY SCORED_HISTORY
```

The fitting file contains the earlier development families' explicit class
choices. The evaluation uses all other eligible families. Only an active
source and IRI pair surviving in the current label group can vote. A pinned
choice must also match the release. A family has one vote per normalized
preferred label, divided equally across distinct eligible sources. A label
can represent several concepts. Do not use a target identifier to choose
which historical votes count. The Java ranker never opens targets.jsonl.

The single policy promotes the first row of a unique winner within the
first five active defining rows at the head of the group. Confirmed requires
two supporting families. Deep removes the five-row limit. Imports, unknowns
and obsolete rows block promotion across them. Identifier lookups, missing
releases and mixed match types keep server order. Combined uses single and
falls back to the existing FOCUSED_NEAR sibling rule on a tie, missing
evidence or blocked promotion. Already-first winners stay first.

Run the five-fold sensitivity analysis with and without creator isolation.

```bash
python3 -B ../concepts/preference_cases.py EXACT FOLDS --plan PLAN --folds
python3 -B ../concepts/preference_cases.py EXACT ISOLATED --plan PLAN --folds --isolate-creators SNAPSHOT.tar.zst
for split in FOLDS ISOLATED; do
  ./run.sh preferences "$split" "$split-replay" --folds
  python3 -B ../concepts/preference_evaluation.py "$split" "$split-replay" "$split-scores" --folds
done
```

A deterministic hash of the family ID assigns each family to one test fold.
The optional creator check removes entire training families sharing any known
creator with a test family or lacking creator metadata. Test cases stay fixed.
This also reduces training coverage. The combined five-fold score includes
development data in its test rotation. Treat it as a sensitivity analysis.
Bootstrap intervals resample families or labels separately, conditional on
the fitted predictions. They do not refit the model.

To replay a later snapshot against earlier history, capture the later preferred
labels and use EARLIER and LATER in chronological order. The earlier archive
alone determines training votes. Transitive links over both archives exclude
related test templates. NEW captures the label groups from the later snapshot.
The broad workload checks movement only.

```bash
python3 -B ../concepts/preference_cases.py NEW DATED --snapshots EARLIER LATER
python3 -B ../concepts/preference_cases.py BROAD STRESS --plan PLAN --broad
for split in DATED STRESS; do
  ./run.sh preferences "$split" "$split-replay"
  python3 -B ../concepts/preference_evaluation.py "$split" "$split-replay" "$split-scores"
done
```

Read the reasons and coverage before interpreting scores. The count of
leader_correct measures the raw historical leader before the promotion
limit. Counts under leader include fallback to server order for blocked
moves. The previous_coverage calculation reconstructs the retrospective
leave-one-family-out comparison after scoring, solely for comparison. It
uses target-family peers unavailable to the frozen model. Source rank and
exact row rank start at one. Divide the reciprocal rank sums by cases for
mean reciprocal rank. Interpret all results as agreement with saved choices.

### Test richer history and confidence within a label

Use a frozen preference plan and the matching preference replay from above.
The capture must include definition evidence. STORE is the same local store
used for the capture. Keep all output directories private. Run from this
directory, adding `--folds` to all three commands for a five-fold plan.

```bash
python3 -B ../concepts/preference_signals.py STORE CAPTURE PLAN SIGNALS
./run.sh confidence PLAN SIGNALS PREDICTIONS
python3 -B ../concepts/confidence_evaluation.py PLAN PREVIOUS_REPLAY SIGNALS PREDICTIONS REPORT
```

The extractor checks the catalog and search-index headers, ranking revision,
candidate versions and definition evidence. It reads local SQLite snapshots
in read-only mode and reconstructs the term comparator's numeric component
from the ontology prior and definition bonus, rounded to thousandths.
A score can exceed one. It does not express a probability. Do not use this
replay for branch searches. The replay reads training, candidates and aligned
signals. Only the scorer joins authored choices to predictions.

The index tries the exact family vote first. Only missing evidence permits
a fallback, in order of unchanged source and IRI, explicit one-hop equivalence,
then a unique active owner of a full curated alias for a missing or obsolete
historical identifier. Matching stays within the saved source and respects
version pins. The mapping reader accepts SKOS exact match, OWL same-as and
equivalent class edges between named concepts present in a snapshot. It
ignores related and broader concepts. Alias evidence uses English or untagged
exact synonyms, alternative labels and NCIT synonyms, excluding short labels
under three characters. A tie or blocked leader ends the history lookup.

Confidence combines family support, votes from sibling fields and the relative
score gap to the first source. Disagreeing leaders retain server order.
Direct history alone needs majority support from at least two families.
Mappings and aliases alone require at least three and a small gap. A single
sibling vote can count in a neighborhood of at most two votes. Relative gaps
of 12.5%, 50% and 75% are experimental thresholds. The ranker may promote
one row from the first five consecutive active defining rows, respecting
source order and retired, imported, identifier, release and match boundaries.

Read `summary.json` with `cases.jsonl`. The previous combined rule gives
history priority and uses siblings as fallback. Compare the following variants.

| Key | Ordering policy |
|---|---|
| rich | Extended history only |
| rich_combined | Extended history with the prior sibling fallback |
| full | Confidence with all available evidence |
| plain | Confidence with exact history only |
| position | Omit scores and use candidate position to estimate the gap |
| flat | Set all scores equal to remove the gap test |
| moderate | Apply only MEDIUM or HIGH decisions from full |

Confidence levels describe evidence strength and include unchanged orders.
Use gains and losses to distinguish their effects. Intervals resample families
or labels with predictions held fixed. For a broad plan without judgments,
inspect unprofiled_moves and unprofiled_queries only. Empty sibling profiles
use an empty vote list. Never infer accuracy from movement.
