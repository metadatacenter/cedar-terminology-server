package org.metadatacenter.terms.ingest;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.TagHistory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import static java.util.Objects.requireNonNull;

/** Single-use child process. A stage has its own catalog. Only an exact approval can publish it. */
public final class RefreshCandidate {
  private RefreshCandidate() {}
  record Outcome(String version, String status, String detail, String approval) {}

  public static void main(String[] args) throws Exception {
    // Paths and source identity are supplied by the server. Secrets never enter command arguments.
    Path live = Path.of(args[0]), root = Path.of(args[1]);
    String acronym = args[2], base = args[3], provider = args[4], target = args[5];
    if (!acronym.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*")) throw new IOException("Invalid acronym");
    if (args[6].equals("activate")) {
      activate(live, Path.of(args[7]), root, acronym, base, args[8]);
      return;
    }
    SubmissionSource source = switch (provider) {
      case "bioportal" -> new BioPortalDownloader(requireNonNull(System.getenv("CEDAR_BIOPORTAL_API_KEY")), args[7]);
      case "epa" -> new EpaPfasSource(requireNonNull(System.getenv("CEDAR_COMP_TOX_API_KEY")));
      default -> new DirectUrlSubmissionSource(args[7], args[8], provider);
    };
    Submission sub = provider.equals("bioportal")
        ? source.listSubmissions(acronym).stream().filter(s -> String.valueOf(s.submissionId()).equals(target))
            .findFirst().orElseThrow()
        : source.latestSubmission(acronym);
    Outcome result = stage(live, root, acronym, base, source, sub, target);
    System.out.println(String.join("\t", result.version(), result.status(), result.detail(), result.approval()));
  }

  static Outcome stage(Path live, Path root, String a, String base, SubmissionSource source, Submission sub,
                       String target) throws Exception {
    return stage(live, root, SourceKey.bioPortal(a), base, source, sub, target);
  }

  static Outcome stage(Path live, Path root, SourceKey key, String base, SubmissionSource source, Submission sub,
                       String target) throws Exception {
    Path work = Files.createTempDirectory(root, "stage-");
    try {
      return prepare(live, root, work, key, base, source, sub, target);
    } finally {
      // Only an unfinished private workspace remains here. Reviewed candidates were renamed.
      if (Files.exists(work)) {
        try (var paths = Files.walk(work)) {
          for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
      }
    }
  }

  private static Outcome prepare(Path live, Path root, Path work, SourceKey key, String base,
                                 SubmissionSource source, Submission sub, String target) throws Exception {
    String sys = key.sourceSystem();
    String a = key.acronym();
    Path db = work.resolve("catalog.sqlite");
    IngestJob.IngestResult result;
    try (var stage = CatalogStore.openFile(db.toString())) {
      stage.initSchema();
      result = new IngestJob(source).withSourceSystem(sys).ingestSubmission(stage, a, sub, work.resolve("snapshots"), true);
    }
    String version = result.versionId();
    String hold;
    try (var old = CatalogStore.openForRead(live.toString());
         var stage = CatalogStore.openForRead(db.toString());
         var index = SearchIndexStore.openFile(work.resolve("index.sqlite").toString())) {
      var original = old.resolveLatest(sys, a).orElseThrow();
      var next = stage.resolveLatest(sys, a).orElseThrow();
      if (!base.equals(original.versionId()) ||
          !source.backendId().equals(old.snapshotProvenance(base, sys, a).orElseThrow().backend()))
        throw new IOException("Source changed");
      if (!Set.of("bioportal", "epa").contains(source.backendId()) && !target.equals(next.fileHash()))
        throw new IOException("Release changed during download");
      index.initSchema();
      var outcome = new SearchIndexJob(stage, index).indexOntology(key, true, 0);
      if (!outcome.indexed() || outcome.terms() != result.classCount() || result.classCount() == 0)
        throw new IOException("Incomplete search index");
      try (var snapshot = SnapshotStore.openForRead(next.requireFilePath())) {
        if (!version.equals(snapshot.normalizedContentHash(true))) throw new IOException("Snapshot identity mismatch");
        for (var term : snapshot.allConceptsDetailed().stream().limit(5).toList()) {
          if (!Objects.equals(index.term(sys, a, term.iri()).orElseThrow().prefLabel(), term.prefLabel()))
            throw new IOException("Search label mismatch");
        }
      }
      hold = compatibility(Path.of(original.requireFilePath()), Path.of(next.requireFilePath()));
      if (!identityApproved(old, stage, key, base)) hold = "Ontology identity missing, changed or disputed";
      if (!original.licenseTier().equals(next.licenseTier())) hold = "License changed";
      if (!base.equals(version) && old.resolveVersion(sys, a, version).isPresent()) hold = "Already in history";
    }
    if (hold.isEmpty() && source.backendId().equals("epa") && version.equals(base))
      return new Outcome(version, "Current", "Unchanged", "");
    String id = fingerprint(work, key, base);
    Files.move(work, root.resolve(id), StandardCopyOption.ATOMIC_MOVE);
    return new Outcome(version, hold.isEmpty() ? "Ready" : "Review", hold, hold.isEmpty() ? id : "");
  }

  private static boolean identityApproved(CatalogStore live, CatalogStore candidate, SourceKey key, String base)
      throws SQLException {
    String system = key.sourceSystem(), acronym = key.acronym();
    String iri = candidate.ontologyIri(system, acronym).orElse(null);
    if (iri == null || !SourceOwnership.valid(iri) || !live.ontologyIri(system, acronym).filter(iri::equals).isPresent()
        || SourceOwnership.hasPeer(live, key, iri)) return false;
    var next = candidate.resolveLatest(system, acronym).orElseThrow();
    try (var store = SnapshotStore.openForRead(next.requireFilePath())) {
      var claim = new SourceOwnership.Claim(key, next.versionId(), next.fileHash(),
          store.getMeta("ontology_iri").orElse(null));
      if (!iri.equals(SourceOwnership.assess(claim).iri())) return false;
    }
    return live.snapshotIdentity(system, acronym, base).filter(i -> iri.equals(i.iri())).isPresent()
        && candidate.snapshotIdentity(system, acronym, next.versionId()).filter(i -> iri.equals(i.iri())).isPresent();
  }

  /** Recheck the live claims in the same SQLite transaction that moves the tag and index. */
  private static boolean checkBindings(Connection connection, SourceKey key, String base, String iri)
      throws SQLException {
    boolean frozen;
    try (var st = connection.createStatement();
         var rs = st.executeQuery("SELECT 1 FROM served.sqlite_master WHERE type='table' AND name='snapshot_identity'")) {
      frozen = rs.next();
    }
    String sql = """
        SELECT 1 FROM served.ontology_source s
        WHERE s.source_system=? AND s.acronym=? AND s.iri=?
          AND NOT EXISTS (SELECT 1 FROM served.ontology_source o WHERE o.source_system=s.source_system
            AND o.acronym<>s.acronym AND rtrim(o.iri,'/#')=?)
        """ + (frozen ? """
          AND NOT EXISTS (SELECT 1 FROM served.snapshot_identity i WHERE i.source_system=s.source_system AND
            ((i.acronym<>s.acronym AND rtrim(i.iri,'/#')=?)
              OR (i.acronym=s.acronym AND i.version_id=? AND i.iri IS NOT s.iri)))
        """ : "");
    try (var st = connection.prepareStatement(sql)) {
      st.setString(1, key.sourceSystem());
      st.setString(2, key.acronym());
      st.setString(3, iri);
      for (var id : SourceOwnership.identifiers(key, iri)) {
        st.setString(4, id);
        if (frozen) {
          st.setString(5, id);
          st.setString(6, base);
        }
        try (var rs = st.executeQuery()) {
          if (!rs.next()) throw new SQLException("Source identity changed during activation: " + key);
        }
      }
    }
    return frozen;
  }

  static String compatibility(Path original, Path next) throws SQLException {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + next.toUri() + "?mode=ro")) {
      attach(c, original, "previous");
      try (Statement s = c.createStatement()) {
        // OWLAPI assigns these numbers per JVM. Two parses of identical input can
        // therefore disagree on identity, or match an earlier snapshot by accident.
        if (s.executeQuery("SELECT 1 FROM concept WHERE iri GLOB 'http://org.semanticweb.owlapi/error#*' LIMIT 1").next())
          return "OWLAPI parse-error identifiers";
        if (s.executeQuery("SELECT 1 FROM concept WHERE trim(coalesce(pref_label,''))='' LIMIT 1").next())
          return "Missing preferred labels";
        if (s.executeQuery("SELECT iri FROM previous.concept EXCEPT SELECT iri FROM main.concept LIMIT 1").next())
          return "Removed identifiers";
        if (s.executeQuery("SELECT iri FROM previous.ontology_property EXCEPT SELECT iri FROM main.ontology_property LIMIT 1").next())
          return "Removed properties";
        if (s.executeQuery("""
            SELECT iri FROM previous.concept JOIN previous.definition ON concept.id=definition.concept_id
            EXCEPT SELECT iri FROM main.concept JOIN main.definition ON concept.id=definition.concept_id LIMIT 1
            """).next()) return "Lost definitions";
        if (s.executeQuery("SELECT 1 FROM previous.edge WHERE NOT EXISTS(SELECT 1 FROM main.edge) LIMIT 1").next())
          return "Hierarchy lost";
      }
    }
    return "";
  }

  private static void attach(Connection c, Path path, String alias) throws SQLException {
    try (var p = c.prepareStatement("ATTACH DATABASE ? AS " + alias)) {
      p.setString(1, path.toString());
      p.execute();
    }
  }

  // A stage is made by one ingest. Never take the archive from one event and the map from another.
  private static CatalogStore.IngestEvent candidateEvent(CatalogStore stage, SourceKey key,
      CatalogStore.SnapshotInfo snapshot) throws SQLException, IOException {
    var events = stage.ingestHistory(key.sourceSystem(), key.acronym());
    if (events.size() != 1) throw new IOException("Expected one refresh event for " + key);
    var event = events.get(0);
    if (!"succeeded".equals(event.status()) || !snapshot.versionId().equals(event.versionId())
        || !snapshot.fileHash().equals(event.rawFileHash()) || event.rawFilePath() == null) {
      throw new IOException("Refresh event does not match the selected snapshot for " + key);
    }
    return event;
  }

  static String fingerprint(Path work, SourceKey key, String base) throws Exception {
    Path db = work.resolve("catalog.sqlite");
    try (var stage = CatalogStore.openForRead(db.toString())) {
      var snapshot = stage.resolveLatest(key.sourceSystem(), key.acronym()).orElseThrow();
      var event = candidateEvent(stage, key, snapshot);
      Path archive = Path.of(requireNonNull(event.rawFilePath()));
      List<String> parts = new ArrayList<>(List.of(key.format(), base, IngestJob.sha256(db),
          IngestJob.sha256(Path.of(snapshot.requireFilePath())), IngestJob.sha256(archive)));
      // The imports the extraction archived are part of what is approved. A candidate without any keeps the
      // fingerprint it had before imports were archived.
      for (Path file : capturedImports(archive, snapshot.fileHash())) {
        parts.add(file.getFileName() + ":" + IngestJob.sha256(file));
      }
      var text = String.join("\n", parts);
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }
  }

  static void activate(Path live, Path indexFile, Path root, String a, String base, String approval) throws Exception {
    activate(live, indexFile, root, SourceKey.bioPortal(a), base, approval);
  }

  static void activate(Path live, Path indexFile, Path root, SourceKey key, String base, String approval)
      throws Exception {
    String sys = key.sourceSystem();
    String a = key.acronym();
    if (!approval.matches("[a-f0-9]{64}") || !Files.isRegularFile(indexFile)) throw new IOException("Invalid approval");
    Path work = root.resolve(approval);
    if (!approval.equals(fingerprint(work, key, base))) throw new IOException("Stale or altered candidate");
    Path db = work.resolve("catalog.sqlite");
    try (var stage = CatalogStore.openForRead(db.toString());
         var served = CatalogStore.openForRead(live.toString());
         var index = SearchIndexStore.openFile(indexFile.toString())) {
      if (!index.indexedVersion(sys, a).filter(base::equals).isPresent()) throw new IOException("Index changed");
      var snapshot = stage.resolveLatest(sys, a).orElseThrow();
      if (!identityApproved(served, stage, key, base)) throw new IOException("Disputed source identity: " + key);
      String approvedIri = stage.ontologyIri(sys, a).orElseThrow();
      // A candidate with the served content keeps the served file, whose labels, definitions, notations and
      // presentation can differ from the candidate's: none of them is part of content identity. The index must
      // describe the file that is served, so it is rebuilt from the served catalog, not from the candidate.
      boolean sameContent = base.equals(snapshot.versionId());
      CatalogStore indexed = sameContent ? served : stage;
      // The kept file can lack the notation map this event observed. Refuse before publishing any file: a binding
      // to an absent map makes the release's codes unavailable, and dropping it resolves them under another map.
      var event = candidateEvent(stage, key, snapshot);
      String observedMap = observedNotationMap(db, event.id());
      Path archive = Path.of(requireNonNull(event.rawFilePath()));
      var imports = capturedImports(archive, snapshot.fileHash());
      try (var candidate = SnapshotStore.openForRead(snapshot.requireFilePath())) {
        if (!observedMap.equals(candidate.notationMapDigest())) {
          throw new IOException("Refresh observation does not identify its extracted notation map for " + key);
        }
        requireNotationMap(candidate, observedMap, key);
        String manifest = ImportSession.recordedManifest(candidate);
        if (manifest != null && imports.stream().noneMatch(p -> manifest.equals(p.getFileName().toString()))) {
          throw new IOException("Missing approved import manifest for " + key);
        }
      }
      if (sameContent) {
        try (var held = SnapshotStore.openForRead(served.resolveVersion(sys, a, base).orElseThrow().requireFilePath())) {
          requireNotationMap(held, observedMap, key);
        }
      }
      Path dir = IngestJob.ontologyDirectory(live.resolveSibling("snapshots"), sys, a);
      Path raw = dir.resolve("raw").resolve(archive.getFileName());
      Path file = dir.resolve(approval).resolve(snapshot.versionId() + ".sqlite");
      publishFile(archive, raw);
      // Every archived import is verified again and published before the catalog names the snapshot that reads
      // them, each manifest after the documents it names.
      Path liveImports = raw.resolveSibling(ImportArchive.DIRECTORY);
      for (Path imported : imports) {
        publishFile(imported, liveImports.resolve(imported.getFileName()));
      }
      if (!sameContent) {
        publishFile(Path.of(snapshot.requireFilePath()), file);
        try (var published = SnapshotStore.openForRead(file.toString())) {
          requireNotationMap(published, observedMap, key);
        }
      }
      var result = new SearchIndexJob(indexed, index).indexOntology(key, true, 0, connection -> {
        attach(connection, live, "served");
        attach(connection, db, "candidate");
        // SQLite's super-journal makes the tag, provenance and both search lanes one commit.
        try (Statement s = connection.createStatement()) {
          for (String schema : List.of("main","served")) {
            if (!"delete".equalsIgnoreCase(s.executeQuery("PRAGMA " + schema + ".journal_mode").getString(1))
                || s.executeQuery("PRAGMA " + schema + ".synchronous").getInt(1) < 2)
              throw new SQLException("Publication requires DELETE journal and FULL synchronization");
          }
        }
        boolean freeze = checkBindings(connection, key, base, approvedIri);
        Path parent = requireNonNull(live.toAbsolutePath().getParent());
        if (!sameContent) {
          one(connection, """
              INSERT INTO served.snapshot(version_id,source_system,acronym,declared_version,released_at,ingested_at,format,
                hierarchy_status,class_count,edge_count,file_path,file_hash,license_tier,backend,submission_id,source_date)
              SELECT version_id,source_system,acronym,declared_version,released_at,ingested_at,format,hierarchy_status,
                class_count,edge_count,?,file_hash,license_tier,backend,submission_id,source_date
              FROM candidate.snapshot WHERE source_system=? AND acronym=?
              """, parent.relativize(file).toString(), sys, a);
          if (freeze) {
            one(connection, """
                INSERT INTO served.snapshot_identity(source_system,acronym,version_id,name,iri,raw_namespace)
                SELECT source_system,acronym,?,coalesce(name,acronym),iri,raw_namespace
                FROM served.ontology_source WHERE source_system=? AND acronym=? AND iri=?
                """, snapshot.versionId(), sys, a, approvedIri);
          }
        }
        one(connection, """
            INSERT INTO served.ingest_event(id,source_system,acronym,version_id,kind,status,backend,submission_id,
              declared_version,released_at,source_date,started_at,retrieved_at,completed_at,raw_file_path,raw_file_hash,
              error_type)
            SELECT id,source_system,acronym,version_id,kind,status,backend,submission_id,declared_version,released_at,
              source_date,started_at,retrieved_at,completed_at,?,raw_file_hash,error_type
            FROM candidate.ingest_event WHERE source_system=? AND acronym=? AND status='succeeded'
            """, parent.relativize(raw).toString(), sys, a);
        // CatalogStore creates this table with the first binding, so an older served catalog can lack it.
        try (Statement s = connection.createStatement()) {
          s.executeUpdate("""
              CREATE TABLE IF NOT EXISTS served.ingest_event_mapping (
                event_id TEXT PRIMARY KEY NOT NULL,
                notation_map_digest TEXT NOT NULL
              )""");
        }
        one(connection, """
            INSERT INTO served.ingest_event_mapping(event_id,notation_map_digest)
            SELECT e.id,m.notation_map_digest
            FROM candidate.ingest_event e JOIN candidate.ingest_event_mapping m ON m.event_id=e.id
            WHERE e.source_system=? AND e.acronym=? AND e.status='succeeded' AND m.notation_map_digest=?
            """, sys, a, observedMap);
        one(connection, "UPDATE served.version_tag SET version_id=? WHERE source_system=? AND acronym=? AND tag='latest' AND version_id=?",
            snapshot.versionId(), sys, a, base);
        // The candidate's own history describes its private catalog. Only this move happened in the served one.
        TagHistory.record(connection, "served", key, CatalogStore.TAG_LATEST, base, snapshot.versionId(),
            TagHistory.Reason.REFRESH_ACTIVATION);
      });
      if (!result.indexed()) throw new IOException("Index publication skipped");
    }
  }

  // Older served catalogs remain readable. An unbound stage must be built again, even for an
  // empty map: the release resolver otherwise silently falls back to the held snapshot's codes.
  private static String observedNotationMap(Path db, String eventId) throws SQLException, IOException {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + db.toUri() + "?mode=ro")) {
      try (var st = c.createStatement();
           var rs = st.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='ingest_event_mapping'")) {
        if (!rs.next()) throw new IOException("Refresh candidate lacks event mappings");
      }
      try (var st = c.prepareStatement("SELECT notation_map_digest FROM ingest_event_mapping WHERE event_id=?")) {
        st.setString(1, eventId);
        try (var rs = st.executeQuery()) {
          if (!rs.next()) throw new IOException("Refresh event lacks a notation map");
          String digest = rs.getString(1);
          if (digest == null || rs.next()) throw new IOException("Invalid refresh event mapping");
          return digest;
        }
      }
    }
  }

  /**
   * Refuses a held snapshot that lacks an intact notation map with {@code digest}. Code resolution finds an observed
   * map among the current and archived records, so only those count here.
   */
  private static void requireNotationMap(SnapshotStore store, String digest, SourceKey key) throws IOException, SQLException {
    for (var map : store.notationMaps()) {
      if (!digest.equals(map.digest())) continue;
      var rows = store.notationMap(digest);
      if (rows.isPresent() && rows.get().size() == map.entries() && digest.equals(
          SnapshotStore.digestNotationMap(map.captured(), map.caseSensitive(), rows.get()))) return;
      throw new IOException("Damaged notation map " + digest + " in the held snapshot of " + key);
    }
    throw new IOException("The held snapshot of " + key + " has no notation map " + digest);
  }

  /** The verified files the candidate's extraction archived beside its download {@code archive}. */
  static List<Path> capturedImports(Path archive, String rawFileHash) throws IOException {
    Path rawDir = archive.toAbsolutePath().getParent();
    return rawDir == null ? List.of() : new ImportArchive(rawDir).verifiedCapture(rawFileHash);
  }

  private static void one(Connection c, String sql, String... values) throws SQLException {
    try (var p = c.prepareStatement(sql)) {
      for (int i=0; i<values.length; i++) p.setString(i+1, values[i]);
      if (p.executeUpdate()!=1) throw new SQLException("Unexpected catalog state");
    }
  }

  private static void publishFile(Path source, Path target) throws IOException {
    Files.createDirectories(target.getParent());
    // A candidate is operator-reviewable. Its inode must never become a mutable alias of a served file.
    Path tmp = Files.createTempFile(target.getParent(), ".publish-", ".tmp");
    try {
      Files.copy(source,tmp,StandardCopyOption.REPLACE_EXISTING);
      try (var file = java.nio.channels.FileChannel.open(tmp,StandardOpenOption.WRITE)) {
        file.force(true);
      }
      Files.createLink(target,tmp);
    } catch (FileAlreadyExistsException existing) {
      if (Files.mismatch(source,target)!=-1) throw existing;
    } finally {
      Files.deleteIfExists(tmp);
    }
  }
}
