package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.domainObjects.VersionTriple;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A class is versioned in the source an author selected. CCONT imports an EFO class whose namespace the
 * catalog assigns to EFO, so the class's IRI and its selected source point at different releases.
 */
class SelectedSourceClassVersionTest {

  private static final String EFO_TERM = "http://www.ebi.ac.uk/efo/EFO_0001794";
  private static final String LATER_TERM = "http://www.ebi.ac.uk/efo/EFO_0009999";

  @TempDir
  private Path directory;
  private CatalogStore catalog;
  private CatalogSnapshotProvider provider;
  private RoutingTerminologyService router;

  @BeforeEach
  void setUp() throws Exception {
    catalog = CatalogStore.openFile(directory.resolve("catalog.sqlite").toString());
    catalog.initSchema();
    release("bioportal", "EFO", "efo-v1", EFO_TERM, LATER_TERM);
    catalog.setOntologyIri("bioportal", "EFO", "http://www.ebi.ac.uk/efo/efo.owl", SnapshotStore.idspace(EFO_TERM));
    release("bioportal", "CCONT", "ccont-v1", EFO_TERM);
    release("agroportal", "CCONT", "agro-ccont-v1", "https://example.org/crop");
    release("bioportal", "NOTSERVED", "hidden-v1", EFO_TERM);
    release("bioportal-current", "GAZ", "internal-only", EFO_TERM);
    provider = new CatalogSnapshotProvider(catalog,
        Set.of("EFO", "CCONT", "agroportal:CCONT", "NEVERINGESTED", "bioportal-current:GAZ"));
    SqliteTerminologyService local = new SqliteTerminologyService(provider);
    ITerminologyService remote = (ITerminologyService) Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[]{ITerminologyService.class}, (proxy, method, arguments) -> {
          throw new AssertionError("The remote backend was asked: " + method.getName());
        });
    router = new RoutingTerminologyService(remote, local, new RoutingTerminologyService.LocalAvailability() {
      @Override public boolean isLocal(String ontology) { return isLocal("bioportal", ontology); }
      @Override public boolean isLocal(@Nullable String system, String ontology) {
        return provider.serves(system, ontology) && local.isAvailable(system, ontology);
      }
    });
  }

  @AfterEach
  void tearDown() {
    provider.close();
  }

  private void release(String system, String acronym, String version, String... terms) throws Exception {
    Path file = directory.resolve(version + ".sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      for (String term : terms) store.addConcept(term, "Term");
      store.materialize();
    }
    catalog.upsertOntology(new CatalogStore.OntologyInfo(system, acronym, acronym, null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(version, acronym, "1.0", "2026-01-01", "2026-01-02T00:00:00Z",
        "OWL", "subsumption", terms.length, 0, file.toString(), "f-" + version, "open", system));
    catalog.setTag(system, acronym, CatalogStore.TAG_LATEST, version);
  }

  private @Nullable String resolve(@Nullable String system, String acronym, String term) throws IOException {
    VersionTriple triple = router.resolveCurrentVersionForClass(system, acronym, term);
    return triple == null ? null : triple.id();
  }

  @Test
  void anImportedClassResolvesToTheReleaseOfItsSelectedSource() throws Exception {
    assertEquals(new VersionTriple("ccont-v1", "2026-01-01", "1.0"),
        router.resolveCurrentVersionForClass("bioportal", "CCONT", EFO_TERM));
    assertEquals("efo-v1", resolve("bioportal", "EFO", EFO_TERM));
    VersionTriple byNamespace = router.resolveCurrentVersionForClass(EFO_TERM);
    assertEquals("efo-v1", byNamespace == null ? null : byNamespace.id(), "the term-only lookup is unchanged");
  }

  @Test
  void anAbsentBlankOrDifferentlyCasedSystemIsTheDefaultOrNamedOne() throws Exception {
    for (String system : new String[]{null, "", " ", "BioPortal", " BIOPORTAL "})
      assertEquals("ccont-v1", resolve(system, "CCONT", EFO_TERM));
    assertEquals("agro-ccont-v1", resolve("AgroPortal", "CCONT", "https://example.org/crop"));
  }

  @Test
  void aClassTheSelectedSourceLacksIsUnresolved() throws Exception {
    assertNull(resolve("bioportal", "CCONT", LATER_TERM), "EFO holds it, CCONT does not");
    assertNull(resolve("agroportal", "CCONT", EFO_TERM), "BioPortal's CCONT holds it, AgroPortal's does not");
    for (String inexact : List.of(EFO_TERM.toLowerCase(java.util.Locale.ROOT), EFO_TERM + " ", "EFO_0001794",
        "http%3A%2F%2Fwww.ebi.ac.uk%2Fefo%2FEFO_0001794"))
      assertNull(resolve("bioportal", "CCONT", inexact), inexact);
  }

  @Test
  void anUnavailableSourceIsUnresolvedWithoutAnotherSourceAnswering() throws Exception {
    for (String acronym : List.of("NDDO", "NEVERINGESTED", "NOTSERVED", "ccont", ""))
      assertNull(resolve("bioportal", acronym, EFO_TERM), acronym);
    assertNull(resolve("ecoportal", "CCONT", EFO_TERM));
    Files.delete(directory.resolve("ccont-v1.sqlite"));
    assertNull(resolve("bioportal", "CCONT", EFO_TERM), "the catalogued release cannot be read");
  }

  @Test
  void anUnversionedDistributionSuppliesNoRelease() throws Exception {
    assertNull(resolve("bioportal", "GAZ", EFO_TERM));
    assertNull(resolve("bioportal-current", "GAZ", EFO_TERM));
  }

  @Test
  void aRefreshChangesTheTermCheckAndTheReleaseTogether() throws Exception {
    release("bioportal", "CCONT", "ccont-v2", LATER_TERM);
    assertNull(resolve("bioportal", "CCONT", EFO_TERM), "only the superseded release holds it");
    assertEquals("ccont-v2", resolve("bioportal", "CCONT", LATER_TERM));
  }

  @Test
  void anUnreadableReleaseIsAFailureAndNotAnAbsentTerm() throws Exception {
    Path file = directory.resolve("broken-v1.sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      store.addConcept(EFO_TERM, "Term");
      store.materialize();
    }
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
         var statement = connection.createStatement()) {
      statement.execute("ALTER TABLE concept RENAME COLUMN iri TO lost");
    }
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("broken-v1", "CCONT", "2.0", "2026-02-01",
        "2026-02-02T00:00:00Z", "OWL", "subsumption", 1, 0, file.toString(), "f-broken", "open", "bioportal"));
    catalog.setTag("bioportal", "CCONT", CatalogStore.TAG_LATEST, "broken-v1");

    assertThrows(IOException.class, () -> resolve("bioportal", "CCONT", EFO_TERM));
  }
}
