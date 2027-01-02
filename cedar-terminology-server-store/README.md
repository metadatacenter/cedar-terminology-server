# CEDAR Terminology Server Store — Snapshot Label-Index Maintenance

This module owns the local SQLite terminology store (`CatalogStore`, `SnapshotStore`, `SearchIndexStore`, `SnapshotProperties`) and the operator-facing maintenance CLI for standard external `SnapshotLabelIndex` companions (`.label-index/<snapshot>.fts5` + `.label-index/<snapshot>.fts5.sha256`).

## Why Companion Repair Exists

A retained historical snapshot can receive metadata-only enrichment (for example, definition or `SourcePresentation` backfill) that preserves its normalized release identity (`SnapshotStore.normalizedContentHash(true)` == `catalog.snapshot.version_id`) while changing the on-disk SQLite byte digest. Because `SnapshotLabelIndex` authenticates both the snapshot bytes and the companion bytes via `.sha256`, the reader rejects the stale pair and falls back to full table scanning.

This component inspects that condition read-only and rebuilds a fresh standard companion pair safely without modifying snapshot bytes, `catalog.sqlite`, release IDs, or active `latest` tags. Never hand-edit `.sha256` digests to force acceptance.

## Entry Points and Legacy Compatibility

All entry points are packaged in the shaded application JAR (`cedar-terminology-server-application/target/cedar-terminology-server-application-*.jar`):

```bash
JAR=$(ls cedar-terminology-server-application/target/cedar-terminology-server-application-*.jar | head -n 1)

# Dedicated maintenance CLI
java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndexCli --help

# Same subcommands routed through SnapshotLabelIndex
java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndex inspect --help
java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndex repair --help
```

Existing `SnapshotLabelIndex` commands and text output remain unchanged:

```bash
java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndex --history "$STORE/catalog.sqlite" NCIT MESH
java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndex /path/to/snapshot.sqlite
```

## Read-Only Inspection (Default)

Inspection opens `catalog.sqlite`, snapshots, and companions strictly read-only. It never writes files, creates `.label-index/`, creates lock files, or stages temporary files. Inspecting one damaged or inaccessible release never aborts remaining releases in an inventory run.

### Exact Release Inspection

Select by catalog, acronym, and exact `version_id` (never substitutes `latest`):

```bash
java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndexCli inspect \
  --catalog "$STORE/catalog.sqlite" \
  --acronym NCIT \
  --version "<exact-64-hex-version-id>" \
  --format json
```

Optional identity guards: `--expected-source-sha256 <HEX>`, `--expected-ontology-iri <IRI>`, `--expected-backend <BACKEND>`, `--expected-file-hash <HEX>`.

### Bounded Historical Inventory

Uses existing `SnapshotLabelIndex` eligibility rules (non-`latest`, non-superseded ontology releases with `class_count >= 100000`, default `--limit 200`):

```bash
java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndexCli inspect \
  --catalog "$STORE/catalog.sqlite" \
  --inventory \
  --acronym NCIT \
  --acronym MESH \
  --limit 100 \
  --format jsonl
```

Add `--include-ineligible` to inspect retained releases outside eligibility (`latest`, superseded pins, `< 100,000` classes, value-set collections). Even without `--include-ineligible`, `.label-index/` directories are scanned read-only for unreferenced artifacts, artifacts outside eligibility, and maintenance lock/temp files.

### Output Contract (`cedar.snapshot-label-index.v1`)

- `--format json` (default): deterministic pretty-printed JSON object with `schemaVersion`, `releases` (ordered by `acronym`, `versionId`), `orphanArtifacts` (ordered by relative `path`), `summary` (status counts and verification byte/time costs), and `exitCode`.
- `--format jsonl`: compact single-line JSON records (`recordType`: `release`, `orphan_artifact`, `repair`, and final `summary`), each stamped with `schemaVersion`.
- `--format text`: concise human-readable summary.

### Diagnostic Statuses

| Status | Meaning |
| --- | --- |
| `embedded_verified` | Snapshot carries a verified embedded `label_trigram` index (`label_trigram_ready` set). |
| `incompatible_embedded_index` | Active embedded `label_trigram` failed schema or probe checks; snapshot is immutable. |
| `healthy_companion` | Standard `.fts5` + `.sha256` pair matches snapshot bytes, companion bytes, schema, `preferred_only`, and posting checks. |
| `missing_pair` | Neither `.fts5` nor `.sha256` exists. |
| `orphan_index` / `orphan_manifest` | Only one of `.fts5` or `.sha256` exists. |
| `invalid_manifest` | `.sha256` is unreadable or not exact 130-byte two-line lowercase hex format. |
| `stale_source_digest` | Manifest matches `.fts5` bytes, but snapshot bytes changed while normalized release identity still matches. |
| `incorrect_index_digest` | Source digest matches snapshot, but `.fts5` bytes disagree with manifest. |
| `source_and_index_digest_mismatch` | Both source and companion digests disagree with manifest. |
| `incompatible_companion` | Companion is empty, corrupt SQLite, non-standard/experimental schema, inconsistent `preferred_only`, or missing sampled postings. |
| `unsupported_label_profile` | Snapshot has no `label` table or malformed `label` schema. |
| `inaccessible_snapshot` | Snapshot file is missing, empty, unreadable, corrupt SQLite, or missing core tables. |
| `normalized_hash_mismatch` | Computed `normalizedContentHash(true)` disagrees with catalog `version_id`. |
| `in_progress_or_busy` | Active `-wal`/`-journal`/`-shm` sidecars, busy SQLite database, or active maintenance lock held. |
| `unsafe_path` | Path escapes catalog root, targets catalog itself, or traverses/targets a symbolic link. |
| `uncertain_catalog_binding` | Duplicate catalog rows map to one file/companion, missing `ontology_source`, or inconsistent `snapshot_identity`. |
| `not_found_in_catalog` | Exact `(acronym, version_id)` does not exist in catalog (never falls back to `latest`). |
| `identity_mismatch` | Supplied `--expected-*` identity guard disagreed with inspected release. |
| `inspection_error` | Unexpected per-release inspection error (isolated from other inventory releases). |

Every release record also reports `fallbackReasons` explaining why a live search can fall back to scanning (including missing/invalid companion reasons, first-request asynchronous SHA-256 verification, queries without usable 3+ ASCII trigrams, rooted branch queries, empty browses, and already-open reader stamp invalidation).

## Explicit Opt-In Repair

Repair targets **one exact `(acronym, version_id)` release only** and defaults to a read-only dry-run without `--apply`:

```bash
# Step 1: Fresh inspection (capture sourceSha256 from output)
java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndexCli inspect \
  --catalog "$STORE/catalog.sqlite" --acronym NCIT --version "<version-id>"

# Step 2: Dry-run check (no writes)
java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndexCli repair \
  --catalog "$STORE/catalog.sqlite" --acronym NCIT --version "<version-id>"

# Step 3: Explicit apply pinned to the inspected snapshot byte digest
java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndexCli repair \
  --catalog "$STORE/catalog.sqlite" --acronym NCIT --version "<version-id>" \
  --apply --expected-source-sha256 "<sourceSha256-from-step-1>"
```

Pass `--allow-ineligible` only for an explicitly reviewed historical ontology release outside default eligibility (for example, a known superseded pin). Value-set collections, embedded indexes, unsupported label profiles, normalized-hash mismatches, unsafe paths, uncertain catalog bindings, and busy inputs are always refused.

### Safety Guarantees During `--apply`

1. Performs a fresh read-only inspection and verifies `--expected-source-sha256` (plus any optional `--expected-*` guards) before creating any directory or lock.
2. Idempotent: if the release is already `healthy_companion`, performs zero writes and exits `0` (`outcome: "already_healthy"`).
3. Acquires an exclusive per-target lock (`.label-index/.<snapshot>.fts5.repair.lock`, guarded both in-JVM and via OS `FileLock`) to detect concurrent maintenance without touching `catalog.sqlite`.
4. Builds the standard `label_trigram` + `label_index_info` schema in an isolated same-filesystem staging directory (`.label-index/.repair-run-<runId>/`), runs FTS5 `integrity-check` and SQLite `PRAGMA integrity_check`, and fsyncs both staged files.
5. Proves ordered search parity against a pure scan (`SnapshotStore.searchClassAndBranchLabels`, `searchByLabel`, `searchBranchesByLabel` across preferred labels, branch windows, prefixes, full/local/CURIE identifiers, synonyms, and negative queries) before publishing.
6. Rechecks catalog binding, snapshot stamp, snapshot SHA-256, normalized content hash, and staged digests immediately before promotion.
7. Preserves any existing prior pair in `.repair-run-<runId>/prior/` (hard link preferred, copy fallback), promotes `.fts5` then `.sha256` via same-filesystem `ATOMIC_MOVE`, verifies acceptance through the ordinary `SnapshotStore.openForRead` reader, and rolls back automatically on publication or post-verification failure.
8. Removes its staging directory after success or successful rollback. The empty per-target lock file remains in place so concurrent writers always lock the same inode. Leave it in place. A nonempty lock file requires investigation.

## Exit Codes

| Code | Meaning |
| --- | --- |
| `0` | Healthy (`inspect`), repaired successfully, or idempotent `already_healthy` (`repair --apply`). |
| `2` | Invalid CLI usage, refused `latest` substitution, or unreadable/invalid catalog. |
| `3` | Repairable companion defect(s) or orphan artifacts found (`inspect` or dry-run `repair`). |
| `4` | Refused, unsupported, identity/normalized-hash mismatch, unsafe path, or actionable failure. |
| `5` | In-progress or busy input (`-wal`/`-journal`/`-shm` sidecars or active maintenance lock). |
| `6` | Repair build, publication, or post-publication verification failure (check `recoveryStatus`). |

## Operational Semantics and Restoration Guidance

- **Two-file publication window:** `.fts5` and `.fts5.sha256` are promoted in two same-filesystem `ATOMIC_MOVE` calls. A reader opening in the microsecond gap between the two moves observes a digest mismatch and safely falls back to scanning.
- **Already-open readers and restart semantics:** `SnapshotLabelIndex` checks file stamps once per `SnapshotStore` instance and permanently disables a replaced or previously rejected companion on that open instance. Already-open stores continue answering accurately via scan until evicted by `CatalogSnapshotProvider`'s quiet-window cache (`cedar.terminology.openSnapshots.max` / `quietMillis`) or until the terminology server is restarted. Newly opened stores adopt the repaired companion immediately. This CLI never restarts services or runs a daemon.
- **Filesystem requirements:** Same-filesystem `ATOMIC_MOVE` is required under `.label-index/`. Cooperative maintenance exclusion uses POSIX advisory `FileLock`.
- **Restoring pure scan behavior:** Companion files are strictly derived. Removing `<snapshot-dir>/.label-index/<snapshot>.fts5` and `.sha256` leaves the immutable snapshot and catalog intact and restores pure scanning on the next open.
- **Manual recovery after double fault:** If automatic rollback ever fails during publication (`recoveryStatus: "recovery_failed_prior_retained"`), the run preserves `retainedRecoveryPath` (`.label-index/.repair-run-<runId>/prior/`) containing `prior.fts5` and `prior.fts5.sha256`. Inspect that directory and move those files back into place (or remove the partial pair to fall back to scan), then re-run `inspect`.

## Verification Commands (Java 21, Offline)

Run from the `cedar-terminology-server` root with Java 21:

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)

# Focused maintenance and CLI regression tests (including Error Prone and NullAway)
./mvnw -o -B -ntp -pl cedar-terminology-server-store -Perror-prone -Pnullaway \
  test -Dtest=SnapshotLabelIndexMaintenanceTest,SnapshotLabelIndexCliTest,SnapshotStoreTest

# Store module tests and JaCoCo coverage verification
./mvnw -o -B -ntp -pl cedar-terminology-server-store verify

# Full repository offline verification (builds shaded application JAR and runs all module suites)
./mvnw -o -B -ntp verify
```
