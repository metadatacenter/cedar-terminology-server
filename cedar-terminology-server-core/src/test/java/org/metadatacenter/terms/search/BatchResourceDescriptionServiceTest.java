package org.metadatacenter.terms.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;
import org.metadatacenter.util.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

class BatchResourceDescriptionServiceTest {
  private static final ObjectMapper JSON = JsonMapper.STRICT_MAPPER;
  @TempDir Path dir;

  @Test void rejectsInvalidEnvelopesAndDuplicateOrAmbiguousKeys() {
    assertInvalidStatus(400, null);
    assertInvalidStatus(400, new byte[0]);
    assertInvalidStatus(400, "   ".getBytes(StandardCharsets.UTF_8));
    assertInvalidStatus(400, "[]".getBytes(StandardCharsets.UTF_8));
    assertInvalidStatus(400, "{}".getBytes(StandardCharsets.UTF_8));
    assertInvalidStatus(400, "{\"items\":[]}".getBytes(StandardCharsets.UTF_8));
    assertInvalidStatus(400, "{\"items\":{},\"extra\":1}".getBytes(StandardCharsets.UTF_8));
    assertInvalidStatus(400, ("{\"items\":[{\"key\":\"k1\",\"reference\":{\"type\":\"ontology\","
        + "\"sourceAcronym\":\"EX\"}}],\"extra\":true}").getBytes(StandardCharsets.UTF_8));
    // Trailing garbage and duplicate JSON properties
    assertInvalidStatus(400, ("{\"items\":[{\"key\":\"k1\",\"reference\":{\"type\":\"ontology\","
        + "\"sourceAcronym\":\"EX\"}}]} trailing").getBytes(StandardCharsets.UTF_8));
    assertInvalidStatus(400, ("{\"items\":[{\"key\":\"k1\",\"reference\":{\"type\":\"ontology\","
        + "\"sourceAcronym\":\"EX\"}}],\"items\":[]}").getBytes(StandardCharsets.UTF_8));
    assertInvalidStatus(400, ("{\"items\":[{\"key\":\"k1\",\"key\":\"k2\",\"reference\":{\"type\":\"ontology\","
        + "\"sourceAcronym\":\"EX\"}}]}").getBytes(StandardCharsets.UTF_8));
    // Non-object item and extra item property
    assertInvalidStatus(400, "{\"items\":[\"not-an-object\"]}".getBytes(StandardCharsets.UTF_8));
    assertInvalidStatus(400, ("{\"items\":[{\"key\":\"k1\",\"reference\":{\"type\":\"ontology\","
        + "\"sourceAcronym\":\"EX\"},\"extra\":1}]}").getBytes(StandardCharsets.UTF_8));
    // Missing, empty, non-string, whitespace-padded, control, format, and oversized keys
    assertInvalidStatus(400, "{\"items\":[{\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\"EX\"}}]}"
        .getBytes(StandardCharsets.UTF_8));
    assertInvalidStatus(400, "{\"items\":[{\"key\":123,\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\"EX\"}}]}"
        .getBytes(StandardCharsets.UTF_8));
    for (String badKey : List.of("", " ", " k1", "k1 ", "\u00A0k1", "k\n1", "k\t1", "k\u00001", "k\u200B1",
        "a".repeat(BatchResourceDescription.MAX_KEY_LENGTH + 1))) {
      ObjectNode root = JSON.createObjectNode();
      ObjectNode item = root.putArray("items").addObject();
      item.put("key", badKey);
      item.putObject("reference").put("type", "ontology").put("sourceAcronym", "EX");
      assertInvalidStatus(400, root.toString().getBytes(StandardCharsets.UTF_8));
    }
    // Exact duplicate keys
    assertInvalidStatus(400, ("{\"items\":["
        + "{\"key\":\"dup\",\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\"EX\"}},"
        + "{\"key\":\"dup\",\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\"EX\"}}]}")
        .getBytes(StandardCharsets.UTF_8));
    // Ambiguous Unicode NFC vs NFD colliding keys
    ObjectNode unicodeRoot = JSON.createObjectNode();
    ArrayNode unicodeItems = unicodeRoot.putArray("items");
    unicodeItems.addObject().put("key", "caf\u00e9").putObject("reference").put("type", "ontology").put("sourceAcronym", "EX");
    unicodeItems.addObject().put("key", "cafe\u0301").putObject("reference").put("type", "ontology").put("sourceAcronym", "EX");
    assertInvalidStatus(400, unicodeRoot.toString().getBytes(StandardCharsets.UTF_8));
    // Oversized item count (101 items)
    ObjectNode overCount = JSON.createObjectNode();
    ArrayNode items = overCount.putArray("items");
    for (int i = 0; i <= BatchResourceDescription.MAX_ITEMS; i++) {
      items.addObject().put("key", "k" + i).putObject("reference").put("type", "ontology").put("sourceAcronym", "EX");
    }
    assertInvalidStatus(400, overCount.toString().getBytes(StandardCharsets.UTF_8));
    // Oversized request bytes
    var oversized = assertThrows(TerminologyLinksContract.InvalidBatchRequestException.class,
        () -> TerminologyLinksContract.readBatchRequest("{\"items\":[]}".getBytes(StandardCharsets.UTF_8), 4));
    assertEquals(413, oversized.statusCode());
    // Max-length key (128 chars) is accepted
    ObjectNode maxKey = JSON.createObjectNode();
    maxKey.putArray("items").addObject().put("key", "k".repeat(BatchResourceDescription.MAX_KEY_LENGTH))
        .putObject("reference").put("type", "ontology").put("sourceAcronym", "EX");
    assertEquals(1, TerminologyLinksContract.readBatchRequest(maxKey).size());
  }

  @Test void resolvesBatchInDeterministicOrderWithDeduplicationAndIndependentErrors() throws Exception {
    try (var catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("DOID", "Disease Ontology", "http://purl.obolibrary.org/obo/doid", "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("EPA-PFAS", "EPA PFAS", "https://metadatacenter.org/terminology/value-sets/epa-pfas", "custom"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("BROKEN", "Broken", "urn:source:broken", "OWL"));

      Path doidV1 = createSnapshot("doid-v1.sqlite",
          new SourcePresentation("bioportal", "BioPortal",
              Map.of(
                  "class", new SourcePresentation.LinkPattern("https://bioportal.example/v1/class/{termIri}", null),
                  "branch", new SourcePresentation.LinkPattern("https://bioportal.example/v1/branch/{termBaseIri}", null),
                  "ontology", new SourcePresentation.LinkPattern("https://bioportal.example/v1/ontology/{sourceAcronym}", null)),
              Map.of()),
          List.of("http://purl.obolibrary.org/obo/DOID_4", "http://purl.obolibrary.org/obo/DOID_9351"));
      Path doidV2 = createSnapshot("doid-v2.sqlite",
          new SourcePresentation("bioportal", "BioPortal",
              Map.of(
                  "class", new SourcePresentation.LinkPattern("https://bioportal.example/v2/class/{termIri}", null),
                  "branch", new SourcePresentation.LinkPattern("https://bioportal.example/v2/branch/{termBaseIri}", null)),
              Map.of()),
          List.of("http://purl.obolibrary.org/obo/DOID_4", "http://purl.obolibrary.org/obo/DOID_9351"));
      Path epaV1 = createSnapshot("epa-v1.sqlite",
          new SourcePresentation("epa", "EPA",
              Map.of("class", new SourcePresentation.LinkPattern("{termIriRaw}", null)),
              Map.of(
                  "urn:epa:533", new SourcePresentation.LinkPattern("https://cdxapps.epa.gov/list/477", null),
                  "urn:epa:537", new SourcePresentation.LinkPattern("https://cdxapps.epa.gov/list/475", null))),
          List.of("urn:epa:533", "urn:epa:537", "https://comptox.epa.gov/dashboard/chemical/details/DTXSID8031865"));
      Path broken = dir.resolve("broken.sqlite");
      try (var store = SnapshotStore.openFile(broken.toString())) {
        store.initSchema();
        store.addConcept("urn:broken:1", "Broken");
        store.setMeta(SourcePresentation.META_KEY, "{not-valid-json");
      }

      catalog.addSnapshot(new CatalogStore.SnapshotInfo("doid-hash-v1", "DOID", "2025-01-01", "2025-01-02", "2025-01-03",
          "OWL", "subsumption", 2, 1, doidV1.toString(), "raw1", "public"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("doid-hash-v2", "DOID", "2026-01-01", "2026-01-02", "2026-01-03",
          "OWL", "subsumption", 2, 1, doidV2.toString(), "raw2", "public"));
      catalog.setTag("DOID", CatalogStore.TAG_LATEST, "doid-hash-v2");
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("epa-hash-v1", "EPA-PFAS", "2026-10", "2026-10-27", "2026-10-27",
          "custom", "membership", 3, 2, epaV1.toString(), "raw-epa", "public"));
      catalog.setTag("EPA-PFAS", CatalogStore.TAG_LATEST, "epa-hash-v1");
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("broken-v1", "BROKEN", "1", "2026-01-01", "2026-01-01",
          "OWL", "subsumption", 1, 0, broken.toString(), "raw-b", "public"));
      catalog.setTag("BROKEN", CatalogStore.TAG_LATEST, "broken-v1");

      try (var provider = new CountingProvider(catalog, Set.of("DOID", "EPA-PFAS", "BROKEN"))) {
        var service = new ResourceDescriptionService(provider);
        String rawRequest = """
            {
              "items": [
                { "key": "doid-v1-a", "reference": { "type": "class", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_4", "version": { "id": "doid-hash-v1" } } },
                { "key": "doid-v1-reordered", "reference": { "version": { "declaredVersion": "2025-01-01", "id": "doid-hash-v1" }, "termIri": "http://purl.obolibrary.org/obo/DOID_4", "sourceAcronym": "DOID", "sourceSystem": "bioportal", "type": "class" } },
                { "key": "doid-v2-same-iri", "reference": { "type": "class", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_4", "version": { "id": "doid-hash-v2" } } },
                { "key": "doid-branch-same-iri", "reference": { "type": "branch", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termBaseIri": "http://purl.obolibrary.org/obo/DOID_4", "version": { "id": "doid-hash-v1" } } },
                { "key": "doid-latest-explicit", "reference": { "type": "class", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_9351", "version": "latest" } },
                { "key": "doid-latest-omitted", "reference": { "type": "class", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_9351" } },
                { "key": "epa-set-1", "reference": { "type": "valueSet", "sourceSystem": "epa", "sourceAcronym": "EPA-PFAS", "termBaseIri": "urn:epa:533" } },
                { "key": "epa-set-2", "reference": { "type": "valueSet", "sourceSystem": "epa", "sourceAcronym": "EPA-PFAS", "termBaseIri": "urn:epa:537" } },
                { "key": "missing-pin", "reference": { "type": "class", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_4", "version": { "id": "missing-pin-hash" } } },
                { "key": "unknown-term", "reference": { "type": "class", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_999999", "version": { "id": "doid-hash-v1" } } },
                { "key": "malformed-extra", "reference": { "type": "class", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_4", "epa": "forbidden" } },
                { "key": "missing-ref" },
                { "key": "sql-failure", "reference": { "type": "class", "sourceAcronym": "BROKEN", "termIri": "urn:broken:1", "version": { "id": "broken-v1" } } }
              ]
            }
            """;

        var parsed = TerminologyLinksContract.readBatchRequest(rawRequest.getBytes(StandardCharsets.UTF_8));
        var response = service.describeBatch(parsed);
        assertEquals(13, response.results().size());
        assertEquals(
            List.of("doid-v1-a", "doid-v1-reordered", "doid-v2-same-iri", "doid-branch-same-iri",
                "doid-latest-explicit", "doid-latest-omitted", "epa-set-1", "epa-set-2",
                "missing-pin", "unknown-term", "malformed-extra", "missing-ref", "sql-failure"),
            response.results().stream().map(BatchResourceDescription.Result::key).toList());

        // Exact duplicates (including reordered keys and "latest" vs omitted) executed once each:
        // Two malformed items, two duplicates and one missing pin need no snapshot open.
        assertEquals(8, provider.forOntologyCalls);

        Map<String, BatchResourceDescription.Result> byKey = new java.util.HashMap<>();
        for (var r : response.results()) byKey.put(r.key(), r);

        // Reordered duplicate matches first item exactly and matches single-resource describe()
        var v1a = requireNonNull(resultOf(byKey, "doid-v1-a").description());
        var v1b = requireNonNull(resultOf(byKey, "doid-v1-reordered").description());
        assertEquals(v1a, v1b);
        assertEquals(service.describe(requireNonNull(parsed.get(0).reference())), v1a);
        assertEquals("doid-hash-v1", requireNonNull(v1a.constraint().version()).id());
        assertEquals("https://bioportal.example/v1/class/http%3A%2F%2Fpurl.obolibrary.org%2Fobo%2FDOID_4",
            requireNonNull(v1a.links()).landingPage());

        // Same identifier across different pins resolves distinct versions & links
        var v2 = requireNonNull(resultOf(byKey, "doid-v2-same-iri").description());
        assertEquals("doid-hash-v2", requireNonNull(v2.constraint().version()).id());
        assertEquals("https://bioportal.example/v2/class/http%3A%2F%2Fpurl.obolibrary.org%2Fobo%2FDOID_4",
            requireNonNull(v2.links()).landingPage());

        // Branch vs class for same identifier stay distinct
        var branch = requireNonNull(resultOf(byKey, "doid-branch-same-iri").description());
        assertEquals("branch", branch.constraint().type());
        assertEquals("https://bioportal.example/v1/branch/http%3A%2F%2Fpurl.obolibrary.org%2Fobo%2FDOID_4",
            requireNonNull(branch.links()).landingPage());

        // Explicit "latest" and omitted version deduplicate and resolve current tag
        var latestA = requireNonNull(resultOf(byKey, "doid-latest-explicit").description());
        var latestB = requireNonNull(resultOf(byKey, "doid-latest-omitted").description());
        assertEquals(latestA, latestB);
        assertEquals("doid-hash-v2", requireNonNull(latestA.constraint().version()).id());

        // Union sets keep separate descriptors and links
        assertEquals("https://cdxapps.epa.gov/list/477",
            requireNonNull(requireNonNull(resultOf(byKey, "epa-set-1").description()).links()).landingPage());
        assertEquals("https://cdxapps.epa.gov/list/475",
            requireNonNull(requireNonNull(resultOf(byKey, "epa-set-2").description()).links()).landingPage());

        // Every returned description satisfies the closed links/description contract with no errors in links
        for (var r : response.results()) {
          if (r.description() != null) {
            assertNull(r.error());
            assertTrue(TerminologyLinksContract.violations("ResourceDescription", JSON.valueToTree(r.description())).isEmpty());
          } else {
            assertNotNull(r.error());
          }
        }

        // Missing pin -> 404, never substitutes latest
        var missingPin = requireNonNull(resultOf(byKey, "missing-pin").error());
        assertEquals(404, missingPin.statusCode);
        assertEquals("The requested version is not held", missingPin.message);

        // Unknown term -> 404
        var unknownTerm = requireNonNull(resultOf(byKey, "unknown-term").error());
        assertEquals(404, unknownTerm.statusCode);

        // Malformed references -> 400 independently
        assertEquals(400, requireNonNull(resultOf(byKey, "malformed-extra").error()).statusCode);
        assertEquals(400, requireNonNull(resultOf(byKey, "missing-ref").error()).statusCode);

        // Transient store/SQL failure -> 500 with UUID errorId and safe message (no raw SQL or JSON parse detail)
        var sqlFailure = requireNonNull(resultOf(byKey, "sql-failure").error());
        assertEquals(500, sqlFailure.statusCode);
        assertEquals("Could not describe the terminology resource", sqlFailure.message);
        assertDoesNotThrow(() -> UUID.fromString(requireNonNull(sqlFailure.errorId)));
        String serialized = JSON.writeValueAsString(response);
        assertFalse(serialized.contains("Invalid stored resource presentation"));
        assertFalse(serialized.contains("not-valid-json"));
        assertFalse(serialized.contains("SELECT"));
      }
    }
  }

  @Test void hidesRawSqlMessagesOnTransientStoreFailure() throws Exception {
    try (var catalog = CatalogStore.openFile(dir.resolve("catalog-sql.sqlite").toString())) {
      catalog.initSchema();
      Path file = createSnapshot("ok.sqlite",
          new SourcePresentation("bioportal", "BioPortal",
              Map.of("class", new SourcePresentation.LinkPattern("https://example.org/{termIri}", null)), Map.of()),
          List.of("urn:ok:1"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("OK", "Ok", "urn:source:ok", "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("SQLFAIL", "Fail", "urn:source:fail", "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("ok-v1", "OK", "1", "2026-01-01", "2026-01-01",
          "OWL", "subsumption", 1, 0, file.toString(), "r1", "public"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("fail-v1", "SQLFAIL", "1", "2026-01-01", "2026-01-01",
          "OWL", "subsumption", 1, 0, file.toString(), "r2", "public"));
      catalog.setTag("OK", CatalogStore.TAG_LATEST, "ok-v1");
      catalog.setTag("SQLFAIL", CatalogStore.TAG_LATEST, "fail-v1");

      try (var provider = new CatalogSnapshotProvider(catalog, Set.of("OK", "SQLFAIL")) {
        @Override public Optional<CatalogStore.SnapshotInfo> snapshotInfo(String ontology, @Nullable String version)
            throws SQLException {
          if ("SQLFAIL".equals(ontology)) {
            throw new SQLException("SQLITE_BUSY: SELECT * FROM private_snapshot_table WHERE id=1");
          }
          return super.snapshotInfo(ontology, version);
        }
      }) {
        var service = new ResourceDescriptionService(provider);
        var parsed = TerminologyLinksContract.readBatchRequest(("""
            {"items":[
              {"key":"fail","reference":{"type":"class","sourceAcronym":"SQLFAIL","termIri":"urn:ok:1","version":{"id":"fail-v1"}}},
              {"key":"ok","reference":{"type":"class","sourceAcronym":"OK","termIri":"urn:ok:1","version":{"id":"ok-v1"}}}
            ]}""").getBytes(StandardCharsets.UTF_8));
        var response = service.describeBatch(parsed);
        assertEquals(500, requireNonNull(response.results().get(0).error()).statusCode);
        assertNotNull(requireNonNull(response.results().get(0).error()).errorId);
        assertNotNull(response.results().get(1).description());
        String wire = JSON.writeValueAsString(response);
        assertFalse(wire.contains("SQLITE_BUSY"));
        assertFalse(wire.contains("SELECT"));
        assertFalse(wire.contains("private_snapshot_table"));
      }
    }
  }

  @Test void latestStaysBoundToOneSnapshotAcrossARefreshWithinTheBatch() throws Exception {
    try (var catalog = CatalogStore.openFile(dir.resolve("refresh.sqlite").toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("TEST", "Test", "urn:source:test", "OWL"));
      for (String id : List.of("v1", "v2")) {
        var file = createSnapshot(id + ".sqlite", new SourcePresentation("test", "Test", Map.of(), Map.of()),
            List.of("urn:" + id + ":1", "urn:" + id + ":2"));
        catalog.addSnapshot(new CatalogStore.SnapshotInfo(id, "TEST", id, "2026-01-01", "2026-01-01",
            "OWL", "subsumption", 2, 0, file.toString(), "raw-" + id, "public"));
      }
      catalog.setTag("TEST", CatalogStore.TAG_LATEST, "v1");
      try (var provider = new CatalogSnapshotProvider(catalog, Set.of("TEST")) {
        @Override public Optional<CatalogStore.SnapshotInfo> snapshotInfo(String ontology, @Nullable String version)
            throws SQLException {
          var info = super.snapshotInfo(ontology, version);
          if (version == null || CatalogStore.TAG_LATEST.equals(version)) {
            catalog.setTag("TEST", CatalogStore.TAG_LATEST, "v2");
          }
          return info;
        }
      }) {
        var service = new ResourceDescriptionService(provider);
        var items = TerminologyLinksContract.readBatchRequest("""
            {"items":[
              {"key":"one","reference":{"type":"class","sourceAcronym":"TEST","termIri":"urn:v1:1"}},
              {"key":"two","reference":{"type":"class","sourceAcronym":"TEST","termIri":"urn:v1:2","version":"latest"}}
            ]}
            """.getBytes(StandardCharsets.UTF_8));
        var first = service.describeBatch(items);
        assertEquals(2, first.results().size());
        for (var result : first.results()) {
          assertEquals("v1", requireNonNull(requireNonNull(result.description()).constraint().version()).id());
        }
        // A later batch must see the refresh and must not resolve either v1-only term.
        for (var result : service.describeBatch(items).results()) {
          assertEquals(404, requireNonNull(result.error()).statusCode);
        }
      }
    }
  }

  private Path createSnapshot(String name, SourcePresentation profile, List<String> concepts) throws Exception {
    Path file = dir.resolve(name);
    try (var store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      for (String iri : concepts) {
        store.addConcept(iri, "Label " + iri);
      }
      store.setMeta(SourcePresentation.META_KEY, JSON.writeValueAsString(profile));
    }
    return file;
  }

  private static BatchResourceDescription.Result resultOf(
      Map<String, BatchResourceDescription.Result> byKey, String key) {
    return requireNonNull(byKey.get(key), () -> "missing result for key " + key);
  }

  private static void assertInvalidStatus(int expectedStatus, byte @Nullable [] raw) {
    var ex = assertThrows(TerminologyLinksContract.InvalidBatchRequestException.class,
        () -> TerminologyLinksContract.readBatchRequest(raw));
    assertEquals(expectedStatus, ex.statusCode());
  }

  private static final class CountingProvider extends CatalogSnapshotProvider {
    int forOntologyCalls;

    CountingProvider(CatalogStore catalog, Set<String> allowed) {
      super(catalog, allowed);
    }

    @Override
    public Optional<SnapshotStore> forOntology(@Nullable String ontology, @Nullable String version) {
      forOntologyCalls++;
      return super.forOntology(ontology, version);
    }
  }
}
