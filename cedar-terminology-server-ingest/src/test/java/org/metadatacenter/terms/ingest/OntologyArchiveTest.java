package org.metadatacenter.terms.ingest;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.*;
import static org.junit.jupiter.api.Assertions.*;

class OntologyArchiveTest {
  @TempDir Path dir;
  private static String rdf(String body) {
    return "<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'"
        + " xmlns:owl='http://www.w3.org/2002/07/owl#' xmlns:rdfs='http://www.w3.org/2000/01/rdf-schema#'"
        + " xmlns:obo='http://purl.obolibrary.org/obo/'>" + body + "</rdf:RDF>";
  }
  private Path zip(Map<String,String> entries) throws IOException {
    Path path = dir.resolve(UUID.randomUUID()+".zip");
    try(var out=new ZipOutputStream(Files.newOutputStream(path))) {
      for(var e:entries.entrySet()) { out.putNextEntry(new ZipEntry(e.getKey())); out.write(e.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8)); out.closeEntry(); }
    }
    return path;
  }

  @Test void onlyPairedAppleDoubleMetadataIsExcludedFromOntologySelection() throws Exception {
    String name = "__MACOSX/docs/._terms.owl";
    var header = java.nio.ByteBuffer.allocate(40);
    header.putInt(0x00051607).putInt(0x00020000).position(24);
    header.putShort((short) 1).putInt(9).putInt(38).putInt(2);
    String sidecar = new String(header.array(), java.nio.charset.StandardCharsets.US_ASCII);
    String doc = rdf("<owl:Ontology rdf:about='urn:test'/>");
    Path archive = zip(Map.of("docs/terms.owl", doc, name, sidecar));
    Path root = OntologyArchive.expand(archive, null);
    assertEquals(doc, Files.readString(root));
    assertNull(OntologyArchive.bundle(root).resolve("https://example.org/._terms.owl"));
    assertThrows(IOException.class, () -> OntologyArchive.expand(archive, name));
    for (String extra : List.of(doc, sidecar.substring(0, 30), sidecar.substring(0, 39))) {
      Path ambiguous = zip(Map.of("docs/terms.owl", doc, name, extra));
      assertThrows(IOException.class, () -> OntologyArchive.expand(ambiguous, null));
    }
    Path orphan = zip(Map.of("docs/other.owl", doc, name, sidecar));
    assertThrows(IOException.class, () -> OntologyArchive.expand(orphan, null));
    Path more = zip(Map.of("docs/terms.owl", doc, name, sidecar, "docs/other.owl", doc));
    assertThrows(IOException.class, () -> OntologyArchive.expand(more, null));
  }

  @Test void declaredRootAndCatalogRetainImportedLabelsDefinitionsAndHierarchy() throws Exception {
    String root=rdf("<owl:Ontology rdf:about='urn:root'><owl:imports rdf:resource='urn:release'/></owl:Ontology>"
        + "<owl:Class rdf:about='urn:child'><rdfs:label>Child</rdfs:label><rdfs:subClassOf rdf:resource='urn:parent'/></owl:Class>");
    String module=rdf("<owl:Ontology rdf:about='urn:module'><owl:versionIRI rdf:resource='urn:release'/></owl:Ontology>"
        + "<owl:Class rdf:about='urn:parent'><rdfs:label>Imported parent</rdfs:label><obo:IAO_0000115>Imported meaning.</obo:IAO_0000115></owl:Class>"
        + "<!--"+"padding".repeat(1000)+"-->");
    Path archive=zip(Map.of("root.owl",root,"modules/module.owl",module,"catalog-v001.xml",
        "<catalog xmlns='urn:oasis:names:tc:entity:xmlns:xml:catalog'><uri name='urn:release' uri='modules/module.owl'/></catalog>"));
    var submission=new Submission(7,"v7",null,"OWL","root.owl");
    SubmissionSource source=new SubmissionSource() {
      public OntologyAccess accessInfo(String a) { return new OntologyAccess("public",null,"Example"); }
      public List<Submission> listSubmissions(String a) { return List.of(submission); }
      public Submission latestSubmission(String a) { return submission; }
      public Path download(String a,int id,Path target) throws IOException { Files.createDirectories(target); return Files.copy(archive,target.resolve("download.zip"),StandardCopyOption.REPLACE_EXISTING); }
    };
    try(var catalog=CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      var job=new IngestJob(source);
      var result=job.ingestLatest(catalog,"EX",dir.resolve("snapshots"));
      assertEquals(2,result.classCount());
      try(var store=SnapshotStore.openForRead(result.snapshotFile().toString())) {
        assertEquals("root.owl",store.getMeta("archive_master_file").orElseThrow());
        assertEquals("Imported parent",store.prefLabel("urn:parent").orElseThrow());
        assertEquals(List.of("urn:child"),store.children("urn:parent"));
        assertEquals("Imported meaning.",store.definitions("urn:parent").get(0).value());
      }
      assertEquals(result.versionId(),job.ingestLatest(catalog,"EX",dir.resolve("snapshots")).versionId());
    }
  }

  @Test void bundledHeaderAndFilenameResolveLegacyImportLocations() throws Exception {
    Path archive=zip(Map.of("root.owl",rdf("<owl:Ontology rdf:about='urn:root'><owl:imports rdf:resource='file:/old/workstation/module.owl'/></owl:Ontology>"),
        "module.owl",rdf("<owl:Ontology rdf:about='urn:module'/><owl:Class rdf:about='urn:term'><rdfs:label>Bundled term</rdfs:label></owl:Class>")));
    Path root=IngestJob.decompress(archive,"root.owl");
    try(var store=SnapshotStore.openInMemory()) {
      store.initSchema();new OwlHierarchyExtractor().extractFromFile(root.toFile(),store);
      assertEquals("Bundled term",store.prefLabel("urn:term").orElseThrow());
    }
  }

  @Test void nestedCatalogMayReferenceSiblingInsideArchiveAndHeaderMappingWorks() throws Exception {
    Path archive=zip(Map.of("root.owl",rdf("<owl:Ontology rdf:about='urn:root'><owl:imports rdf:resource='urn:release'/><owl:imports rdf:resource='urn:header'/></owl:Ontology>"),
        "modules/module.owl",rdf("<owl:Ontology rdf:about='urn:module'/><owl:Class rdf:about='urn:a'><rdfs:label>A</rdfs:label></owl:Class>"),
        "other.owl",rdf("<owl:Ontology rdf:about='urn:header'/><owl:Class rdf:about='urn:b'><rdfs:label>B</rdfs:label></owl:Class>"),
        "config/catalog.xml","<catalog><uri name='urn:release' uri='../modules/module.owl'/></catalog>"));
    try(var store=SnapshotStore.openInMemory()) {
      store.initSchema();new OwlHierarchyExtractor().extractFromFile(IngestJob.decompress(archive,"root.owl").toFile(),store);
      assertEquals("A",store.prefLabel("urn:a").orElseThrow());
      assertEquals("B",store.prefLabel("urn:b").orElseThrow());
    }
  }

  @Test void refusesAmbiguousOrMissingRootRatherThanChoosingLargestMember() throws Exception {
    Path archive=zip(Map.of("a.owl",rdf(""),"b.owl",rdf("<!--bigger-->")));
    assertThrows(IOException.class,()->IngestJob.decompress(archive));
    assertThrows(IOException.class,()->IngestJob.decompress(archive,"missing.owl"));
    var sub=BioPortalDownloader.parseSubmissions("[{\"submissionId\":7,\"hasOntologyLanguage\":\"OWL\",\"masterFileName\":\"a.owl\"}]").get(0);
    assertEquals("a.owl",sub.masterFileName());
  }

  @Test void rejectsTraversalAndExternalCatalogTargets() throws Exception {
    Path archive=zip(Map.of("../escape.owl",rdf("")));
    assertThrows(IOException.class,()->IngestJob.decompress(archive));
    assertFalse(Files.exists(dir.resolve("escape.owl")));
    Path catalogArchive=zip(Map.of("root.owl",rdf("<owl:Ontology rdf:about='urn:root'/>"),"catalog.xml",
        "<catalog><uri name='urn:x' uri='../secret.owl'/></catalog>"));
    Path root=IngestJob.decompress(catalogArchive);
    try(var store=SnapshotStore.openInMemory()) {
      store.initSchema();assertThrows(Exception.class,()->new OwlHierarchyExtractor().extractFromFile(root.toFile(),store));
    }
  }
}
