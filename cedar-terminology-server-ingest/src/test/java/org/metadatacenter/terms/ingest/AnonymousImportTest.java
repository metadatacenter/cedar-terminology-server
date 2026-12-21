package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class AnonymousImportTest {
  @TempDir Path dir;

  private static ImportSession.Request request(String origin, String digest) {
    return new ImportSession.Request("https://example.org/leaf", origin, digest, null, null, null);
  }

  @Test void requiresAnExactReplayAndEveryAxiomInTheRoot() throws Exception {
    var manager = OWLManager.createOWLOntologyManager();
    var path = Files.writeString(dir.resolve("leaf.ofn"), "Ontology(Declaration(Class(<urn:example:A>)))");
    var parsed = manager.loadOntologyFromOntologyDocument(path.toFile());
    assertTrue(AnonymousImport.isLeaf(parsed));
    var merge = new AnonymousImport(parsed.getAxioms());
    var root = manager.createOntology(IRI.create("urn:example:root"));
    String digest = ImportArchive.sha256(path);
    var valid = request("archived-fetch", digest);
    assertFalse(merge.verifiedIn(root, path, valid));
    manager.addAxioms(root, parsed.getAxioms());
    assertTrue(merge.verifiedIn(root, path, valid));
    assertTrue(merge.verifiedIn(root, path, request("local", digest)));
    assertFalse(merge.verifiedIn(root, path, request("unknown", digest)));
    assertFalse(merge.verifiedIn(root, path, request("archived-fetch", "0".repeat(64))));
    for (String body : new String[]{"", "Declaration(Class(<urn:example:B>))",
        "<urn:example:named> Declaration(Class(<urn:example:A>))",
        "Annotation(<urn:example:p> <urn:example:v>) Declaration(Class(<urn:example:A>))",
        "Import(<urn:example:other>) Declaration(Class(<urn:example:A>))"}) {
      Files.writeString(path, "Ontology(" + body + ")");
      assertFalse(merge.verifiedIn(root, path, request("archived-fetch", ImportArchive.sha256(path))), body);
    }
  }
}
