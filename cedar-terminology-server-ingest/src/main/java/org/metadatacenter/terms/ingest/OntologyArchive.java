package org.metadatacenter.terms.ingest;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.semanticweb.owlapi.model.*;

/** Retains a ZIP's document tree and binds its local imports without guessing its ontology root. */
final class OntologyArchive {
  private static final String MANIFEST = ".cedar-archive.json";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Set<String> EXTENSIONS = Set.of("owl", "rdf", "obo", "ttl", "nt", "n3", "ofn", "owx", "xml", "jsonld");
  private static final long MAX_BYTES = 16L * 1024 * 1024 * 1024;

  static Path expand(Path archive, @Nullable String masterFile) throws IOException {
    Path root = archive.toAbsolutePath().resolveSibling(archive.getFileName() + ".unpacked");
    if (Files.isSymbolicLink(root)) throw new IOException("Archive directory is a symbolic link");
    Files.createDirectories(root);
    List<String> files = new ArrayList<>();
    Set<String> entries = new HashSet<>();
    long total = 0;
    try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
      for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
        if (entries.size() >= 10000) throw new IOException("Too many archive entries");
        String name = entry.getName();
        Path target = member(root, name);
        if (!entries.add(root.relativize(target).toString())) throw new IOException("Duplicate archive member: " + name);
        if (target.getFileName().toString().equals(MANIFEST)) throw new IOException("Reserved archive member");
        if (entry.isDirectory()) { Files.createDirectories(target); continue; }
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), ".extract-", ".tmp");
        try {
          try (OutputStream out = Files.newOutputStream(temporary)) {
            byte[] buffer = new byte[65536];
            for (int read; (read = zip.read(buffer)) != -1;) {
              total += read;
              if (total > MAX_BYTES) throw new IOException("Expanded ontology archive exceeds 16 GiB");
              out.write(buffer, 0, read);
            }
          }
          Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
        files.add(root.relativize(target).toString().replace(File.separatorChar, '/'));
      }
    }
    List<String> documents = files.stream().filter(OntologyArchive::ontologyFile).sorted().toList();
    String selected;
    if (masterFile != null && !masterFile.isBlank()) {
      String requested = root.relativize(member(root, masterFile)).toString().replace(File.separatorChar, '/');
      List<String> matches = documents.contains(requested) ? List.of(requested)
          : documents.stream().filter(n -> Path.of(n).getFileName().toString().equals(requested)).toList();
      if (matches.size() != 1) throw new IOException("Declared archive root is missing or ambiguous: " + masterFile);
      selected = matches.get(0);
    } else {
      if (documents.size() != 1) throw new IOException("Archive needs an explicit masterFileName: " + documents);
      selected = documents.get(0);
    }
    // Publish the manifest last; readers use only members of this exact archive, never stale files.
    Path temporary = Files.createTempFile(root, ".manifest-", ".tmp");
    try {
      JSON.writeValue(temporary.toFile(), Map.of("root", selected, "files", files));
      Files.move(temporary, root.resolve(MANIFEST), StandardCopyOption.REPLACE_EXISTING);
    } finally { Files.deleteIfExists(temporary); }
    return root.resolve(selected);
  }

  private static boolean ontologyFile(String name) {
    String base = Path.of(name).getFileName().toString().toLowerCase(Locale.ROOT);
    if (base.startsWith("catalog") || !base.contains(".")) return false;
    return EXTENSIONS.contains(base.substring(base.lastIndexOf('.') + 1));
  }

  private static Path member(Path root, String name) throws IOException {
    if (name.isBlank() || name.contains("\\") || name.startsWith("/") || name.matches("^[A-Za-z]:.*"))
      throw new IOException("Unsafe archive member: " + name);
    Path relative = Path.of(name);
    for (Path part : relative) if (part.toString().equals("..")) throw new IOException("Archive path traversal");
    Path resolved = root.resolve(relative).normalize();
    if (resolved.equals(root) || !resolved.startsWith(root)) throw new IOException("Archive path escaped root");
    for (Path p = resolved; p != null && p.startsWith(root); p = p.getParent())
      if (Files.isSymbolicLink(p)) throw new IOException("Archive path contains a symbolic link");
    return resolved;
  }

  /** Catalog mappings take precedence over inferred header IRIs and unambiguous bundled filenames. */
  static void configure(OWLOntologyManager manager, Path document) throws OWLOntologyCreationException {
    try {
      Path root = document.toAbsolutePath().getParent();
      while (root != null && !Files.isRegularFile(root.resolve(MANIFEST))) root = root.getParent();
      if (root == null) return;
      var manifest = JSON.readTree(root.resolve(MANIFEST).toFile());
      List<Path> files = new ArrayList<>();
      for (var name : manifest.get("files")) files.add(member(root, name.asText()));
      if (!files.contains(document.toAbsolutePath().normalize())) return;
      Map<String, Path> headers = new HashMap<>(), basenames = new HashMap<>(), catalogs = new HashMap<>();
      Set<String> ambiguousHeaders = new HashSet<>(), ambiguousNames = new HashSet<>();
      for (Path file : files) {
        if (!ontologyFile(file.toString())) continue;
        addUnique(basenames, ambiguousNames, file.getFileName().toString(), file);
        var header = OntologyHeaderIri.fromFile(file);
        if (header.isPresent()) addUnique(headers, ambiguousHeaders, header.get(), file);
      }
      for (Path file : files) {
        if (!file.getFileName().toString().matches("catalog.*\\.xml")) continue;
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        var nodes = factory.newDocumentBuilder().parse(file.toFile()).getElementsByTagNameNS("*", "uri");
        for (int i = 0; i < nodes.getLength(); i++) {
          var element = (org.w3c.dom.Element) nodes.item(i);
          URI uri = URI.create(element.getAttribute("uri"));
          if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getQuery() != null || uri.getFragment() != null)
            throw new IOException("Catalog target must be a bundled file");
          Path resolved = IngestFiles.directoryOf(file).resolve(uri.getPath()).normalize();
          if (!resolved.startsWith(root)) throw new IOException("Catalog target escaped archive");
          Path target = member(root, root.relativize(resolved).toString());
          if (!files.contains(target)) throw new IOException("Catalog target missing from archive: " + target);
          String name = element.getAttribute("name");
          Path previous = catalogs.putIfAbsent(name, target);
          if (name.isBlank() || previous != null && !previous.equals(target)) throw new IOException("Ambiguous catalog mapping");
        }
      }
      manager.getIRIMappers().add(iri -> {
        String value = iri.toString();
        Path target = catalogs.getOrDefault(value, headers.get(value));
        if (target == null) {
          try {
            String path = URI.create(value).getPath();
            if (path != null && !path.isEmpty()) target = basenames.get(Path.of(path).getFileName().toString());
          } catch (IllegalArgumentException ignored) { /* Not a path-shaped ontology IRI. */ }
        }
        return target == null ? null : IRI.create(target.toUri());
      });
    } catch (Exception e) { throw new OWLOntologyCreationException("Cannot resolve ontology archive imports", e); }
  }

  private static void addUnique(Map<String, Path> values, Set<String> ambiguous, String key, Path file) {
    if (ambiguous.contains(key)) return;
    Path previous = values.putIfAbsent(key, file);
    if (previous != null && !previous.equals(file)) { values.remove(key); ambiguous.add(key); }
  }
}
