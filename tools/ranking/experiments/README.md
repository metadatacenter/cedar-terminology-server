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
