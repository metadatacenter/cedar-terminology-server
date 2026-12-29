package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.TagHistory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Ingests {@code CodeSystem-*.json} resources from HL7/FHIR NPM {@code .tgz} packages into the
 * local {@link CatalogStore} under {@code source_system = "fhir"} and {@code backend = "fhir"}.
 *
 * <p>Uses a lightweight stdlib POSIX ustar/PAX/GNU-longname tar reader over {@link GZIPInputStream}
 * with zero extra external dependencies.
 */
public final class FhirPackageCodeSystemIngestor {

  private static final Logger log = LoggerFactory.getLogger(FhirPackageCodeSystemIngestor.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int TAR_BLOCK = 512;
  private static final String REGISTRY_RESOURCE = "/org/metadatacenter/terms/codesystem/registry.json";

  private record CuratedTarget(String sourceSystem, String acronym, String authority) {}
  private static final Map<String, CuratedTarget> CURATED_BY_CANONICAL = loadCuratedTargets();

  public record SingleFileReport(
      String sourceSystem,
      String acronym,
      String canonicalUrl,
      String versionId,
      int conceptCount,
      int edgeCount,
      boolean reused) {}

  private final CatalogStore catalog;
  private final Path snapshotDir;
  private final boolean includeExamples;
  private final boolean setLatest;

  public record Report(
      String packageName,
      @Nullable String packageVersion,
      int scannedCodeSystems,
      int ingested,
      int reused,
      int skipped,
      int failed,
      List<String> slugs) {}

  public FhirPackageCodeSystemIngestor(
      CatalogStore catalog, Path snapshotDir, boolean includeExamples, boolean setLatest) {
    this.catalog = catalog;
    this.snapshotDir = snapshotDir;
    this.includeExamples = includeExamples;
    this.setLatest = setLatest;
  }

  public Report ingestPackage(Path tgzPath) throws IOException, SQLException {
    String packageName = tgzPath.getFileName().toString();
    String packageVersion = null;
    Map<String, byte[]> codeSystemEntries = new LinkedHashMap<>();

    try (InputStream fis = new BufferedInputStream(Files.newInputStream(tgzPath));
         InputStream gzis = new GZIPInputStream(fis)) {
      readTarEntries(gzis, (entryName, content) -> {
        String normalized = entryName.startsWith("./") ? entryName.substring(2) : entryName;
        String baseName = normalized.contains("/")
            ? normalized.substring(normalized.lastIndexOf('/') + 1) : normalized;
        if ("package.json".equals(baseName) && (normalized.equals("package.json") || normalized.equals("package/package.json"))) {
          codeSystemEntries.put("__package.json__", content);
        } else if (baseName.startsWith("CodeSystem-") && baseName.endsWith(".json")) {
          codeSystemEntries.put(normalized, content);
        }
      });
    }

    byte[] pkgBytes = codeSystemEntries.remove("__package.json__");
    if (pkgBytes != null) {
      JsonNode pkg = JSON.readTree(pkgBytes);
      if (pkg.path("name").isTextual() && !pkg.path("name").asText().isBlank()) {
        packageName = pkg.path("name").asText().trim();
      }
      if (pkg.path("version").isTextual() && !pkg.path("version").asText().isBlank()) {
        packageVersion = pkg.path("version").asText().trim();
      }
    }

    int[] counts = new int[5]; // scanned, ingested, reused, skipped, failed
    Set<String> slugs = new LinkedHashSet<>();
    final String finalPackageName = packageName;
    final String finalPackageVersion = packageVersion;

    catalog.inTransaction(() -> {
      for (Map.Entry<String, byte[]> entry : codeSystemEntries.entrySet()) {
        counts[0]++;
        String entryName = entry.getKey();
        byte[] payload = entry.getValue();
        try {
          IngestOneResult outcome = ingestOne(payload, finalPackageName, finalPackageVersion, entryName);
          if (outcome == null) {
            counts[3]++;
          } else {
            slugs.add(outcome.slug());
            if (outcome.reused()) {
              counts[2]++;
            } else {
              counts[1]++;
            }
          }
        } catch (Exception e) {
          counts[4]++;
          log.warn("Failed to ingest FHIR CodeSystem {} from {}@{}: {}",
              entryName, finalPackageName, finalPackageVersion, e.getMessage());
        }
      }
    });

    log.info("FHIR package {}@{}: scanned={}, ingested={}, reused={}, skipped={}, failed={}",
        packageName, packageVersion, counts[0], counts[1], counts[2], counts[3], counts[4]);
    return new Report(packageName, packageVersion, counts[0], counts[1], counts[2], counts[3], counts[4], List.copyOf(slugs));
  }

  /**
   * Ingests a single standalone FHIR {@code CodeSystem} JSON file. When {@code sourceSystemOverride}
   * is supplied (for example {@code "external"}) and {@code acronymOverride} is omitted, the
   * canonical URL is matched against the curated CodeSystem registry to select its authoritative
   * acronym and authority label automatically.
   */
  public SingleFileReport ingestCodeSystemFile(
      Path jsonPath, @Nullable String sourceSystemOverride, @Nullable String acronymOverride)
      throws IOException, SQLException {
    byte[] payload = Files.readAllBytes(jsonPath);
    JsonNode root = JSON.readTree(payload);
    String rawUrl = root.path("url").isTextual() ? root.get("url").asText().trim() : "";
    String canonicalUrl = FhirCodeSystemExtractor.stripInlineVersion(rawUrl);
    CuratedTarget curated = CURATED_BY_CANONICAL.get(canonicalUrl);
    String targetSystem = (sourceSystemOverride != null && !sourceSystemOverride.isBlank())
        ? sourceSystemOverride.trim().toLowerCase(java.util.Locale.ROOT)
        : (curated != null ? curated.sourceSystem() : FhirCodeSystemExtractor.SOURCE_SYSTEM);
    String targetAcronym = (acronymOverride != null && !acronymOverride.isBlank())
        ? acronymOverride.trim()
        : (curated != null && curated.sourceSystem().equals(targetSystem) ? curated.acronym() : null);
    String authorityLabel = curated != null ? curated.authority() : null;
    String backend = FhirCodeSystemExtractor.SOURCE_SYSTEM.equals(targetSystem)
        ? FhirCodeSystemExtractor.BACKEND : "external-codesystem";
    String fileName = jsonPath.getFileName() != null ? jsonPath.getFileName().toString() : jsonPath.toString();

    IngestOneResult[] resultRef = new IngestOneResult[1];
    IOException[] ioErr = new IOException[1];
    catalog.inTransaction(() -> {
      try {
        resultRef[0] = ingestOne(
            payload, "file", null, fileName, targetSystem, targetAcronym, authorityLabel, backend);
      } catch (IOException e) {
        ioErr[0] = e;
      }
    });
    if (ioErr[0] != null) {
      throw ioErr[0];
    }
    IngestOneResult outcome = resultRef[0];
    if (outcome == null) {
      throw new IllegalArgumentException("File is not an extractable FHIR CodeSystem: " + jsonPath);
    }
    return new SingleFileReport(targetSystem, outcome.slug(), outcome.canonicalUrl(),
        outcome.versionId(), outcome.conceptCount(), outcome.edgeCount(), outcome.reused());
  }

  private record IngestOneResult(String slug, String canonicalUrl, String versionId, int conceptCount, int edgeCount, boolean reused) {}

  private @Nullable IngestOneResult ingestOne(
      byte[] payload, String packageName, @Nullable String packageVersion, String entryName)
      throws IOException, SQLException {
    return ingestOne(payload, packageName, packageVersion, entryName,
        FhirCodeSystemExtractor.SOURCE_SYSTEM, null, null, FhirCodeSystemExtractor.BACKEND);
  }

  private @Nullable IngestOneResult ingestOne(
      byte[] payload,
      String packageName,
      @Nullable String packageVersion,
      String entryName,
      String targetSourceSystem,
      @Nullable String acronymOverride,
      @Nullable String authorityLabelOverride,
      String backend)
      throws IOException, SQLException {
    JsonNode root = JSON.readTree(payload);
    if (!FhirCodeSystemExtractor.mayExtract(root, includeExamples)) {
      return null;
    }
    Path tempFile = Files.createTempFile("fhir-cs-", ".sqlite");
    try {
      @SuppressWarnings("unchecked")
      Optional<FhirCodeSystemExtractor.Extracted>[] extractedRef = new Optional[] {Optional.empty()};
      @SuppressWarnings("unchecked")
      List<SnapshotStore.NotationRow>[] notationsRef = new List[] {List.of()};
      boolean[] capturedRef = new boolean[1];
      Boolean[] caseSensitiveRef = new Boolean[1];
      String[] digestRef = new String[1];
      try (SnapshotStore store = SnapshotStore.openStagingFile(tempFile.toString())) {
        store.inTransaction(() -> {
          store.initSchema();
          extractedRef[0] = FhirCodeSystemExtractor.extract(
              root, store, includeExamples, targetSourceSystem, authorityLabelOverride);
          if (extractedRef[0].isPresent()) {
            notationsRef[0] = store.allNotations();
            capturedRef[0] = store.notationsCaptured();
            caseSensitiveRef[0] = store.codeCaseSensitive();
            digestRef[0] = store.notationMapDigest();
          }
        });
      }
      Optional<FhirCodeSystemExtractor.Extracted> extractedOpt = extractedRef[0];
      List<SnapshotStore.NotationRow> observedNotations = notationsRef[0];
      boolean observedCaptured = capturedRef[0];
      Boolean observedCaseSensitive = caseSensitiveRef[0];
      String observedNotationDigest = digestRef[0];
      if (extractedOpt.isEmpty()) {
        return null;
      }
      FhirCodeSystemExtractor.Extracted ex = extractedOpt.get();
      String targetAcronym = (acronymOverride != null && !acronymOverride.isBlank()) ? acronymOverride : ex.slug();
      Path targetDir = snapshotDir.resolve(targetSourceSystem).resolve(targetAcronym);
      Files.createDirectories(targetDir);
      Path finalPath = targetDir.resolve(ex.versionId() + ".sqlite");
      String now = Instant.now().toString();
      String rawHash = sha256Hex(payload);
      // A release already held keeps the file first published for it so its base content, current notation table
      // and indexed terms remain stable. When a subsequent publisher release with identical normalized content
      // carries a different caseSensitive policy or notation map, archive that map inside the held snapshot and
      // bind the release event to its digest so both observations resolve under their actual code policies.
      Optional<CatalogStore.SnapshotInfo> held = catalog.resolveVersion(
          targetSourceSystem, targetAcronym, ex.versionId());
      boolean alreadyHeld = held.isPresent();
      if (alreadyHeld) {
        String heldPath = held.get().requireFilePath();
        Path heldFile = catalog.baseDir().map(b -> b.resolve(heldPath)).orElse(Path.of(heldPath));
        if (!Files.isRegularFile(heldFile)) {
          throw new IOException("Held snapshot file is missing; restore it before ingesting " + targetAcronym);
        }
        boolean needsArchive;
        try (SnapshotStore heldRead = SnapshotStore.openForRead(heldFile.toString())) {
          needsArchive = observedNotationDigest != null
              && !observedNotationDigest.equals(heldRead.notationMapDigest())
              && heldRead.notationMap(observedNotationDigest).isEmpty();
        }
        if (needsArchive) {
          try (SnapshotStore heldWrite = SnapshotStore.openFile(heldFile.toString())) {
            observedNotationDigest = heldWrite.archiveNotationMap(
                observedNotations, observedCaptured, observedCaseSensitive, "fhir-extract:" + rawHash, now);
          }
        }
      } else {
        try {
          Files.move(tempFile, finalPath);
        } catch (java.nio.file.FileAlreadyExistsException collision) {
          // A file another catalog may serve already has this name. Publish beside it rather than over it.
          finalPath = Files.createDirectory(targetDir.resolve(java.util.UUID.randomUUID().toString()))
              .resolve(finalPath.getFileName());
          Files.move(tempFile, finalPath);
        }
      }

      final Path recordedPath = finalPath;
      final String recordedDigest = observedNotationDigest;
      catalog.inTransaction(() -> {
        catalog.upsertOntology(new CatalogStore.OntologyInfo(
            targetSourceSystem, targetAcronym, ex.name(), ex.canonicalUrl(),
            FhirCodeSystemExtractor.FORMAT));
        catalog.setOntologyIri(targetSourceSystem, targetAcronym, ex.canonicalUrl(), null);
        catalog.addSnapshot(new CatalogStore.SnapshotInfo(
            ex.versionId(), targetAcronym, ex.declaredVersion(), ex.releasedAt(), now,
            FhirCodeSystemExtractor.FORMAT, ex.hierarchyStatus(), ex.conceptCount(), ex.edgeCount(),
            recordedPath.toString(), rawHash, "open", targetSourceSystem));
        catalog.setSnapshotBackend(ex.versionId(), targetSourceSystem, targetAcronym, backend);
        if (catalog.snapshotIdentity(targetSourceSystem, targetAcronym, ex.versionId()).isEmpty()) {
          catalog.recordSnapshotIdentity(targetSourceSystem, targetAcronym, ex.versionId(),
              new CatalogStore.SnapshotIdentity(ex.name(), ex.canonicalUrl(), null));
        }

        if (setLatest || catalog.resolveLatest(targetSourceSystem, targetAcronym).isEmpty()) {
          catalog.setTag(targetSourceSystem, targetAcronym, CatalogStore.TAG_LATEST, ex.versionId(),
              TagHistory.Reason.INGEST);
        }

        String sourceRef = packageVersion == null
            ? "fhir-package:" + packageName + "/" + entryName
            : "fhir-package:" + packageName + "@" + packageVersion + "/" + entryName;
        String eventId = java.util.UUID.randomUUID().toString();
        catalog.recordIngestEvent(new CatalogStore.IngestEvent(
            eventId,
            targetAcronym,
            ex.versionId(),
            "ingest",
            "succeeded",
            backend,
            null,
            ex.declaredVersion(),
            ex.releasedAt(),
            ex.releasedAt(),
            now,
            now,
            now,
            sourceRef,
            rawHash,
            null,
            targetSourceSystem));
        if (recordedDigest != null) {
          catalog.recordEventNotationMap(eventId, recordedDigest);
        }
      });

      return new IngestOneResult(targetAcronym, ex.canonicalUrl(), ex.versionId(), ex.conceptCount(), ex.edgeCount(), alreadyHeld);
    } finally {
      Files.deleteIfExists(tempFile);
    }
  }

  private static Map<String, CuratedTarget> loadCuratedTargets() {
    Map<String, CuratedTarget> map = new LinkedHashMap<>();
    try (InputStream in = FhirPackageCodeSystemIngestor.class.getResourceAsStream(REGISTRY_RESOURCE)) {
      if (in == null) {
        return Map.of();
      }
      JsonNode root = JSON.readTree(in);
      for (JsonNode e : root.path("entries")) {
        String canonical = e.path("canonicalSystem").asText("");
        String sys = e.path("sourceSystem").asText("");
        String acr = e.path("sourceAcronym").asText("");
        String auth = e.path("authority").asText("");
        if (!canonical.isBlank() && !sys.isBlank() && !acr.isBlank()) {
          CuratedTarget target = new CuratedTarget(sys, acr, auth);
          map.put(canonical, target);
          for (JsonNode alias : e.path("aliases")) {
            if (alias.isTextual() && !alias.asText().isBlank()) {
              map.putIfAbsent(alias.asText(), target);
            }
          }
        }
      }
    } catch (IOException e) {
      log.warn("Could not read curated CodeSystem registry from {}: {}", REGISTRY_RESOURCE, e.getMessage());
    }
    return Map.copyOf(map);
  }

  /* ----------------------------------------------------------------------------------------------
   * Minimal POSIX ustar / PAX / GNU-longname TAR reader
   * ------------------------------------------------------------------------------------------- */

  @FunctionalInterface
  interface TarEntryConsumer {
    void accept(String name, byte[] content) throws IOException;
  }

  static void readTarEntries(InputStream in, TarEntryConsumer consumer) throws IOException {
    byte[] header = new byte[TAR_BLOCK];
    String nextLongName = null;
    while (true) {
      int read = readFully(in, header, 0, TAR_BLOCK);
      if (read == 0 || isAllZero(header)) {
        break;
      }
      if (read < TAR_BLOCK) {
        throw new EOFException("Truncated tar header block (" + read + " bytes)");
      }

      byte typeFlag = header[156];
      long size = parseOctalOrBase256(header, 124, 12);
      String name = nextLongName != null ? nextLongName : parseTarName(header);
      nextLongName = null;

      byte[] content = size > 0 ? readExact(in, size) : new byte[0];
      long padding = (TAR_BLOCK - (size % TAR_BLOCK)) % TAR_BLOCK;
      if (padding > 0) {
        skipExact(in, padding);
      }

      if (typeFlag == 'L') {
        // GNU tar LongLink filename for the immediately following entry
        nextLongName = trimNulls(new String(content, StandardCharsets.UTF_8));
      } else if (typeFlag == 'x' || typeFlag == 'g') {
        // PAX extended header: extract 'path=' override if present
        String paxPath = parsePaxPath(content);
        if (paxPath != null && typeFlag == 'x') {
          nextLongName = paxPath;
        }
      } else if (typeFlag == 0 || typeFlag == '0') {
        consumer.accept(name, content);
      }
    }
  }

  private static String parseTarName(byte[] header) {
    String name = readNullTerminated(header, 0, 100);
    String prefix = readNullTerminated(header, 345, 155);
    return prefix.isEmpty() ? name : prefix + "/" + name;
  }

  private static String readNullTerminated(byte[] buf, int offset, int maxLen) {
    int end = offset;
    int limit = offset + maxLen;
    while (end < limit && buf[end] != 0) {
      end++;
    }
    return new String(buf, offset, end - offset, StandardCharsets.UTF_8);
  }

  private static String trimNulls(String s) {
    int end = s.length();
    while (end > 0 && s.charAt(end - 1) == 0) {
      end--;
    }
    return s.substring(0, end);
  }

  private static @Nullable String parsePaxPath(byte[] paxBytes) {
    String text = new String(paxBytes, StandardCharsets.UTF_8);
    int pos = 0;
    while (pos < text.length()) {
      int sp = text.indexOf(' ', pos);
      if (sp < 0) break;
      int len;
      try {
        len = Integer.parseInt(text.substring(pos, sp));
      } catch (NumberFormatException e) {
        break;
      }
      if (len <= 0 || pos + len > text.length()) break;
      String record = text.substring(sp + 1, pos + len);
      if (record.endsWith("\n")) {
        record = record.substring(0, record.length() - 1);
      }
      if (record.startsWith("path=")) {
        return record.substring(5);
      }
      pos += len;
    }
    return null;
  }

  private static long parseOctalOrBase256(byte[] buf, int offset, int len) {
    if ((buf[offset] & 0x80) != 0) {
      long val = 0;
      for (int i = 1; i < len; i++) {
        val = (val << 8) | (buf[offset + i] & 0xffL);
      }
      return val;
    }
    long val = 0;
    int end = offset + len;
    int i = offset;
    while (i < end && (buf[i] == ' ' || buf[i] == 0)) i++;
    while (i < end && buf[i] >= '0' && buf[i] <= '7') {
      val = (val << 3) + (buf[i] - '0');
      i++;
    }
    return val;
  }

  private static boolean isAllZero(byte[] buf) {
    for (byte b : buf) {
      if (b != 0) return false;
    }
    return true;
  }

  private static int readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
    int total = 0;
    while (total < len) {
      int n = in.read(buf, off + total, len - total);
      if (n < 0) break;
      total += n;
    }
    return total;
  }

  private static byte[] readExact(InputStream in, long size) throws IOException {
    if (size > Integer.MAX_VALUE) {
      throw new IOException("Tar entry exceeds maximum supported size: " + size);
    }
    int len = (int) size;
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(len, 65536));
    byte[] buf = new byte[8192];
    int remaining = len;
    while (remaining > 0) {
      int n = in.read(buf, 0, Math.min(buf.length, remaining));
      if (n < 0) throw new EOFException("Unexpected EOF inside tar entry");
      out.write(buf, 0, n);
      remaining -= n;
    }
    return out.toByteArray();
  }

  private static void skipExact(InputStream in, long bytes) throws IOException {
    long remaining = bytes;
    byte[] scratch = new byte[512];
    while (remaining > 0) {
      int n = in.read(scratch, 0, (int) Math.min(scratch.length, remaining));
      if (n < 0) throw new EOFException("Unexpected EOF while skipping tar padding");
      remaining -= n;
    }
  }

  private static String sha256Hex(byte[] data) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(md.digest(data));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
