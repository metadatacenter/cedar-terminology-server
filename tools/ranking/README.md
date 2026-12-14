# Offline CETP ranking validation

The [decision protocol](VALIDATION.md) separates reconstructed choices from independent
judgments. Run from the terminology server repository in a CEDAR checkout. Use Java 17,
Python 3.11+ with the snapshot reader's dependencies, zstd, Node and the sibling picker's
installed dependencies. Keep the archive, manifests, all case files and outputs in a private
directory outside Git. The Java bridge opens SQLite files read-only. It does not contact a
deployment or emit picker events.

## Freeze the selection

Create a private directory `W`, set `ARCHIVE` to a specific snapshot tar.zst, and put a
consistent offline store including snapshots under `$W/base`. Use a stable filesystem snapshot
or quiesce writers. Preserve relative snapshot paths. Never run backfill against a symlink
or hard link to live files. Keep an independent copy at `$W/repair`. Put a copy of the exact
shaded server jar at `$W/server.jar`. Record hashes, repository heads, dirty state, signal
periods, prior computation date, formula and JVM overrides. The bridge uses default ranking
weights and every local source unless passed `--allowlist FILE` with one acronym per line.
Compare a real response with that scope before interpreting a deployment result.

```bash
set -eo pipefail
umask 077
T=tools/ranking
python3 -B "$T/test_ranking_tools.py"
python3 -B "$T/audit_store.py" "$W/base" > "$W/audit.jsonl"
python3 -B "$T/definition_coverage.py" "$W/base" < "$W/audit.jsonl" > "$W/checked.jsonl"
python3 -B "$T/ownership.py" "$W/base" < "$W/checked.jsonl" > "$W/owners.jsonl"
python3 -B "$T/historical.py" "$W/base" "$ARCHIVE" "$W"
python3 -B "$T/probes.py" "$W/base" > "$W/probes.jsonl"
python3 -B "$T/review.py" > "$W/review-requests.jsonl"
../cedar-embeddable-term-picker/node_modules/.bin/esbuild "$T/fold.mjs" \
  --bundle --platform=node --format=esm --outfile="$W/fold.mjs"
shasum -a 256 "$W/base/"*.sqlite "$ARCHIVE" "$W/server.jar" "$W/fold.mjs" \
  "$W/"*requests.jsonl "$W/probes.jsonl" "$W/tasks.json" "$T/"*.{java,py,mjs,json} > "$W/frozen.sha256"
```

The first audit compares each current release with the index and the display definition
selected by language, property and text. Raw byte markers only prioritize review. The second
pass looks for direct RDF/XML literals on exact live IRIs in CEDAR-used zero-coverage sources
and compares coverage with the nearest earlier dated snapshot. No matching literal can also
mean another syntax, predicate, relative identifier or indirect annotation. Inspect those
cases manually. The ownership inventory counts unique registered prefix claims, conflicts and
unknowns. It adds reviewed [SIO](https://bioregistry.io/registry/sio) and
[PSI-MOD](https://bioregistry.io/registry/mod) aliases for diagnosis. The
[OBO ID policy](https://obofoundry.org/id-policy) supports checking a vocabulary-specific
prefix. A shared host alone provides no evidence. Confirm with the publisher before changing
catalog assignments. Mirror aliases do not make versions interchangeable.

## Repair privately and replay

Build `CP` as in the [terminology runbook](../../../cedar-development/ops/TERMINOLOGY-RUNBOOK.md).
Keep the compiled classes fixed until all maintenance jobs exit. To isolate data effects
use the same extractor, scoring implementation, month and saved external signals. Run the
backfill twice, force reindex even though IDs stay the same and inspect the logs. The second
pass should report two already done. Never promote a partially refreshed candidate.

```bash
R="$W/repair"
for pass in 1 2; do
  java -Xmx10g -cp "$CP" org.metadatacenter.terms.ingest.IngestJob "$R/catalog.sqlite" \
    "$R/snapshots" --backfill-definitions-from-raw --current-only NCIT UBERON
done
java -Xmx10g -cp "$CP" org.metadatacenter.terms.ingest.SearchIndexJob \
  "$R/catalog.sqlite" "$R/search-index.sqlite" --acronyms NCIT,UBERON --force
java -Xmx5g -cp "$CP" org.metadatacenter.terms.ingest.ranking.RefreshRankingSignalsJob \
  --catalog "$R/catalog.sqlite" --index "$R/search-index.sqlite" --snapshot-stats --compute-priors
python3 -B "$T/verify_candidate.py" "$W/base" "$R"
java -cp "$CP" "$T/PriorVariants.java" "$W/base" "$R" > "$W/variants.json"

ranking_replay() {
  local store=$1 input=$2 output=$3
  shift 3
  java -Xmx4g -cp "$W/server.jar" "$T/SearchReplay.java" "$W/$store" "$@" \
    < "$W/$input.jsonl" | node "$W/fold.mjs" > "$W/$output.jsonl"
}
ranking_replay base probes before
ranking_replay repair probes changed
ranking_replay base probes after
python3 -B "$T/probes.py" "$W/base" "$W/before.jsonl" "$W/after.jsonl"
python3 -B "$T/probes.py" "$R" "$W/changed.jsonl"
ranking_replay base requests reference
ranking_replay base requests legacy --legacy
ranking_replay repair requests candidate
python3 -B "$T/benchmark.py" "$W" > "$W/scores.json"
ranking_replay base requests served-base --allowlist "$W/allowed.txt"
ranking_replay repair requests served-repair --allowlist "$W/allowed.txt"
python3 -B "$T/scope.py" "$W" > "$W/scoped.json"
shasum -a 256 -c "$W/frozen.sha256"
```

The historical extract deduplicates source and IRI by panel. It reconstructs ASCII preferred
labels for resolvable live targets, excluding leaves on Branches. It preserves exclusions in
`tasks.json`. Primary scores are one vote per eligible target. `fold.mjs` imports the picker's
actual search key and mirrors its insertion-ordered groups. It does not render the browser.
The Java lists determine row, label, release and distinct-source positions. The SQL simulator
assumes exact preferred matches. Inspect `discrepancies` before using any simulated variant.
`details.json` keeps per-target ranks. A zero rank is a miss. A group query with many sources
gets one bootstrap cluster. Percentile intervals use 2,000 paired resamples.

Alphabetical disables all fold rules. Equal and visits-only replace the prior while retaining
other rules. Visits use the saved rounded component and neutral 0.5 for missing data.
Constant coverage gives every ontology 50% and keeps the live fraction. Neutral zero applies
50% to zero coverage only. Removing the definition bonus retains the definition tie-break.
For distinct-source voting, compare only collapsed label order with legacy. The legacy switch
also changes expanded order. NCIT and UBERON variants replace definition counts and flags
one source at a time and recompute catalog-wide smoothing. An optional independent `chmo` store
built by the same steps with CHMO only supplies a separate sensitivity check. The script fails
on prior drift. Use frozen binaries if later extractor or prefix rules differ.

## Blind review and split checks

```bash
ranking_replay base review-requests review-base
ranking_replay repair review-requests review-candidate
python3 -B "$T/review.py" "$W" "$W/review-base.jsonl" "$W/review-candidate.jsonl"
# After both reviewers have independently completed all sample tasks
python3 -B "$T/agreement.py" "$W/reader1.jsonl" "$W/reader2.jsonl"
```

Keep originals and completed copies separate. Generating packets again replaces the original
files. The candidate pool takes the first five rows of each of five folds in both runs, or
five sources for discovery and narrowing. It is incomplete by construction. Reviewers can
add acceptable answers. The 509 prompts vary surface, not just topic, and share 127 input
strings. Review the field wording before release. Agreement rejects incomplete pairs and
reports case IDs for adjudication. `utility` takes ranked candidate keys and a map of
adjudicated grades. It refuses unseen answers.

For verified lineage data run `independence.py FILE CUTOFF PROJECT...` with a JSON array of
records having `id`, `project`, `family`, `duplicateGroup`, `elements` and an offset-aware `at`.
Link revisions and copies in the family, provide reviewed close-duplicate groups and stable
element identifiers. Include `split` to check a proposed partition. Connected projects move
together. Only later records in reserved components enter test. Only earlier records in other
components enter training. Record the output hash and assignments before tuning. For proposed
features call `evidence` with observation provenance (`case`, `at`, `field`, `iri`). Missing project
metadata or unreviewed duplicate groups preclude a final holdout claim. An archive fetch date
is not the historical selection time.


For a repeatability and latency check, stop competing benchmarks and repeat both served runs
as `repeat-base` and `repeat-repair` with the same queries and flags. Run
`python3 -B "$T/repeat.py" "$W"`. It checks complete ordered groups including releases and
branch paths, drops the first five timings from each run, and reports the paired request counts.
These are embedded service timings, excluding HTTP, JSON output and the browser.

## Review a release candidate

Run the same scoped Java and picker replays against each private copy. Keep the original
binary for the baseline. For attribution, build the intermediate copy with all candidate
repairs and recomputed priors before collecting publisher status. Use a fresh copy of
that intermediate store for the final status refresh and recomputation. Keep the saved
visit rows, dates, version selection, allowlist and requests fixed. Use different file stems.

```bash
python3 -B "$T/release_review.py" "$W" "$W/served-base.jsonl" \
  "$W/without-status.jsonl" "$W/candidate.jsonl" > "$W/release-review.json"
```

The comparison uses the retained multi-source tasks from scope.py. Each row represents a
historical choice within the matching label. First-place shares and the sum of their squares
(first_hhi) are conditional on the fold being present. A missing fold contributes zero to
top-three success and distinct source count. The macro rate gives each historically chosen
source equal weight. Inspect every lost top-three choice with its original source, version
and identifier. Try narrowing to that source and check that it still returns the exact target.
A historical choice is a retrieval check. Only independent judgments can establish relevance.
Keep the output private.

Generate unpinned and explicitly pinned checks for every displaced term and branch.
Run against the same candidate binary, store and allowlist used to produce the final column.

```bash
python3 -B "$T/narrowing.py" "$W/release-review.json" > "$W/narrow-requests.jsonl"
java -Xmx4g -cp "$W/candidate.jar" "$T/SearchReplay.java" "$W/candidate" \
  --allowlist "$W/allowed.txt" < "$W/narrow-requests.jsonl" | node "$W/fold.mjs" > "$W/narrowed.jsonl"
python3 -B "$T/narrowing.py" "$W/release-review.json" "$W/narrowed.jsonl"
```

The check fails on an incomplete sequence, a source or release leak or a missing historical
identifier. It reports the exact position after narrowing, since a single source can offer
several rows with identical labels. Inspect any positions below first. A successful scoped
check leaves the loss in the unscoped comparison.

## Specialist review and source concentration

Use the same private archive that produced the historical tasks. The following commands
use the candidate store and the paired release report described above.

```bash
python3 -B "$T/specialists.py" "$W" "$W/candidate.jsonl" "$ARCHIVE" > "$W/specialists.json"
python3 -B "$T/displaced.py" "$W/candidate" "$W/release-review.json" "$W/candidate.jsonl" \
  "$W/fields.json" "$W/displaced"
```

The first tool reorders existing rows offline. It promotes the first matching peer source
from the first three or five rows, preserving the other rows and their version identities.
The peer source must be unique across the other choices of the same kind in the same field
and consistent across occurrences. Copies of the target IRI never vote. The preceding mode
uses earlier array positions only. The all-peers mode can see later choices and is an
optimistic comparison. Saved order cannot establish entry time. Treat both as sensitivity
tests. They can cross existing ranking tiers, so check eligibility and actual session context
before considering a serving change.

For the second tool supply private, source-neutral prompts keyed by panel, then query,
then a list of field intents, e.g. `{"class":{"white":["Record the color of an object."]}}`.
Include every query in the losses and use a new output directory. Keep analysis.json private.
It compares the current top three with the displaced choice at the selected versions.
Count common descendant IRIs separately from normalized labels. Neither establishes
interchangeable constraints. Send only the independently shuffled reader files to reviewers
when authorized. Use agreement.py after both reviews. The pool covers these alternatives
only, so expand it before using the grades to score new rankings.

## Check apparent definition gaps in other serializations

Use `literal_audit.py` for an independent, read-only check of the current original named by
each release hash. Install `pyoxigraph==0.5.14` in a private Python environment for this
optional audit. It is separate from Java ingestion. Pass acronyms selected from audit_store.

```bash
python3 -B "$T/literal_audit.py" "$W/candidate" BIRNLEX DINTO PMA > "$W/literals.jsonl"
```

The output records live subjects matched and literal counts by predicate. It covers Turtle,
N-Triples, RDF/XML and named OWL/XML annotations. The XML fallback supplies leads when an
RDF/XML parser rejects a document. A parse failure, missing raw file, ambiguous archive
or unmatched subject is inconclusive. Check the selected release and the subject behind
each predicate before including it. A property named Definition can contain alternate
labels, citation text or placeholders. Inspect a sample from the original, verify exact
concept joins, backfill twice on a copy, force reindexing of changed sources and check
the result with verify_candidate.py. Existing nonempty snapshots are skipped by backfill.
Filtering of repeated preferred labels and single dash or underscore sentinels applies
on new captures. It is not a purge of existing records.

GFF-M4M and M4M-CHAR assign different meanings to overlapping numbers under
`http://purl.org/m4m/`. A catalog containing only one source cannot establish ownership.
Test both source scopes and pins. Never join a definition or branch on that IRI alone.

A publisher's explicit stable release status is non-retired evidence. An empty status,
missing submission or unrecognized value stays unknown. Reconcile anomalies against the
source's latest submission before considering collector changes. Never use age, a 404,
a portal analytics count or an inactive mirror as a substitute for publisher status.

## Context, concept use and external annotations

Run these offline from this directory with Python 3.11 or newer, the sibling
`cedar-development` checkout and `zstd`. Use an access-controlled directory outside Git.
Both the harvest and the comparisons are private, including hashes of schema paths.
Set `WORK` to the frozen benchmark directory containing `tasks.json`, `groups.json`
and `allowed.txt`. Set `STORE` and `REPLAY` to the matching frozen store and
picker replay. Use dated snapshot filenames in chronological order. The earlier
archive supplies counts and the later archive supplies saved field contexts.

```sh
umask 077
mkdir -p "$OUT"
python3 usage_evidence.py "$EARLIER" "$REPLAY" --history > "$OUT/history.json"
python3 usage_evidence.py "$LATER" "$REPLAY" > "$OUT/contexts.json"
python3 annotation_evidence.py "$OUT" "$STORE" > "$OUT/annotations.json"
python3 signal_replay.py "$WORK" "$REPLAY" "$STORE" "$OUT/history.json" \
  "$OUT/contexts.json" "$OUT/annotations.json" > "$OUT/scores.json"
python3 telemetry_audit.py "$CEDAR_HOME/cedar-term/telemetry.sqlite" > "$OUT/telemetry.json"
python3 -B -m unittest discover
```

For the annotation pass, save these public JSON responses with the indicated names.
Use `Accept: application/json`. These endpoints need no input from a CEDAR artifact.
Treat the raw responses as restricted because they may include contact or sample metadata.

- [collections.json](https://api.cellxgene.cziscience.com/curation/v1/collections) covers public
  CELLxGENE collection and dataset metadata. Count one vote per DOI, falling back to collection
  ID. Require an exact live IRI and preferred-label agreement in the matching source.
  Split paired disease IDs and labels together. Keep field-level support separate in
  `by_context`. The replay tests pooled support only as a sensitivity check.
- [biosamples.json](https://www.ebi.ac.uk/biosamples/samples?size=100) uses only explicit
  identifiers from characteristics. A sample accession cannot establish study independence
  or distinguish submitted metadata from later [curation](https://www.ebi.ac.uk/biosamples/docs/guides/curation).
- [quickgo.json](https://www.ebi.ac.uk/QuickGO/services/annotation/search?limit=100) excludes
  negations and reports evidence codes separately. A GO annotation relates a gene product to
  a function, process or component. It does not measure an author's choice of vocabulary.

The last two are small coverage probes and receive no weight. Do not merge repositories
or extrapolate first pages to population counts. Preserve the response hashes and retrieval
date. Review source permissions, attribution and dataset overlap before any reuse or redistribution.
See the [CELLxGENE schema](https://github.com/chanzuckerberg/single-cell-curation/tree/main/schema),
[EMBL-EBI terms](https://www.ebi.ac.uk/about/terms-of-use/) and
[GO citation policy](https://geneontology.org/page/use-and-license).

### How to interpret the replay

- Each distinct target has one vote. Count an exact source, release and IRI within the
  intended label. Retain the original rows beyond five and preserve inaccessible, retired,
  obsolete, uncertain and different ownership or match tiers. The runner only accepts the
  frozen unscoped exact-label experiment. It does not exercise live search or pagination.
- `peer06` and `peer12` add 0.06 and 0.12 to the first matching source. `peer_top` moves
  that row to the front of its own verified tier. `third_only` protects positions one
  and two and only admits a move from fourth or fifth into third within the same tier.
  Use only earlier entries in the field,
  remove every copy of the target IRI and abstain unless the remaining sources agree across
  occurrences. `one_field` samples one saved context deterministically without requiring
  cross-template agreement. `third_one_field` applies the same check to the protected variant.
  `neighbor` uses the previous field in schema order. Saved order
  approximates edit history. `shuffled_top` tests the strong hint against 1,000 permutations
  preserving the marginal frequency of every hint, including missing ones.
- Count explicit choices by source and IRI. Separately count exact IRIs in instances whose
  schema allows branches or ontologies, excluding fixed lists, defaults, actions and
  unresolved fields. Collapse identical field-path sets and exclude the evaluated path
  family. These are structural proxies. Copies with renamed paths may remain, and independent
  projects can share a structure. Use reviewed project and lineage splits before tuning.
- Counts below two contribute zero. Otherwise the exploratory bonus is `0.12 n / (n + 3)`.
  Instance and external counts lack enclosing-source evidence, so only defining candidates
  receive these bonuses. Report Terms and Branches separately. `unseen_target` measures
  novelty against the earlier archive, without claiming independence of authors or projects.
  A gain on historical targets is insufficient for deployment.

### Telemetry readiness

`telemetry_audit.py` reads a SQLite file in read-only mode. It emits counts per surface,
checks rank bounds, reports missing session, formula and concept fields, and reproduces
monthly deduplication without emitting queries, sessions, source names or concept identifiers.
Check restricted counts after filtering or sorting alphabetically. Keep unrestricted results
separate from constrained traffic. A queued event can still be lost before persistence.

The selection API stores free text and potentially private IRIs. Restrict access to operators,
exclude bodies from logs and review retention and deletion with each host. A host can disable
reporting through the picker's `disableSelectionTelemetry` input. Test opt-out and endpoint
changes on the actual host before enabling collection. The current stream lacks the denominator
for position correction. Do not turn selection frequency into a ranking weight.

For a future consented experiment, record visible label rows, opened groups and visible child
rows separately. Join them only within a short-lived, host-specific presentation using an
opaque ID, displayed rank, scope, sort, formula and catalog revision. Keep query text and
template content out of the new stream. Separate a click from Apply, removal and a host-confirmed
save. Count cancellations, missing outcomes, dropped events and duplicates. Approve and test
expiry and deletion before collecting anything new. Estimate position bias only where actual
exposures provide variation. Report effective sample sizes and uncertainty per surface.

## Local shadow test of the third Terms result

Use an isolated built picker and the local terminology server. Keep all inputs and outputs in
a private directory. The test makes read-only searches against loopback port 9004, refuses
redirects and never requires a hosted service or credentials. Check the active store before
starting. Stop if the store changes during the sample.

```sh
umask 077
mkdir -p "$OUT"
python3 -B shadow_search.py "$WORK" "$OUT/live.jsonl"
python3 -B shadow_search.py "$WORK" "$OUT/pins.jsonl" --pins "$OUT/live.jsonl"
python3 -B shadow_cohort.py "$WORK" "$LATER" "$STORE" "$OUT/live.jsonl" "$OUT/pins.jsonl" > "$OUT/run.json"
node shadow_picker.mjs "$BROWSER_DIST" "$STORE" > "$OUT/browser.json"
```

`WORK` needs the benchmark files above and `preflight/candidate-results.jsonl`.
`LATER` is the snapshot containing those field choices. `STORE` is the live local store.
`BROWSER_DIST` points to the picker build directory containing `main.js`. The browser
test imports the sibling picker's Playwright installation and uses Chromium. The capture
commands require fresh output paths and limit each pass to 1,000 distinct requests.

The browser test delivers the untouched response to CETP before sending its copy to a
separate Python process. It uses the actual applied field state before each query and
blocks selection reports. The worker never returns data to CETP. It can suggest moving
the fourth or fifth hit into third within one verified tier. Scope, pins, mixed sources,
unknown releases, errors, different match types and non-Terms searches cause abstention.
The browser checks rendered source order and emitted choices, including scripted switches.

The larger replay compares saved field prefixes against freshly captured responses. Its
timings exclude browser rendering, serialization and network costs from the comparison.
Scope is restricted to first-page, unscoped, exact ASCII labels of three characters or more.
Treat saved ordering as a proxy for editing order. Keep exact historical release agreement
separate from source and IRI agreement under newer releases. Pinned requests are independent
retrieval checks. The test has no effect on other sessions and exits after the sample.

### Graduated same-field preference

The local cohort and browser commands above also test a graduated alternative.
It uses +0.06 after one prior concept and +0.12 after two or more distinct prior IRIs
from the same ontology. A duplicate never adds support. Empty, mixed or pinned history
receives no bonus. Only the first occurrence of that source in the first five is eligible.
The first two rows stay fixed. Promote a fourth or fifth row only when the boosted score
beats third after quantization within the verified tier. Preserve ties and ignore moves
that would only exchange fourth and fifth.

In the cohort JSON, compare `policies.targets` first. The same hash-selected earlier
history is used for every policy for a given target. `all` weights saved occurrences,
`distinct_prefixes` counts each target and ordered earlier history once, and `switches`
restricts the comparison to consistent histories followed by a different source.
`protected` is the earlier unconditional within-tier promotion. `repeat_only` requires
two distinct earlier concepts before that promotion. `smaller_first` tests +0.03 then
+0.12. `strong_repeat` tests +0.06 then full promotion. Only `graduated` is the primary
alternative. The browser records both shadow ranks for the same actual control selection.
Matched scripted switches test whether a loss is possible. They cannot estimate its frequency.

### Field names and semantic properties

Use the same frozen work directory, store and local captures as the graduated comparison.
Use two dated production archives in chronological order. Keep all outputs private and
outside the checkout. The harvested rows contain field text, mappings, saved choices
and hashed provenance. Only the original search labels go to the local service.

```sh
umask 077
python3 -B field_evidence.py "$EARLIER" > "$OUT/oct.jsonl"
python3 -B field_evidence.py "$LATER" > "$OUT/nov.jsonl"
python3 -B field_replay.py "$WORK" "$STORE" "$OUT/oct.jsonl" "$OUT/nov.jsonl" \
  "$OUT/live.jsonl" "$OUT/pins.jsonl" > "$OUT/final.json"
node shadow_picker.mjs "$BROWSER_DIST" "$STORE" --field > "$OUT/field-browser.json"
python3 -B -m unittest discover -v
```

Each occurrence uses its immediate containing schema's JSON-LD property mapping.
Normalize the schema name separately from the displayed label. Exclude earlier records
with overlapping known creators, lineage IDs, identical sets of controlled paths, or an
IRI in the query's exact matches or benchmark answers. A missing field creator prevents
a learned vote. Require two independent field creators and two-thirds support among
creators with one unambiguous source. These filters reduce copying bias but cannot
establish independence. Check `new_associations` before interpreting any gain as predictive.

- `targets` chooses one history per source and IRI by lowest prefix hash, retaining the
  first occurrence on ties. `distinct` collapses identical target, prefix, name and mapping.
  `all` counts repetitions. `switches` requires an unpinned, uniform previous source.
- `combined_policy` uses an unopposed learned name or external property vote for a
  +0.12 first-choice bonus or to suppress a conflicting graduated promotion. The
  `indexed` diagnostic uses a property's sole provider. The provider need not supply
  values. An external mapping can also resolve to a class. `class_ancestor` checks
  strict ancestry in the candidate's served snapshot, without inferring a declared range.
- The lexical diagnostics require a unique best overlap among the first five exact
  candidates, excluding query words. `definition_first`, `parent_first` and
  `ancestor_first` use +0.12 on empty history and the graduated policy thereafter.
  `field_*` tests full promotion independently, `veto_*` only suppresses conflicting
  graduated decisions, and `first_*` alone leaves all subsequent choices unchanged.
  Policy wins and losses compare with the untouched order. `vs_graduated` uses
  paired, query-clustered resampling on the primary targets.
- Browser mode supplies fixed example metadata only to a separate local worker.
  It exercises the full standalone preferences on identical histories with opposing
  final choices. The picker sees original responses and sends no selection reports.

### Prospective local picker study

Use the same local bundle, frozen cohort, November harvest and local search captures as
above. Keep the active catalog and index fixed. Use a private output directory outside
Git. Run from this directory with the picker's Playwright dependency installed.

```sh
umask 077
python3 -B switch_availability.py "$WORK" "$OUT/nov.jsonl" "$OUT/live.jsonl" "$STORE" > "$OUT/availability.json"
node prospective_picker.mjs "$BROWSER_DIST" "$STORE" > "$OUT/paired.json"
node prospective_picker.mjs "$BROWSER_DIST" "$STORE" --fresh > "$OUT/fresh.json"
python3 -B -m unittest discover -v
```

The first command reads local telemetry in read-only mode. Session pairs are consecutive
eligible term picks within a picker session, split on formula changes, other surfaces
or invalid events. A session alone provides no field boundary or accepted outcome.
The separate replay compares the previously consistent source with the saved choice's
exact label group in the current response. For missing sources, look for an active
exact preferred label or other exact name in the current search index. Neither the
saved order nor today's alternative set proves historical exposure or intent.

The two browser commands run scripted challenges. The default includes matched pairs,
removal, correction and cancellation. The second uses a fixed list of additional terms
and preferred sources. It skips a task when the source is absent. Neither run samples
human behavior. For the volunteer study, use the following commands.

```sh
python3 -B volunteer_study.py verify "$BROWSER_DIST" "$STORE"
python3 -B volunteer_study.py collect "$BROWSER_DIST" "$STORE"
python3 -B volunteer_study.py report
```

The verification command drives the local picker in Chromium with synthetic inputs,
including a refusal, a skipped answer and removal of the earlier source. Its database
exists in memory only. The collection command opens a visible local study for one
participant. Participation is optional. Enter a field label at the terminal, then
use the Terms picker. Choose Done to apply
or Escape to cancel. The study ends after one field or times out after ten minutes.
It does not save a template. Search text goes to localhost on port 9004. The label
stays in the study process. The harness intercepts selection reports before they
reach the server, verifies the displayed source sequence, position, IRI and final
constraint list, and outputs counts only. The picker receives the original results.
An unsupported selection, ambiguous join, changed session, or mismatched applied
draft excludes the field. A page prefetch cannot replace a first-page presentation.
A separate worker handles study data in memory and exits with the browser.

Only the first-ever selection can receive +0.12 for a unique definition overlap.
After removal of all choices, a correction gets no bonus. Otherwise apply the
graduated comparison with the current draft. A gain or loss crosses the top-three
boundary. `initial_*` counters describe first picks before outcomes are known.
`first_gain` and `first_loss` count retained choices only. The source comparison
uses the draft at selection time. `switch_present` means the earlier source appeared
in the expanded group. This cannot establish that the person saw or preferred a
specific row. Done confirms picker acceptance only. The host may still discard it.

#### Volunteer protocol

Ask each new volunteer to bring one real field they are authoring. Use one session
per person and the same picker bundle and catalog throughout. Avoid suggesting
a query or source, asking them to switch, or showing them shadow results. Include
ordinary single-term fields. If multiple terms belong in a field, let the author
enter them in their own order. Use non-sensitive terms. For this study only exact
first-page class labels qualify. Record how often this excludes a field before
generalizing the findings. No participant identifier is collected, so independence
relies on recruitment. Avoid counting repeat sessions as new authors.

The collector adds fixed counters to
`$CEDAR_HOME/.cedar/term-ranking-study/volunteers.sqlite` on this workstation.
It never appends a row per participant. It rejects scripted and rehearsal output.
Keep the database private and outside version control. The report covers the
current pool and cannot separate later changes to the study or index.

The primary endpoint is the paired change in top-three membership for the first
choice still present at Done. Report the retained count, gains, losses and net
percentage points. If the denominator is zero the net is null. Report exclusions,
cancellations and removed first choices separately. A zero net among observed
choices cannot establish equivalence. The control order itself may influence picks.

For picks with a prior source in the group, `switch_pick_prior_visible` counts
whether the center of at least one earlier-source acronym passed the browser hit
test at selection time, including picks later removed or cancelled. This measures
exposure, not attention. At Done the worker checks that a choice from the prior
source still precedes the switch in the field. If the prior choices disappeared,
`prior_removed` counts that outcome separately. Only one unambiguous retained
switch triggers the optional terminal question. The pooled report groups the
answer by that switch's own exposure, independent of removed or cancelled picks.
A skipped response stays separate from the category for other reasons. An absent
source in a search group says nothing definitive about the ontology's coverage.

## First suggestions and exact identifier controls

Use the local Java 17 bridge and the bundled picker folding script from the setup above.
Set `STORE` to the directory containing a stable catalog, snapshots and search index. Run
in a private directory for outputs. The public case file fixes 30 search tasks, including
four historical CL requests. That exact release must be available. These are engineering
expectations for the Terms and Branches tabs. They carry no judgment about what a scientist
should enter in a field.

```bash
set -eo pipefail
umask 077
T=tools/ranking
for size in 10 25; do
  python3 -B "$T/completion.py" requests --limit "$size" |
    java -Xmx1500m -cp "$W/server.jar" "$T/SearchReplay.java" "$STORE" |
    node "$W/fold.mjs" > "$W/terms-$size.jsonl"
done
python3 -B "$T/completion.py" score "$W/terms-10.jsonl" "$W/terms-25.jsonl" \
  --require-parity > "$W/score.json"
```

The initial control uses the same full search at two page sizes. A future candidate can
supply the short file in the same format. Freeze both files and the store selection before
comparing. The scorer verifies the requests and hit scope, checks ordered label groups and
all their source, IRI and release tuples, and reports rank in the group list separately from
row within the group. Zero rank denotes a miss in the requested window. A matching IRI from
another source is counted separately. Preferred ordering is observed only when both terms
appear in the reference window. Inspect `preferredOrder` for unobserved pairs. Prefix parity
alone cannot detect a term lost from both files. For a repeat, supply `--baseline` pointing
to a frozen score report and redirect to a new path. This fails on per-case rank losses or
ordering inversions. Check that the catalog, index, allowlist and pinned releases match when
isolating code effects. The scorer does not certify a whole-store identity.

To separate identifier handling from release coverage, pair an unpinned named source with
the exact same release explicitly pinned. The control first checks for the expected concept
in both SQLite stores. It then checks the source version in each raw response, even for a
miss. The final commands test an offline Java point lookup separately.

```bash
python3 -B "$T/identifier_paths.py" "$STORE" |
  java -Xmx1500m -cp "$W/server.jar" "$T/SearchReplay.java" "$STORE" > "$W/identifiers.jsonl"
python3 -B "$T/identifier_paths.py" "$STORE" "$W/identifiers.jsonl"
python3 -B "$T/identifier_paths.py" "$STORE" "$W/identifiers.jsonl" --require-first
python3 -B "$T/identifier_paths.py" "$STORE" --experiment |
  java -cp "$W/server.jar" "$T/ExactIdentifierProbe.java" "$STORE" 100 > "$W/probe.jsonl"
python3 -B "$T/identifier_paths.py" "$STORE" "$W/probe.jsonl" --experiment
```

The report alone measures misses on older builds. Use `--require-first` to gate a candidate.
Both paths must put the requested term first, report it once with `matchType: identifier`,
and agree with the local source block. The control uses a single named source per request.
An unscoped identifier can legitimately return many copies from different vocabularies.
The service tests cover merging those copies with name results, label pages, branch eligibility,
ontology counts, alternative systems and releases that cannot be served.

The separate probe uses the existing exact term index for one named unpinned source with matching
catalog and indexed versions. A numeric OBO identifier also requires the recorded raw
namespace to agree. HTTP IRIs are looked up literally. This experiment excludes unrelated
scopes, pins, branch leaves, obsolete hits and ordinary text. Timings cover the in-process
lookup after one warmup. The prototype does not merge label matches, compute full counts,
replace the picker or change a production request handler.

### Exact identifiers across the catalog

Use a stable store and the same local Java bridge to check one live, labelled, absolute
IRI per indexed source. Keep generated requests and responses in the private workspace.

```bash
set -eo pipefail
umask 077
python3 -B "$T/identifier_coverage.py" "$STORE" > "$W/absolute.in"
java -Xmx1500m -cp "$W/server.jar" "$T/SearchReplay.java" "$STORE" \
  < "$W/absolute.in" > "$W/absolute.jsonl"
python3 -B "$T/identifier_coverage.py" "$STORE" "$W/absolute.jsonl"
```

The sampler takes the first eligible term in index row order. It reports unaligned
releases, sources without an eligible term and blank nodes or relative keys passed
over while finding that sample. The checker requires the target in first place with
its exact source, indexed release, label and match reason. It checks the branch tab
independently and rejects a leaf returned as a branch. A missing grouped count would
indicate snapshot fallback and fails the check. This is deterministic coverage across
sources. It cannot estimate the proportion of all identifiers that will succeed.

## Concurrent page costs

Use the same offline setup as the first-suggestion check. The Java driver accepts one
SearchRequest per line. Use public or synthetic prompts in a private output directory.
The example covers a broad class query, a scoped class query, an explicit historical
pin and a scoped branch query. Supply a stable catalog and matching index. The driver
uses all catalogued sources with the same ranking setup as SearchReplay.

```bash
set -eo pipefail
umask 077
T=tools/ranking
cat > "$W/batch-input.jsonl" <<'QUERIES'
{"query":"melanoma","types":["class"],"limit":10}
{"query":"cell","types":["class"],"sources":[{"sourceAcronym":"CL"}],"limit":10}
{"query":"cell","types":["class"],"sources":[{"sourceAcronym":"CL","version":{"id":"b7f8737b79453d6e5736901ff74362e6b0918e27ad285a2fb1d07669dec9979b"}}],"limit":10}
{"query":"epithelial","types":["branch"],"sources":[{"sourceAcronym":"CL"}],"limit":10}
QUERIES
for trial in 1 2; do
  java -Xmx1500m -cp "$W/server.jar" "$T/SearchBatchReplay.java" "$STORE" 3 10 \
    < "$W/batch-input.jsonl" > "$W/batch-$trial.jsonl"
done
python3 -B "$T/page_costs.py" "$W/batch-1.jsonl" "$W/batch-2.jsonl"
```

The last two Java arguments select the width (2–8 workers) and measured cycles (1–100).
Use a single class or branch result type, an explicit limit from 1 through 100 and
initial offset zero. Every requested page must be nonempty. The driver records serial
answers, warms up one cycle and rotates the order of the three batch shapes. Each cycle
takes every page as the starting offset once per shape. A single call, simultaneous
calls for that page and simultaneous calls for distinct pages therefore cover the same
distribution of offsets. Every result is compared to the entire serial response,
including counts, source versions and ordered hits. The checker recomputes statistics
from the batches and rejects repeats with differing requests or serial page digests.

Process CPU covers all JVM threads, including compilation and garbage collection.
Batch wall time starts at barrier release. Call times measure the Java service method.
Response serialization and verification happen afterwards. Overlap means every call
in the batch was in progress at the same moment. It cannot establish that the database
shared a query. Inspect the overlap counts before comparing costs. These synthetic
batches cannot establish production request frequency, browser latency or throughput
under ordinary traffic. Measure the actual workload separately before changing caching.

### Local HTTP page measurements

On an idle native workstation with the same public requests and stable service, reuse the
driver with the native terminology PID file. Verify the service is healthy and current with
`cedarcli native status` first. Use Java 17 on the same host as the service.

```bash
set -eo pipefail
umask 077
for trial in 1 2; do
  java -cp "$W/server.jar" "$T/SearchBatchReplay.java" --local-http \
    "$CEDAR_HOME/log/run/terminology.pid" 3 10 \
    < "$W/batch-input.jsonl" > "$W/http-$trial.jsonl"
done
python3 -B "$T/page_costs.py" "$W/http-1.jsonl" "$W/http-2.jsonl"
```

The HTTP client posts only to `127.0.0.1:9004/search`, with no proxy, redirects or
authentication. Each timed call includes request serialization, HTTP and reading the
response bytes. JSON parsing and comparison follow the timers. The CPU measurement comes
from the native server process, including its other work. On macOS, when the Java
process API has no CPU duration, the driver reads cumulative CPU time using
`/bin/ps` outside the wall timer. This counter has 10 ms resolution. Compare many
balanced batches and inspect the recorded counter before interpreting small differences.
A PID or start-time change,
a different transport or different serial pages invalidates paired trials. Discard any
partial output if the driver fails. Compare ratios within each mode. Different JSON
serialization or server configuration can change the digests between modes.

### Interactive picker timing

Check the built picker against its working-tree source, then use its own Playwright
installation, Chromium and label folding code. The local service must have the historical
CL release used by the completion cases. Use the repository's pinned Node version.

```bash
set -eo pipefail
umask 077
P="$CEDAR_HOME/cedar-embeddable-term-picker"
npm --prefix "$P" run check:fresh
"$P/node_modules/.bin/esbuild" "$T/picker-latency.mjs" \
  --bundle --platform=node --format=esm --outfile="$W/picker-latency.mjs"
for clients in 1 2; do
  node "$W/picker-latency.mjs" "$P" 5 "$clients" > "$W/picker-$clients.json"
done
```

The final two arguments are measured cycles (1–30) and concurrent browser contexts
(1–4). Each case uses a fresh page and its own context. The driver supplies just the
built static assets, permits local POST requests to `/search` and blocks other network
destinations. It makes no selection. Each run checks a deliberately delayed older
answer, warms each case once, then rotates case order across measured cycles.

The five identifier cases simulate pasting. Additional inputs exercise the unscoped,
source-scoped and pinned picker with pauses on both sides of its debounce interval.
The intended source, IRI and pin must be in the response and the target label must
be visible. The first milestone is the animation frame showing that label after
the final response is decoded. The second requires the idle state and accurate
tab badges. The ordered groups on screen are compared with the first page using
the picker's own folding function. Simultaneous fetch intervals are counted separately.

Both milestones run from the last input event. Frame sampling estimates display
readiness in headless Chromium. It cannot measure actual display scanout, the
suitability of an answer, or internet latency. Dispatch time includes debounce.
Fetch and decode time includes local transport and browser processing. Neither is
the server's internal request timer. Use many repetitions for tail estimates and
keep smoke, rebuilds and other benchmarks off the stack while measuring.

### Offline search and typing experiments

The [Java experiments](experiments/README.md) compare short queries in a pinned
snapshot against its verified trigram companion and test bounded precomputation
of literal corpus-wide queries. Both run against the local shaded server JAR.
They do not participate in the server build or change its lookup behavior.

The [typing harness](typing/README.md) builds controlled picker variants, measures
request amplification with simulated delays and runs three-browser race checks.
After a passing gate, compare the same assets on a quiet local stack using the
bundled interactive timing driver above. Its optional fourth argument names
one variant directory. The driver verifies its assets against the adjacent
manifest and refuses the deliberately broken control.

```bash
for variant in baseline-250ms adaptive debounce-150ms; do
  node "$W/picker-latency.mjs" "$P" 3 1 "$T/typing/variants/$variant" > "$W/native-$variant.json"
done
```

Confirm the same prompts, targets, releases and bundle digests. These direct
comparisons use Chromium. They include the current server and page counts.
Keep their timings separate from the synthetic multi-browser trial.

## Compare concept ordering between labels

Use the [offline Java replay](experiments/README.md#ordering-concepts-across-the-terms-tab)
to test the order of label groups. The existing ontology query set tests source ordering
inside groups. These questions have different denominators.

Run the commands below from the server checkout with a current Java 17 shaded JAR, a
quiescent store, a fresh private working directory and a file containing one allowed
acronym per line. Set `STORE`, `W` and `SCOPE` accordingly. This does not require a running
stack. Keep all real replay data, traces and review materials outside Git.

```bash
set -eo pipefail
umask 077
C=tools/ranking/concepts
Q="$C/corpus.jsonl"
python3 -B "$C/evaluate.py" validate-corpus --corpus "$Q" --strict-hygiene
tools/ranking/experiments/run.sh concepts "$STORE" "$SCOPE" "$Q" "$W/replay"
python3 -B "$C/check_replay.py" "$W/replay" "$Q" "$SCOPE" --output "$W/scoring" > "$W/movement.json"
for variant in lexical qualifiers support guarded refined; do
  python3 -B "$C/evaluate.py" evaluate --corpus "$Q" --replay "$W/scoring/$variant.jsonl" \
    --out "$W/$variant.json" --markdown "$W/$variant.md"
done
```

The verifier checks input hashes, coverage, identical groups and evidence across variants,
tier order, exact match protection, score arithmetic and the permutation of original
positions. Movement counts refer to raw groups. SQLite groups labels using ASCII lowercase.
The scorer trims edges and lowercases Unicode. In its separate files only, the verifier
retains the first occurrence of each scoring key per list. The count of merged labels
is reported. A nonbreaking space at the end of a label can otherwise produce a duplicate.

Read the [corpus protocol](concepts/README.md) before interpreting results. Freeze the
formulas before opening test judgments. Report coverage alongside preference accuracy.
Missing alternatives do not establish a ranking win. For human review, export blinded
packets and keep the answer keys separate. A corpus of provisional expectations alone
cannot demonstrate a benefit to authors or justify changing live pagination.
