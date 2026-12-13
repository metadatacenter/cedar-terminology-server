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
