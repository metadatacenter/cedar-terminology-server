package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The terminology store a fresh Docker stack serves still opens with this server's code.
 *
 * <p>cedar-development keeps a small store, {@code ops/e2e/fixtures/cedar-term-fixture.tar.gz}, that
 * a fresh Docker stack installs and its whole-stack smoke reads. Docker mounts the store read-only,
 * so the server cannot migrate it. A schema change here that the fixture predates fails both serving
 * opens with SQLITE_READONLY, and the fresh stack then serves no local release. This test unpacks the
 * fixture, makes it read-only as the mount does, and calls the two opens the server makes.
 *
 * <p>The system property {@code cedar.termFixture} names the archive, and CI sets it to a checkout
 * of cedar-development. Without it, the test reads the archive from a cedar-development checkout
 * beside this repository, as a workstation has, and skips only when there is none.
 */
public class E2eTermFixtureServingTest {

  private static final String PROPERTY = "cedar.termFixture";
  private static final Path SIBLING =
      Path.of("..", "..", "cedar-development", "ops", "e2e", "fixtures", "cedar-term-fixture.tar.gz");

  private static final String REBUILD = """
      The fresh-Docker e2e terminology fixture does not open read-only with this server's store \
      schema, so a fresh Docker stack would serve no local release. Rebuild it with cedar-development's \
      `ops/terminology/terminology_fixture.py build`. First install this repository and restart the \
      native terminology server, which brings the workstation catalog the build copies to the new \
      schema. Regenerate `$CEDAR_HOME/cedar-term/ingest-cp.txt` too if it names an older store jar, \
      or the rebuilt index will predate the schema as well. TERMINOLOGY-RUNBOOK.md, Serving the \
      Store, gives the steps.""";

  @Test
  public void theFixtureOpensReadOnlyWithoutMigration(@TempDir Path directory) throws Exception {
    Path archive = archive();
    Path store = directory.resolve("cedar-term");
    unpack(archive, store);
    Path catalog = store.resolve("catalog.sqlite");
    Path index = store.resolve("search-index.sqlite");
    assertTrue(Files.isRegularFile(catalog), archive + " holds no catalog.sqlite");
    assertTrue(Files.isRegularFile(index), archive + " holds no search-index.sqlite");

    Map<Path, String> before = digests(store);
    List<String> problems = new ArrayList<>();
    setWritable(store, false);
    try {
      try (CatalogStore served = CatalogStore.openForServing(catalog.toString())) {
        if (served.listOntologies().isEmpty()) {
          problems.add("The catalog opened but holds no ontology.");
        }
      } catch (Exception e) {
        problems.add("The catalog failed its serving open: " + e);
      }
      try (SearchIndexStore served = SearchIndexStore.openForServing(index.toString())) {
        if (served.indexedOntologyCount() == 0) {
          problems.add("The search index opened but holds no ontology.");
        }
      } catch (Exception e) {
        problems.add("The search index failed its serving open: " + e);
      }
    } finally {
      setWritable(store, true);
    }
    // A process that ignores file permissions, such as one running as root, migrates the files
    // rather than failing to open them. Comparing the files catches that case too.
    Map<Path, String> after = digests(store);
    for (Map.Entry<Path, String> file : before.entrySet()) {
      if (!file.getValue().equals(after.get(file.getKey()))) {
        problems.add("A serving open changed " + file.getKey() + ", so it needed a migration.");
      }
    }
    if (!problems.isEmpty()) {
      fail(archive + ":\n" + String.join("\n", problems) + "\n" + REBUILD);
    }
  }

  private static Path archive() {
    String named = System.getProperty(PROPERTY);
    if (named != null && !named.isBlank()) {
      Path archive = Path.of(named);
      assertTrue(Files.isRegularFile(archive), PROPERTY + " names " + archive + ", which does not exist");
      return archive;
    }
    Path sibling = SIBLING.toAbsolutePath().normalize();
    Assumptions.assumeTrue(Files.isRegularFile(sibling),
        "No cedar-development checkout beside this repository, and " + PROPERTY + " is not set");
    return sibling;
  }

  /** Unpacks a gzipped ustar archive of plain files and directories, the form the fixture takes. */
  private static void unpack(Path archive, Path target) throws IOException {
    Files.createDirectories(target);
    try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
      byte[] header = new byte[512];
      while (in.readNBytes(header, 0, 512) == 512 && header[0] != 0) {
        String name = field(header, 0, 100);
        String prefix = field(header, 345, 155);
        if (!prefix.isEmpty()) {
          name = prefix + "/" + name;
        }
        long size = Long.parseLong(field(header, 124, 12).trim(), 8);
        char type = (char) header[156];
        Path entry = target.resolve(name).normalize();
        if (!entry.startsWith(target)) {
          throw new IOException(archive + " holds an entry outside its root: " + name);
        }
        if (type == '5') {
          Files.createDirectories(entry);
        } else if (type == '0' || type == 0) {
          Files.createDirectories(entry.getParent());
          Files.copy(new BoundedStream(in, size), entry, StandardCopyOption.REPLACE_EXISTING);
        } else {
          throw new IOException(archive + " holds an entry of type '" + type + "' (" + name
              + "), which this test does not unpack");
        }
        long padding = (512 - size % 512) % 512;
        in.skipNBytes(padding);
      }
    }
  }

  private static String field(byte[] header, int offset, int length) {
    int end = offset;
    while (end < offset + length && header[end] != 0) {
      end++;
    }
    return new String(header, offset, end - offset, StandardCharsets.US_ASCII);
  }

  private static Map<Path, String> digests(Path store) throws Exception {
    Map<Path, String> digests = new LinkedHashMap<>();
    try (Stream<Path> files = Files.walk(store)) {
      for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digests.put(store.relativize(file), HexFormat.of().formatHex(digest.digest(Files.readAllBytes(file))));
      }
    }
    return digests;
  }

  /** Every file and directory of the store, writable or not, as Docker's read-only mount holds it. */
  private static void setWritable(Path store, boolean writable) throws IOException {
    List<Path> paths;
    try (Stream<Path> walk = Files.walk(store)) {
      paths = new ArrayList<>(walk.toList());
    }
    for (Path path : paths) {
      boolean directory = Files.isDirectory(path);
      String mode = directory ? (writable ? "rwxr-xr-x" : "r-xr-xr-x") : (writable ? "rw-r--r--" : "r--r--r--");
      Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode));
    }
  }

  /** The next {@code size} bytes of a stream, leaving the stream open. */
  private static final class BoundedStream extends InputStream {
    private final InputStream in;
    private long remaining;

    BoundedStream(InputStream in, long size) {
      this.in = in;
      this.remaining = size;
    }

    @Override
    public int read() throws IOException {
      if (remaining <= 0) {
        return -1;
      }
      int b = in.read();
      if (b < 0) {
        throw new IOException("the archive ends inside an entry");
      }
      remaining--;
      return b;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      if (remaining <= 0) {
        return -1;
      }
      int n = in.read(buffer, offset, (int) Math.min(length, remaining));
      if (n < 0) {
        throw new IOException("the archive ends inside an entry");
      }
      remaining -= n;
      return n;
    }

    @Override
    public void close() {
    }
  }
}
