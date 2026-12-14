package org.metadatacenter.terms.pinnedlab;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.metadatacenter.terms.store.SnapshotStore;
import org.sqlite.SQLiteOpenMode;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * External auxiliary index builder, manifest verifier, and lifecycle manager for immutable pinned
 * terminology snapshots.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Input snapshots are opened strictly read-only and never mutated (verified by pre/post byte SHA-256 and stamp).</li>
 *   <li>Auxiliary data lives strictly outside the snapshot file under {@code auxDir}.</li>
 *   <li>Every auxiliary artifact is cryptographically tied to exact {@code (authority, acronym, versionId,
 *       algorithm, schemaVersion, snapshotSha256, auxSha256)}.</li>
 *   <li>Generation is atomic via staging temp files, SQLite integrity check, and atomic rename.</li>
 *   <li>Stale, partial, missing, corrupted, or cross-release/cross-authority artifacts are rejected cleanly
 *       without ever breaking snapshot readability or falling back to {@code latest}.</li>
 * </ul>
 */
public final class PinnedAuxIndex {
  private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  public record FileStamp(Object fileKey, long size, FileTime modified) {
    public static FileStamp of(Path path) throws IOException {
      BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class);
      if (!a.isRegularFile() || a.size() == 0
          || Files.exists(Path.of(path + "-wal"))
          || Files.exists(Path.of(path + "-journal"))) {
        throw new IOException("Expected a closed, standalone SQLite file at " + path);
      }
      return new FileStamp(a.fileKey(), a.size(), a.lastModifiedTime());
    }
  }

  public record Manifest(
      int schemaVersion,
      String algorithm,
      String authority,
      String acronym,
      String versionId,
      String snapshotSha256,
      String auxSha256,
      long conceptCount,
      int labelCount,
      boolean preferredOnly,
      boolean includeTrigram,
      double maxPostingFraction,
      int prefixKeyCodePoints,
      String builtAtUtc
  ) {}

  public record BuildReport(
      AuxIdentity identity,
      Path auxFile,
      Path manifestFile,
      Manifest manifest,
      long buildTimeMs,
      long snapshotBytes,
      long auxBytes,
      long manifestBytes,
      double diskOverheadRatio,
      int gram1Total,
      int gram1Stored,
      int gram2Total,
      int gram2Stored,
      int word12Total,
      Map<String, Long> tableBytes
  ) {}

  public record VerificationResult(
      boolean valid,
      String reason,
      Manifest manifest,
      FileStamp snapshotStamp,
      FileStamp auxStamp,
      String commonIriPrefix,
      boolean hasLabelTable
  ) {
    public static VerificationResult invalid(String reason) {
      return new VerificationResult(false, reason, null, null, null, "", false);
    }
  }

  private PinnedAuxIndex() {}

  public static Path auxFileFor(Path auxDir, AuxIdentity identity) {
    return auxDir.resolve(identity.fileStem() + ".aux.sqlite");
  }

  public static Path manifestFileFor(Path auxFile) {
    return Path.of(auxFile + ".manifest.json");
  }

  public static String sha256File(Path path) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      try (var in = new DigestInputStream(Files.newInputStream(path), digest)) {
        in.transferTo(OutputStream.nullOutputStream());
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /**
   * Atomically builds an external auxiliary SQLite database and manifest for {@code snapshotFile}.
   * Never mutates {@code snapshotFile}.
   */
  public static BuildReport build(Path snapshotFile, Path auxDir, AuxIdentity identity, AuxBuildConfig config)
      throws IOException, SQLException {
    Objects.requireNonNull(snapshotFile, "snapshotFile");
    Objects.requireNonNull(auxDir, "auxDir");
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(config, "config");
    if (!identity.algorithm().usesCustomAux()) {
      throw new IllegalArgumentException("Strategy " + identity.algorithm() + " does not build a custom auxiliary index");
    }

    long startNanos = System.nanoTime();
    FileStamp beforeStamp = FileStamp.of(snapshotFile);
    String beforeHash = sha256File(snapshotFile);

    // Verify snapshot content identity matches the claimed release versionId before building.
    String actualVersionId;
    long conceptCount;
    int labelCount;
    boolean hasLabelTable;
    String commonPrefix;
    try (SnapshotStore ro = SnapshotStore.openForRead(snapshotFile.toString())) {
      actualVersionId = ro.normalizedContentHash(true);
      if (!actualVersionId.equals(identity.versionId())) {
        throw new IOException("Snapshot versionId mismatch: expected " + identity.versionId()
            + " but snapshot hashes to " + actualVersionId);
      }
      conceptCount = ro.conceptCount();
      hasLabelTable = hasTableReadOnly(snapshotFile, "label");
      labelCount = hasLabelTable ? ro.labelCount() : 0;
    }

    Files.createDirectories(auxDir);
    Path targetFile = auxFileFor(auxDir, identity);
    Path targetManifest = manifestFileFor(targetFile);
    String nonce = UUID.randomUUID().toString();
    Path stagingFile = auxDir.resolve(identity.fileStem() + ".tmp." + nonce + ".sqlite");
    Path stagingManifest = auxDir.resolve(identity.fileStem() + ".tmp." + nonce + ".manifest.json");

    boolean preferredOnly;
    int gram1Total = 0, gram1Stored = 0, gram2Total = 0, gram2Stored = 0, word12Total = 0;
    Map<String, Long> tableBytes = new LinkedHashMap<>();

    try {
      try (Connection aux = DriverManager.getConnection("jdbc:sqlite:" + stagingFile)) {
        try (Statement st = aux.createStatement()) {
          st.execute("PRAGMA synchronous = OFF");
          st.execute("PRAGMA journal_mode = MEMORY");
          st.execute("PRAGMA temp_store = MEMORY");
          st.execute("PRAGMA page_size = 4096");
        }
        try (PreparedStatement attach = aux.prepareStatement("ATTACH DATABASE ? AS snapshot")) {
          attach.setString(1, snapshotFile.toUri().toASCIIString() + "?mode=ro&immutable=1");
          attach.execute();
        }
        aux.setAutoCommit(false);

        preferredOnly = !hasLabelTable || isPreferredOnly(aux);
        commonPrefix = readCommonIriPrefix(aux);

        createSchema(aux, identity.algorithm(), config.includeTrigram());

        // Single streaming pass over snapshot.concept (and snapshot.label when !preferredOnly) in ascending c.id order.
        boolean buildGrams = identity.algorithm() == StrategyKind.NARROW_GRAM_POSTINGS
            || identity.algorithm() == StrategyKind.HYBRID_TIERED;
        boolean buildPrefix = identity.algorithm() == StrategyKind.COMPACT_PREFIX
            || identity.algorithm() == StrategyKind.HYBRID_TIERED;
        boolean buildTiered = identity.algorithm() == StrategyKind.HYBRID_TIERED;

        int maxPosting = config.maxPostingCount(conceptCount);
        int prefixKeyLen = config.prefixKeyCodePoints();

        Map<String, DeltaVarintCodec.StreamWriter> gram1Map = buildGrams ? new HashMap<>(512) : null;
        Map<String, DeltaVarintCodec.StreamWriter> gram2Map = buildGrams ? new HashMap<>(16_384) : null;
        Map<String, DeltaVarintCodec.StreamWriter> word12Map = buildTiered ? new HashMap<>(2_048) : null;

        try (PreparedStatement insLocal = aux.prepareStatement(
                 "INSERT OR IGNORE INTO iri_local (sep, local_lower, concept_id) VALUES (?, ?, ?)");
             PreparedStatement insPrefPfx = buildPrefix ? aux.prepareStatement(
                 "INSERT OR IGNORE INTO pref_prefix (key_lower, exact_len, concept_id) VALUES (?, ?, ?)") : null;
             PreparedStatement insAltPfx = buildPrefix && !preferredOnly ? aux.prepareStatement(
                 "INSERT OR IGNORE INTO alt_prefix (key_lower, exact_len, concept_id) VALUES (?, ?, ?)") : null;
             PreparedStatement insTier2 = buildTiered ? aux.prepareStatement(
                 "INSERT OR IGNORE INTO pref_tier2 (ch1, obsolete, pref_len, concept_id, has_children) VALUES (?, ?, ?, ?, ?)") : null;
             Statement conceptStmt = aux.createStatement();
             Statement labelStmt = !preferredOnly ? aux.createStatement() : null) {

          ResultSet labelRs = !preferredOnly
              ? labelStmt.executeQuery("SELECT concept_id, value FROM snapshot.label ORDER BY concept_id")
              : null;
          boolean labelHasRow = labelRs != null && labelRs.next();
          long labelCid = labelHasRow ? labelRs.getLong(1) : Long.MAX_VALUE;

          Set<String> cGrams1 = buildGrams ? new LinkedHashSet<>(64) : null;
          Set<String> cGrams2 = buildGrams ? new LinkedHashSet<>(128) : null;
          int batchCount = 0;

          try (ResultSet rs = conceptStmt.executeQuery(
              "SELECT c.id, c.iri, c.pref_label, c.obsolete, length(c.pref_label), "
                  + "EXISTS(SELECT 1 FROM snapshot.edge e WHERE e.parent_id = c.id) AS has_children "
                  + "FROM snapshot.concept c ORDER BY c.id")) {
            while (rs.next()) {
              long cid = rs.getLong(1);
              String iri = rs.getString(2);
              String pref = rs.getString(3);
              int obsolete = rs.getInt(4);
              int prefLen = rs.getInt(5);
              int hasChildren = rs.getInt(6);

              // 1. Compact local-identifier index (exact suffixes after last '/' and '#'; isolates IRIs from text postings!)
              String iriClean = TextFolding.asciiLower(TextFolding.beforeNul(iri));
              int lastSlash = iriClean.lastIndexOf('/');
              if (lastSlash >= 0) {
                insLocal.setInt(1, 0);
                insLocal.setString(2, iriClean.substring(lastSlash + 1));
                insLocal.setLong(3, cid);
                insLocal.addBatch();
              }
              int lastHash = iriClean.lastIndexOf('#');
              if (lastHash >= 0) {
                insLocal.setInt(1, 1);
                insLocal.setString(2, iriClean.substring(lastHash + 1));
                insLocal.setLong(3, cid);
                insLocal.addBatch();
              }

              // 2. Prefix & tiered preferred-label indexes
              if (pref != null && !pref.isEmpty()) {
                String beforeNul = TextFolding.beforeNul(pref);
                String folded = TextFolding.asciiLower(beforeNul);
                if (buildPrefix) {
                  String key = TextFolding.truncateCodePoints(folded, prefixKeyLen);
                  int exactLen = pref.indexOf('\0') >= 0 ? -1 : pref.codePointCount(0, pref.length());
                  insPrefPfx.setString(1, key);
                  insPrefPfx.setInt(2, exactLen);
                  insPrefPfx.setLong(3, cid);
                  insPrefPfx.addBatch();
                }
                if (buildTiered && !folded.isEmpty()) {
                  String ch1 = TextFolding.firstCodePoint(folded);
                  insTier2.setString(1, ch1);
                  insTier2.setInt(2, obsolete);
                  insTier2.setInt(3, prefLen);
                  insTier2.setLong(4, cid);
                  insTier2.setInt(5, hasChildren);
                  insTier2.addBatch();
                  for (String w : TextFolding.extractShortWholeWords(pref)) {
                    word12Map.computeIfAbsent(w, k -> new DeltaVarintCodec.StreamWriter())
                        .add(cid, Integer.MAX_VALUE);
                  }
                }
              }

              // 3. Collect grams from pref_label + streaming merge-joined label rows
              if (buildGrams) {
                cGrams1.clear();
                cGrams2.clear();
                if (pref != null && !pref.isEmpty()) {
                  TextFolding.collectGrams(pref, cGrams1, cGrams2);
                }
              }

              while (labelHasRow && labelCid < cid) {
                labelHasRow = labelRs.next();
                labelCid = labelHasRow ? labelRs.getLong(1) : Long.MAX_VALUE;
              }
              while (labelHasRow && labelCid == cid) {
                String lval = labelRs.getString(2);
                if (lval != null && !lval.isEmpty() && !lval.equals(pref)) {
                  if (buildGrams) {
                    TextFolding.collectGrams(lval, cGrams1, cGrams2);
                  }
                  if (buildPrefix && insAltPfx != null) {
                    String key = TextFolding.truncateCodePoints(TextFolding.asciiLower(TextFolding.beforeNul(lval)), prefixKeyLen);
                    int exactLen = lval.indexOf('\0') >= 0 ? -1 : lval.codePointCount(0, lval.length());
                    insAltPfx.setString(1, key);
                    insAltPfx.setInt(2, exactLen);
                    insAltPfx.setLong(3, cid);
                    insAltPfx.addBatch();
                  }
                }
                labelHasRow = labelRs.next();
                labelCid = labelHasRow ? labelRs.getLong(1) : Long.MAX_VALUE;
              }

              if (buildGrams) {
                for (String g : cGrams1) {
                  gram1Map.computeIfAbsent(g, k -> new DeltaVarintCodec.StreamWriter()).add(cid, maxPosting);
                }
                for (String g : cGrams2) {
                  gram2Map.computeIfAbsent(g, k -> new DeltaVarintCodec.StreamWriter()).add(cid, maxPosting);
                }
              }

              batchCount++;
              if ((batchCount & 4095) == 0) {
                insLocal.executeBatch();
                if (insPrefPfx != null) insPrefPfx.executeBatch();
                if (insAltPfx != null) insAltPfx.executeBatch();
                if (insTier2 != null) insTier2.executeBatch();
              }
            }
          } finally {
            if (labelRs != null) labelRs.close();
          }

          insLocal.executeBatch();
          if (insPrefPfx != null) insPrefPfx.executeBatch();
          if (insAltPfx != null) insAltPfx.executeBatch();
          if (insTier2 != null) insTier2.executeBatch();
        }

        // Write posting tables
        if (gram1Map != null) {
          gram1Total = gram1Map.size();
          gram1Stored = writePostingTable(aux, "gram1", "gram", gram1Map);
        }
        if (gram2Map != null) {
          gram2Total = gram2Map.size();
          gram2Stored = writePostingTable(aux, "gram2", "gram", gram2Map);
        }
        if (word12Map != null) {
          word12Total = word12Map.size();
          writePostingTable(aux, "word12", "word", word12Map);
        }

        // Optional embedded FTS5 trigram table (matches SnapshotStore.createLabelPostings) for zero regression on >=3 char controls
        if (config.includeTrigram()) {
          try (Statement st = aux.createStatement()) {
            if (hasLabelTable) {
              st.executeUpdate(
                  "INSERT INTO label_trigram(rowid, body) "
                      + "SELECT c.id, c.iri || char(10) || ifnull(c.pref_label, '') || char(10) || "
                      + "coalesce((SELECT group_concat(value, char(10)) FROM snapshot.label "
                      + "WHERE concept_id = c.id AND value IS NOT c.pref_label), '') "
                      + "FROM snapshot.concept c");
            } else {
              st.executeUpdate(
                  "INSERT INTO label_trigram(rowid, body) "
                      + "SELECT c.id, c.iri || char(10) || ifnull(c.pref_label, '') FROM snapshot.concept c");
            }
            st.executeUpdate("INSERT INTO label_trigram(label_trigram) VALUES('integrity-check')");
          }
        }

        String builtAt = Instant.now().toString();
        writeMeta(aux, Map.ofEntries(
            Map.entry("schema_version", String.valueOf(identity.schemaVersion())),
            Map.entry("algorithm", identity.algorithm().id()),
            Map.entry("authority", identity.authority()),
            Map.entry("acronym", identity.acronym()),
            Map.entry("version_id", identity.versionId()),
            Map.entry("snapshot_sha256", beforeHash),
            Map.entry("concept_count", String.valueOf(conceptCount)),
            Map.entry("label_count", String.valueOf(labelCount)),
            Map.entry("preferred_only", preferredOnly ? "1" : "0"),
            Map.entry("include_trigram", config.includeTrigram() ? "1" : "0"),
            Map.entry("max_posting_fraction", String.valueOf(config.maxPostingFraction())),
            Map.entry("prefix_key_len", String.valueOf(config.prefixKeyCodePoints())),
            Map.entry("common_iri_prefix", commonPrefix),
            Map.entry("has_label_table", hasLabelTable ? "1" : "0"),
            Map.entry("built_at_utc", builtAt)
        ));

        aux.commit();

        // SQLite integrity check before publication
        try (Statement st = aux.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA main.quick_check")) {
          if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
            throw new SQLException("Auxiliary index failed SQLite integrity check");
          }
        }
        tableBytes = measureTableBytes(aux);
      }

      // Guard: confirm input snapshot did not change during build
      FileStamp afterStamp = FileStamp.of(snapshotFile);
      String afterHash = sha256File(snapshotFile);
      if (!beforeStamp.equals(afterStamp) || !beforeHash.equals(afterHash)) {
        throw new IOException("Immutable snapshot changed during auxiliary build: " + snapshotFile);
      }

      String auxHash = sha256File(stagingFile);
      Manifest manifest = new Manifest(
          identity.schemaVersion(),
          identity.algorithm().id(),
          identity.authority(),
          identity.acronym(),
          identity.versionId(),
          beforeHash,
          auxHash,
          conceptCount,
          labelCount,
          preferredOnly,
          config.includeTrigram(),
          config.maxPostingFraction(),
          config.prefixKeyCodePoints(),
          Instant.now().toString()
      );
      Files.writeString(stagingManifest, MAPPER.writeValueAsString(manifest));

      // Atomic publication: DB first, then manifest (readers verify both hashes together).
      Files.move(stagingFile, targetFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      Files.move(stagingManifest, targetManifest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);

      long buildMs = Math.max(1L, Math.round((System.nanoTime() - startNanos) / 1_000_000.0));
      long snapBytes = Files.size(snapshotFile);
      long auxBytes = Files.size(targetFile);
      long manifestBytes = Files.size(targetManifest);
      return new BuildReport(
          identity, targetFile, targetManifest, manifest,
          buildMs, snapBytes, auxBytes, manifestBytes,
          snapBytes == 0 ? 0.0 : (double) auxBytes / snapBytes,
          gram1Total, gram1Stored, gram2Total, gram2Stored, word12Total, tableBytes
      );
    } finally {
      Files.deleteIfExists(stagingManifest);
      Files.deleteIfExists(stagingFile);
    }
  }

  /**
   * Verifies that the external auxiliary DB and manifest at {@code auxFile} strictly match
   * {@code snapshotFile} and {@code expectedIdentity} (byte hashes, stamps, internal metadata,
   * release version, authority, algorithm, and schema version).
   */
  public static VerificationResult verify(Path snapshotFile, Path auxFile, AuxIdentity expectedIdentity) {
    try {
      Path manifestFile = manifestFileFor(auxFile);
      if (!Files.isRegularFile(auxFile)) return VerificationResult.invalid("missing_aux_file");
      if (!Files.isRegularFile(manifestFile)) return VerificationResult.invalid("missing_manifest");

      FileStamp snapStamp = FileStamp.of(snapshotFile);
      FileStamp auxStamp = FileStamp.of(auxFile);

      Manifest m = MAPPER.readValue(Files.readString(manifestFile), Manifest.class);
      if (m.schemaVersion() != expectedIdentity.schemaVersion()) return VerificationResult.invalid("schema_version_mismatch");
      if (!expectedIdentity.algorithm().id().equals(m.algorithm())) return VerificationResult.invalid("algorithm_mismatch");
      if (!expectedIdentity.authority().equals(m.authority())) return VerificationResult.invalid("authority_mismatch");
      if (!expectedIdentity.acronym().equals(m.acronym())) return VerificationResult.invalid("acronym_mismatch");
      if (!expectedIdentity.versionId().equals(m.versionId())) return VerificationResult.invalid("version_id_mismatch");

      String actualSnapSha = sha256File(snapshotFile);
      if (!actualSnapSha.equals(m.snapshotSha256())) return VerificationResult.invalid("snapshot_sha256_mismatch");
      String actualAuxSha = sha256File(auxFile);
      if (!actualAuxSha.equals(m.auxSha256())) return VerificationResult.invalid("aux_sha256_mismatch");

      // Cross-check internal aux_meta table inside the SQLite file itself (read-only).
      Map<String, String> meta = readMetaReadOnly(auxFile);
      if (!String.valueOf(expectedIdentity.schemaVersion()).equals(meta.get("schema_version"))
          || !expectedIdentity.algorithm().id().equals(meta.get("algorithm"))
          || !expectedIdentity.authority().equals(meta.get("authority"))
          || !expectedIdentity.acronym().equals(meta.get("acronym"))
          || !expectedIdentity.versionId().equals(meta.get("version_id"))
          || !String.valueOf(m.conceptCount()).equals(meta.get("concept_count"))
          || !String.valueOf(m.labelCount()).equals(meta.get("label_count"))
          || !(m.preferredOnly() ? "1" : "0").equals(meta.get("preferred_only"))
          || !(m.includeTrigram() ? "1" : "0").equals(meta.get("include_trigram"))
          || !String.valueOf(m.prefixKeyCodePoints()).equals(meta.get("prefix_key_len"))
          || !String.valueOf(m.maxPostingFraction()).equals(meta.get("max_posting_fraction"))
          || !actualSnapSha.equals(meta.get("snapshot_sha256"))) {
        return VerificationResult.invalid("aux_meta_mismatch");
      }

      // Confirm stamps did not shift during hashing.
      if (!snapStamp.equals(FileStamp.of(snapshotFile)) || !auxStamp.equals(FileStamp.of(auxFile))) {
        return VerificationResult.invalid("concurrent_file_change");
      }

      String commonPrefix = meta.getOrDefault("common_iri_prefix", "");
      boolean hasLabelTable = "1".equals(meta.get("has_label_table"));
      return new VerificationResult(true, "ok", m, snapStamp, auxStamp, commonPrefix, hasLabelTable);
    } catch (Exception e) {
      return VerificationResult.invalid("verification_error:" + e.getClass().getSimpleName());
    }
  }

  /** Removes a published auxiliary DB and its manifest without touching any snapshot. */
  public static boolean remove(Path auxFile) throws IOException {
    boolean a = Files.deleteIfExists(manifestFileFor(auxFile));
    boolean b = Files.deleteIfExists(auxFile);
    return a || b;
  }

  private static void createSchema(Connection aux, StrategyKind kind, boolean includeTrigram) throws SQLException {
    try (Statement st = aux.createStatement()) {
      st.executeUpdate("CREATE TABLE aux_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID");
      st.executeUpdate("CREATE TABLE iri_local (sep INTEGER NOT NULL, local_lower TEXT NOT NULL, "
          + "concept_id INTEGER NOT NULL, PRIMARY KEY (sep, local_lower, concept_id)) WITHOUT ROWID");

      if (kind == StrategyKind.NARROW_GRAM_POSTINGS || kind == StrategyKind.HYBRID_TIERED) {
        st.executeUpdate("CREATE TABLE gram1 (gram TEXT PRIMARY KEY, df INTEGER NOT NULL, postings BLOB) WITHOUT ROWID");
        st.executeUpdate("CREATE TABLE gram2 (gram TEXT PRIMARY KEY, df INTEGER NOT NULL, postings BLOB) WITHOUT ROWID");
      }
      if (kind == StrategyKind.COMPACT_PREFIX || kind == StrategyKind.HYBRID_TIERED) {
        st.executeUpdate("CREATE TABLE pref_prefix (key_lower TEXT NOT NULL, exact_len INTEGER NOT NULL, "
            + "concept_id INTEGER NOT NULL, PRIMARY KEY (key_lower, exact_len, concept_id)) WITHOUT ROWID");
        st.executeUpdate("CREATE TABLE alt_prefix (key_lower TEXT NOT NULL, exact_len INTEGER NOT NULL, "
            + "concept_id INTEGER NOT NULL, PRIMARY KEY (key_lower, exact_len, concept_id)) WITHOUT ROWID");
      }
      if (kind == StrategyKind.HYBRID_TIERED) {
        st.executeUpdate("CREATE TABLE word12 (word TEXT PRIMARY KEY, df INTEGER NOT NULL, postings BLOB) WITHOUT ROWID");
        st.executeUpdate("CREATE TABLE pref_tier2 (ch1 TEXT NOT NULL, obsolete INTEGER NOT NULL, "
            + "pref_len INTEGER NOT NULL, concept_id INTEGER NOT NULL, has_children INTEGER NOT NULL, "
            + "PRIMARY KEY (ch1, obsolete, pref_len, concept_id)) WITHOUT ROWID");
      }
      if (includeTrigram) {
        st.executeUpdate("CREATE VIRTUAL TABLE label_trigram USING fts5("
            + "body, tokenize='trigram', content='', detail=none, columnsize=0)");
      }
    }
  }

  private static int writePostingTable(Connection aux, String table, String keyCol,
                                       Map<String, DeltaVarintCodec.StreamWriter> map) throws SQLException {
    int stored = 0;
    try (PreparedStatement ps = aux.prepareStatement(
        "INSERT INTO " + table + " (" + keyCol + ", df, postings) VALUES (?, ?, ?)")) {
      int batch = 0;
      for (var entry : map.entrySet()) {
        ps.setString(1, entry.getKey());
        ps.setInt(2, entry.getValue().count());
        byte[] bytes = entry.getValue().toBytesOrNull();
        if (bytes != null) {
          ps.setBytes(3, bytes);
          stored++;
        } else {
          ps.setNull(3, java.sql.Types.BLOB);
        }
        ps.addBatch();
        if ((++batch & 2047) == 0) ps.executeBatch();
      }
      ps.executeBatch();
    }
    return stored;
  }

  private static void writeMeta(Connection aux, Map<String, String> values) throws SQLException {
    try (PreparedStatement ps = aux.prepareStatement("INSERT OR REPLACE INTO aux_meta (key, value) VALUES (?, ?)")) {
      for (var e : values.entrySet()) {
        ps.setString(1, e.getKey());
        ps.setString(2, e.getValue());
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static Map<String, String> readMetaReadOnly(Path auxFile) throws SQLException {
    String url = "jdbc:sqlite:" + auxFile + "?open_mode=" + SQLiteOpenMode.READONLY.flag;
    Map<String, String> out = new HashMap<>();
    try (Connection db = DriverManager.getConnection(url);
         Statement s = db.createStatement();
         ResultSet rs = s.executeQuery("SELECT key, value FROM aux_meta")) {
      while (rs.next()) out.put(rs.getString(1), rs.getString(2));
    }
    return out;
  }

  private static boolean hasTableReadOnly(Path file, String table) throws SQLException {
    String url = "jdbc:sqlite:" + file + "?open_mode=" + SQLiteOpenMode.READONLY.flag;
    try (Connection db = DriverManager.getConnection(url);
         PreparedStatement ps = db.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isPreferredOnly(Connection aux) throws SQLException {
    try (Statement s = aux.createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT NOT EXISTS (SELECT 1 FROM snapshot.label l JOIN snapshot.concept c ON c.id = l.concept_id "
                 + "WHERE l.value IS NOT c.pref_label)")) {
      return rs.next() && rs.getInt(1) == 1;
    }
  }

  private static String readCommonIriPrefix(Connection aux) throws SQLException {
    try (Statement s = aux.createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT (SELECT iri FROM snapshot.concept ORDER BY iri LIMIT 1), "
                 + "(SELECT iri FROM snapshot.concept ORDER BY iri DESC LIMIT 1)")) {
      if (!rs.next() || rs.getString(1) == null) return "";
      String first = rs.getString(1), last = rs.getString(2);
      int n = 0;
      while (n < first.length() && n < last.length() && first.charAt(n) == last.charAt(n)) n++;
      return first.substring(0, n).toLowerCase(Locale.ROOT);
    }
  }

  private static Map<String, Long> measureTableBytes(Connection aux) {
    Map<String, Long> bytes = new LinkedHashMap<>();
    try (Statement s = aux.createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT name, SUM(pgsize) AS total_bytes FROM dbstat GROUP BY name ORDER BY total_bytes DESC")) {
      while (rs.next()) {
        bytes.put(rs.getString(1), rs.getLong(2));
      }
    } catch (SQLException ignore) {
      // dbstat may not be enabled in some SQLite builds; degrade gracefully.
    }
    return bytes;
  }
}
