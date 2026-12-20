package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CanonicalFrames;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * The imports an extraction fetched, kept beside the download they were fetched for, so that the download can be
 * extracted again without the network.
 *
 * <p>Layout, under a source's {@code raw/} directory, beside the retained downloads named by their SHA-256:
 * <pre>
 * raw/&lt;fileHash&gt;.gz | .raw                            the retained download ({@link IngestJob#retainByHash})
 * raw/imports/&lt;sha256&gt;.gz                              one fetched import document, gzip-compressed, named by the
 *                                                         SHA-256 of its uncompressed bytes
 * raw/imports/&lt;fileHash&gt;-&lt;manifestSha256&gt;.json          one import manifest of the download with that fileHash,
 *                                                         named by the SHA-256 of its own bytes
 * </pre>
 * A document fetched for two downloads, or twice, is stored once. A download extracted twice while the web changed
 * has two manifests, and each snapshot names the one it was extracted with in {@code extraction_imports}, so neither
 * replay can read the other's imports. Everything is written to a temporary file in the same directory and moved
 * into place, so a reader never sees a partial file.
 *
 * <p>A manifest ({@value #MANIFEST_FORMAT}) records the download's {@code rawFileHash}; every fetched import, sorted
 * by {@code requestedIri}, with {@code finalUrl} after redirects, {@code sha256}, {@code bytes}, {@code contentType}
 * and {@code fetchedAt}; every import that could not be fetched, with its {@code reason}; and every import the
 * download's own archive supplied ({@code bundled}), with the member that supplied it. A replay reads only what a
 * manifest names, checks each document against its {@code sha256} before using it, and answers every other import as
 * missing.
 */
final class ImportArchive {

  /** The manifest format. */
  static final String MANIFEST_FORMAT = "CEDAR-import-manifest-v1";

  /** The directory, under a source's {@code raw/}, holding fetched imports and their manifests. */
  static final String DIRECTORY = "imports";

  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern MANIFEST_NAME = Pattern.compile("([0-9a-f]{64})-([0-9a-f]{64})\\.json");
  private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  /** An import that was fetched. */
  record FetchedImport(String requestedIri, String finalUrl, String sha256, long bytes, @Nullable String contentType,
                       String fetchedAt) {}

  /** An import that could not be fetched, and why. */
  record MissingImport(String requestedIri, String reason) {}

  /** An import the download's own archive supplied. */
  record BundledImport(String requestedIri, String member, String sha256) {}

  /**
   * A manifest, with the name it is stored under. The empty manifest of a capture that needed no import beyond the
   * download's own archive is never stored, and has no name ({@link #none}).
   */
  record Manifest(String rawFileHash, List<FetchedImport> fetched, List<MissingImport> missing,
                  List<BundledImport> bundled, @Nullable String name) {

    /** The manifest of a capture of {@code rawFileHash} that fetched nothing and found nothing missing. */
    static Manifest none(String rawFileHash) {
      return new Manifest(rawFileHash, List.of(), List.of(), List.of(), null);
    }

    @Nullable FetchedImport fetched(String requestedIri) {
      for (FetchedImport f : fetched) {
        if (f.requestedIri().equals(requestedIri)) return f;
      }
      return null;
    }

    @Nullable MissingImport missing(String requestedIri) {
      for (MissingImport m : missing) {
        if (m.requestedIri().equals(requestedIri)) return m;
      }
      return null;
    }
  }

  private final Path directory;

  /** The import archive of the source whose retained downloads are in {@code rawDir}. */
  ImportArchive(Path rawDir) {
    this.directory = rawDir.resolve(DIRECTORY);
  }

  Path directory() {
    return directory;
  }

  /** The archived file of the document with this SHA-256. */
  Path document(String sha256) {
    if (!SHA256.matcher(sha256).matches()) throw new IllegalArgumentException("Not a SHA-256: " + sha256);
    return directory.resolve(sha256 + ".gz");
  }

  /**
   * Keeps the fetched document {@code file}, whose bytes hash to {@code sha256}, as {@code <sha256>.gz}. An archived
   * file already holding those bytes is kept; one holding other bytes is replaced.
   */
  Path keep(Path file, String sha256) throws IOException {
    Files.createDirectories(directory);
    Path target = document(sha256);
    if (Files.isRegularFile(target) && sha256.equals(sha256OfGzip(target))) {
      return target;
    }
    Path temp = Files.createTempFile(directory, ".keep-", ".gz.tmp");
    try {
      MessageDigest digest = CanonicalFrames.sha256();
      try (InputStream in = Files.newInputStream(file);
           OutputStream out = new GZIPOutputStream(Files.newOutputStream(temp))) {
        byte[] buffer = new byte[1 << 16];
        for (int n; (n = in.read(buffer)) != -1; ) {
          digest.update(buffer, 0, n);
          out.write(buffer, 0, n);
        }
      }
      if (!sha256.equals(CanonicalFrames.hex(digest.digest()))) {
        throw new IOException("Fetched import changed before it was archived: " + sha256);
      }
      force(temp);
      move(temp, target, true);
      return target;
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  /**
   * Expands the archived document {@code sha256} into a new file in {@code workDir}, checking as it goes that its
   * bytes hash to {@code sha256} and number {@code bytes}.
   *
   * @throws IOException when the archived file is missing, unreadable or holds other bytes; the partial file is
   *                     removed
   */
  Path expandVerified(String sha256, long bytes, Path workDir) throws IOException {
    Path archived = document(sha256);
    if (!Files.isRegularFile(archived)) {
      throw new IOException("Archived import " + sha256 + " is missing");
    }
    Path out = Files.createTempFile(workDir, ".import-", ".doc");
    try {
      MessageDigest digest = CanonicalFrames.sha256();
      long total = 0;
      try (InputStream in = new GZIPInputStream(Files.newInputStream(archived));
           OutputStream sink = Files.newOutputStream(out)) {
        byte[] buffer = new byte[1 << 16];
        for (int n; (n = in.read(buffer)) != -1; ) {
          digest.update(buffer, 0, n);
          sink.write(buffer, 0, n);
          total += n;
        }
      }
      String actual = CanonicalFrames.hex(digest.digest());
      if (!sha256.equals(actual) || total != bytes) {
        throw new IOException("Archived import " + sha256 + " holds other bytes (" + actual + ", " + total + " bytes)");
      }
      return out;
    } catch (IOException e) {
      Files.deleteIfExists(out);
      throw e instanceof java.util.zip.ZipException
          ? new IOException("Archived import " + sha256 + " is not a gzip file", e) : e;
    }
  }

  /** Writes a manifest and returns it with the name it is stored under. */
  Manifest write(String rawFileHash, List<FetchedImport> fetched, List<MissingImport> missing,
                 List<BundledImport> bundled) throws IOException {
    if (!SHA256.matcher(rawFileHash).matches()) throw new IllegalArgumentException("Not a SHA-256: " + rawFileHash);
    List<FetchedImport> f = new ArrayList<>(fetched);
    f.sort(Comparator.comparing(FetchedImport::requestedIri));
    List<MissingImport> m = new ArrayList<>(missing);
    m.sort(Comparator.comparing(MissingImport::requestedIri));
    List<BundledImport> b = new ArrayList<>(bundled);
    b.sort(Comparator.comparing(BundledImport::requestedIri));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("format", MANIFEST_FORMAT);
    body.put("rawFileHash", rawFileHash);
    List<Map<String, Object>> fetchedRows = new ArrayList<>();
    for (FetchedImport row : f) {
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("requestedIri", row.requestedIri());
      r.put("finalUrl", row.finalUrl());
      r.put("sha256", row.sha256());
      r.put("bytes", row.bytes());
      r.put("contentType", row.contentType());
      r.put("fetchedAt", row.fetchedAt());
      fetchedRows.add(r);
    }
    body.put("fetched", fetchedRows);
    List<Map<String, Object>> missingRows = new ArrayList<>();
    for (MissingImport row : m) {
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("requestedIri", row.requestedIri());
      r.put("reason", row.reason());
      missingRows.add(r);
    }
    body.put("missing", missingRows);
    List<Map<String, Object>> bundledRows = new ArrayList<>();
    for (BundledImport row : b) {
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("requestedIri", row.requestedIri());
      r.put("member", row.member());
      r.put("sha256", row.sha256());
      bundledRows.add(r);
    }
    body.put("bundled", bundledRows);
    byte[] bytes = JSON.writeValueAsBytes(body);
    MessageDigest digest = CanonicalFrames.sha256();
    String sha = CanonicalFrames.hex(digest.digest(bytes));
    String name = rawFileHash + "-" + sha + ".json";
    Files.createDirectories(directory);
    Path target = directory.resolve(name);
    if (!Files.isRegularFile(target)) {
      Path temp = Files.createTempFile(directory, ".manifest-", ".json.tmp");
      try {
        Files.write(temp, bytes);
        force(temp);
        move(temp, target, false);
      } finally {
        Files.deleteIfExists(temp);
      }
    }
    return new Manifest(rawFileHash, List.copyOf(f), List.copyOf(m), List.copyOf(b), name);
  }

  /**
   * Reads the manifest stored under {@code name}, checking that its bytes hash to the SHA-256 in its name and that it
   * belongs to the download {@code rawFileHash}.
   */
  Manifest read(String name, String rawFileHash) throws IOException {
    var matcher = MANIFEST_NAME.matcher(name);
    if (!matcher.matches()) throw new IOException("Not an import manifest name: " + name);
    if (!matcher.group(1).equals(rawFileHash)) {
      throw new IOException("Import manifest " + name + " belongs to another download than " + rawFileHash);
    }
    Path file = directory.resolve(name);
    if (!Files.isRegularFile(file)) throw new IOException("Import manifest " + name + " is missing");
    byte[] bytes = Files.readAllBytes(file);
    String sha = CanonicalFrames.hex(CanonicalFrames.sha256().digest(bytes));
    if (!sha.equals(matcher.group(2))) {
      throw new IOException("Import manifest " + name + " holds other bytes (" + sha + ")");
    }
    JsonNode root = JSON.readTree(bytes);
    if (!MANIFEST_FORMAT.equals(root.path("format").asText()) || !rawFileHash.equals(root.path("rawFileHash").asText())) {
      throw new IOException("Import manifest " + name + " is not a " + MANIFEST_FORMAT + " manifest of " + rawFileHash);
    }
    List<FetchedImport> fetched = new ArrayList<>();
    for (JsonNode row : root.path("fetched")) {
      String digest = row.path("sha256").asText();
      if (!SHA256.matcher(digest).matches() || !row.path("bytes").canConvertToLong()) {
        throw new IOException("Import manifest " + name + " holds a malformed fetched import");
      }
      fetched.add(new FetchedImport(row.path("requestedIri").asText(), row.path("finalUrl").asText(), digest,
          row.path("bytes").asLong(), row.path("contentType").isNull() ? null : row.path("contentType").asText(),
          row.path("fetchedAt").asText()));
    }
    List<MissingImport> missing = new ArrayList<>();
    for (JsonNode row : root.path("missing")) {
      missing.add(new MissingImport(row.path("requestedIri").asText(), row.path("reason").asText()));
    }
    List<BundledImport> bundled = new ArrayList<>();
    for (JsonNode row : root.path("bundled")) {
      bundled.add(new BundledImport(row.path("requestedIri").asText(), row.path("member").asText(),
          row.path("sha256").asText()));
    }
    return new Manifest(rawFileHash, List.copyOf(fetched), List.copyOf(missing), List.copyOf(bundled), name);
  }

  /**
   * Every file the captures of the download {@code rawFileHash} left in this directory, verified, in the order a
   * publication copies them: each archived document, sorted, then each manifest, sorted. A manifest is published
   * last, so a reader that finds one also finds every document it names.
   *
   * @throws IOException when a manifest is unreadable or another download's, names a document that is absent or holds
   *     other bytes, or the directory holds a file no manifest of this download names
   */
  List<Path> verifiedCapture(String rawFileHash) throws IOException {
    if (!Files.isDirectory(directory)) {
      return List.of();
    }
    java.util.TreeSet<String> documents = new java.util.TreeSet<>();
    java.util.TreeSet<String> manifests = new java.util.TreeSet<>();
    java.util.TreeSet<String> present = new java.util.TreeSet<>();
    try (var entries = Files.list(directory)) {
      for (Path entry : (Iterable<Path>) entries::iterator) {
        present.add(entry.getFileName().toString());
      }
    }
    for (String name : present) {
      if (MANIFEST_NAME.matcher(name).matches()) {
        Manifest manifest = read(name, rawFileHash);
        manifests.add(name);
        for (FetchedImport f : manifest.fetched()) {
          Path document = document(f.sha256());
          if (!f.sha256().equals(sha256OfGzip(document))) {
            throw new IOException("Archived import " + document.getFileName() + " is missing or holds other bytes");
          }
          documents.add(document.getFileName().toString());
        }
      }
    }
    for (String name : present) {
      if (!documents.contains(name) && !manifests.contains(name)) {
        throw new IOException("Import directory holds " + name + ", which no manifest of " + rawFileHash + " names");
      }
    }
    List<Path> out = new ArrayList<>();
    documents.forEach(d -> out.add(directory.resolve(d)));
    manifests.forEach(m -> out.add(directory.resolve(m)));
    return out;
  }

  /** The SHA-256 of a gzip file's decompressed bytes, or null when it is not a readable gzip file. */
  static @Nullable String sha256OfGzip(Path file) {
    try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
      MessageDigest digest = CanonicalFrames.sha256();
      byte[] buffer = new byte[1 << 16];
      for (int n; (n = in.read(buffer)) != -1; ) {
        digest.update(buffer, 0, n);
      }
      return CanonicalFrames.hex(digest.digest());
    } catch (IOException e) {
      return null;
    }
  }

  /** The SHA-256 of a file's bytes. */
  static String sha256(Path file) throws IOException {
    MessageDigest digest = CanonicalFrames.sha256();
    try (InputStream in = Files.newInputStream(file)) {
      byte[] buffer = new byte[1 << 16];
      for (int n; (n = in.read(buffer)) != -1; ) {
        digest.update(buffer, 0, n);
      }
    }
    return CanonicalFrames.hex(digest.digest());
  }

  private static void force(Path file) throws IOException {
    try (var channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
      channel.force(true);
    }
  }

  private static void move(Path temp, Path target, boolean replace) throws IOException {
    try {
      if (replace) {
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } else {
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
      }
    } catch (FileAlreadyExistsException same) {
      // A content-addressed name: another writer stored the same bytes first.
    } catch (AtomicMoveNotSupportedException e) {
      throw new IOException("The import archive needs atomic moves within " + target.getParent(), e);
    }
  }
}
