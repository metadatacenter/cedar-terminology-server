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
