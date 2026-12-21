package org.metadatacenter.terms.ingest;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.*;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.*;
import static org.junit.jupiter.api.Assertions.*;

class SourceCompatibilityTest {
  @TempDir Path dir;

  @Test void namedEquivalenceSharesParentsAndDescendantsWithoutTurningAliasesIntoCycles() throws Exception {
    var manager = OWLManager.createOWLOntologyManager();
    var df = manager.getOWLDataFactory();
    var ontology = manager.createOntology();
    var a = df.getOWLClass(IRI.create("urn:a"));
    var b = df.getOWLClass(IRI.create("urn:b"));
    var c = df.getOWLClass(IRI.create("urn:c"));
    var child = df.getOWLClass(IRI.create("urn:child"));
    var leaf = df.getOWLClass(IRI.create("urn:leaf"));
    var parent = df.getOWLClass(IRI.create("urn:parent"));
    manager.addAxiom(ontology, df.getOWLEquivalentClassesAxiom(a, b));
    manager.addAxiom(ontology, df.getOWLEquivalentClassesAxiom(b, c));
    manager.addAxiom(ontology, df.getOWLSubClassOfAxiom(child, a));
    manager.addAxiom(ontology, df.getOWLSubClassOfAxiom(leaf, child));
    manager.addAxiom(ontology, df.getOWLSubClassOfAxiom(b, parent));
    try (var ordinary = SnapshotStore.openInMemory(); var compatible = SnapshotStore.openInMemory()) {
      ordinary.initSchema(); compatible.initSchema();
      new OwlHierarchyExtractor().extract(ontology, ordinary);
      new OwlHierarchyExtractor(Set.of(), true).extract(ontology, compatible);
      assertTrue(ordinary.children("urn:b").isEmpty(), "The default extraction policy is unchanged");
      for (String alias : List.of("urn:a", "urn:b", "urn:c")) {
        assertEquals(List.of("urn:child"), compatible.children(alias));
        assertEquals(Set.of("urn:child", "urn:leaf"), new HashSet<>(compatible.descendants(alias)));
        assertEquals(List.of("urn:parent"), compatible.parents(alias));
        assertFalse(compatible.descendants(alias).contains(alias));
      }
      assertNotEquals(ordinary.normalizedContentHash(true), compatible.normalizedContentHash(true));
      try (var repeated = SnapshotStore.openInMemory()) {
        repeated.initSchema(); new OwlHierarchyExtractor(Set.of(), true).extract(ontology, repeated);
        assertEquals(compatible.normalizedContentHash(true), repeated.normalizedContentHash(true));
      }
    }
  }

  private IngestJob job(Path source, String format) {
    return new IngestJob(new SubmissionSource() {
      public OntologyAccess accessInfo(String a) { return new OntologyAccess("public", null); }
      public Submission latestSubmission(String a) { return new Submission(1,"test",null,format); }
      public List<Submission> listSubmissions(String a) { return List.of(latestSubmission(a)); }
      public Path download(String a,int id,Path target) throws java.io.IOException {
        Files.createDirectories(target); return Files.copy(source,target.resolve(source.getFileName()),StandardCopyOption.REPLACE_EXISTING);
      }
    });
  }

  @Test void ktaoIngestUsesTheCompatibilityPolicyOnlyForKtao() throws Exception {
    Path source=dir.resolve("ktao.ttl");
    Files.writeString(source,"""
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        <urn:a> a owl:Class ; owl:equivalentClass <urn:b> ; rdfs:label "A" .
        <urn:b> a owl:Class ; rdfs:label "B" .
        <urn:child> a owl:Class ; rdfs:subClassOf <urn:a> ; rdfs:label "Child" .
        """);
    try (var catalog=CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      var job=job(source,"OWL");
      var ordinary=job.ingestLatest(catalog,"OTHER",dir.resolve("snapshots"));
      var compatible=job.ingestLatest(catalog,"KTAO",dir.resolve("snapshots"));
      try (var old=SnapshotStore.openForRead(ordinary.snapshotFile().toString());
           var fixed=SnapshotStore.openForRead(compatible.snapshotFile().toString())) {
        assertTrue(old.children("urn:b").isEmpty());
        assertEquals(List.of("urn:child"),fixed.children("urn:b"));
      }
    }
  }

  @Test void lcMediaIngestSelectsSchemeMembersAndPreservesLabelsDefinitionsAndHistory() throws Exception {
    Path source = dir.resolve("media.ttl");
    Files.writeString(source, """
        @prefix m: <http://www.loc.gov/mads/rdf/v1#> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        <http://id.loc.gov/vocabulary/mediaTypes> a m:MADSScheme ; m:hasMADSSchemeMember <urn:audio> .
        <urn:audio> a owl:Class, m:Authority ; m:authoritativeLabel "audio"@en, "son"@fr ; m:definitionNote "Recorded sound."@en .
        <urn:video> a owl:Class, m:Authority ; m:isMemberOfMADSScheme <http://id.loc.gov/vocabulary/mediaTypes> ;
            m:authoritativeLabel "video" ; m:hasBroaderAuthority <urn:audio> .
        <urn:publisher> a m:Authority ; m:authoritativeLabel "Publishing organization" .
        <urn:foreign-scheme> a m:MADSScheme ; m:hasMADSSchemeMember <urn:publisher> .
        """);
    try (var catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      var job = job(source,"SKOS");
      var first = job.ingestLatest(catalog,"LC-MEDIA",dir.resolve("snapshots"));
      assertEquals("http://id.loc.gov/vocabulary/mediaTypes", catalog.ontologyIri("LC-MEDIA").orElseThrow());
      assertEquals(2, first.classCount());
      try (var store = SnapshotStore.openForRead(first.snapshotFile().toString())) {
        assertEquals(Set.of("urn:audio","urn:video"),new HashSet<>(store.allConceptIris()));
        assertEquals("audio",store.prefLabel("urn:audio").orElseThrow());
        assertEquals(List.of("urn:video"),store.children("urn:audio"));
        assertEquals("Recorded sound.",store.definitions("urn:audio").get(0).value());
        assertTrue(store.allLabels().stream().anyMatch(l -> l.value().equals("son") && l.lang().equals("fr")));
      }
      Files.writeString(source,Files.readString(source).replace("\"audio\"@en","\"sound recording\"@en"));
      var next = job.ingestLatest(catalog,"LC-MEDIA",dir.resolve("snapshots"));
      assertNotEquals(first.versionId(),next.versionId());
      try (var old = SnapshotStore.openForRead(first.snapshotFile().toString())) {
        assertEquals("audio",old.prefLabel("urn:audio").orElseThrow());
      }
    }
  }

  @Test void lcMediaStillExtractsOlderSkosReleases() throws Exception {
    Path source=dir.resolve("older.ttl");
    Files.writeString(source,"@prefix skos: <http://www.w3.org/2004/02/skos/core#> . <urn:audio> a skos:Concept ; skos:prefLabel \"audio\" .");
    try (var catalog=CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      var result=job(source,"SKOS").ingestLatest(catalog,"LC-MEDIA",dir.resolve("snapshots"));
      assertEquals(1,result.classCount());
    }
  }
}
