package org.metadatacenter.terms.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.CatalogStore.OntologyInfo;
import org.metadatacenter.terms.store.CatalogStore.SnapshotInfo;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exact release pins fail closed: a content identity resolves to the snapshot row of that identity in the addressed
 * source, or to nothing, never to a tag, date, declared version or latest release that reads the same.
 */
class ReleaseResolutionTest {

  private static final String HELD = "1".repeat(64);
  private static final String OLDER = "2".repeat(64);
  private static final String MISSING = "3".repeat(64);

  private CatalogStore catalog;

  @BeforeEach
  void setUp() throws Exception {
    catalog = CatalogStore.openInMemory();
    catalog.initSchema();
    for (String sys : List.of("bioportal", "agroportal")) {
      catalog.upsertOntology(new OntologyInfo(sys, "ONT", "Ontology", "urn:" + sys + ":ont", "OWL"));
    }
    // The held release declares a version that reads exactly like the missing identity, and a tag of that name
    // points at the older release. Neither may answer an exact pin of the missing identity.
    catalog.addSnapshot(snapshot("bioportal", HELD, MISSING, "2025-06-01"));
    catalog.addSnapshot(snapshot("bioportal", OLDER, "2025-01-01", "2025-01-01"));
    catalog.setTag("bioportal", "ONT", CatalogStore.TAG_LATEST, HELD);
    catalog.setTag("bioportal", "ONT", MISSING, OLDER);
    // The same content identity held by another authority has a row of its own.
    catalog.addSnapshot(snapshot("agroportal", HELD, "agro-1", "2024-03-01"));
    catalog.setTag("agroportal", "ONT", CatalogStore.TAG_LATEST, HELD);
  }

  @AfterEach
  void tearDown() throws Exception {
    catalog.close();
  }

  private static SnapshotInfo snapshot(String sys, String versionId, String declared, String released) {
    return new SnapshotInfo(versionId, "ONT", declared, released, released + "T00:00:00Z", "OWL", "subsumption", 1, 0,
        "/snapshots/" + sys + "/" + versionId + ".sqlite", "raw-" + sys + versionId, "open", sys);
  }

  @Test
  void anExactPinOfAMissingIdentityIsUnavailableEvenWhenATagAndADeclaredVersionReadTheSame() throws Exception {
    assertTrue(catalog.resolveRelease("bioportal", "ONT", new ReleaseSelector.Exact(MISSING)).isEmpty());
    assertTrue(catalog.resolveRelease("bioportal", "ONT", ReleaseSelector.parse(MISSING)).isEmpty());
    assertTrue(catalog.resolveRelease("bioportal", "ONT", ReleaseSelector.pin(MISSING)).isEmpty());
    // The tag and the declared version are still reachable when asked for as such.
    assertEquals(OLDER, catalog.resolveRelease("bioportal", "ONT", new ReleaseSelector.Tag(MISSING))
        .orElseThrow().snapshot().versionId());
    assertEquals(HELD, catalog.resolveRelease("bioportal", "ONT", new ReleaseSelector.Declared(MISSING))
        .orElseThrow().snapshot().versionId());
  }

  @Test
  void anUpperCaseIdentityIsExactAndComparesLiterally() throws Exception {
    assertInstanceOf(ReleaseSelector.Exact.class, ReleaseSelector.parse("A".repeat(64)));
    assertTrue(catalog.resolveRelease("bioportal", "ONT", ReleaseSelector.parse("A".repeat(64))).isEmpty());
  }

  @Test
  void anExactPinResolvesOnlyWithinItsSource() throws Exception {
    var bioportal = catalog.resolveRelease("bioportal", "ONT", ReleaseSelector.pin(HELD)).orElseThrow();
    var agroportal = catalog.resolveRelease("agroportal", "ONT", ReleaseSelector.pin(HELD)).orElseThrow();
    assertEquals("bioportal", bioportal.snapshot().sourceSystem());
    assertEquals("agroportal", agroportal.snapshot().sourceSystem());
    assertEquals("contentHash", bioportal.matchKind());
    assertTrue(catalog.resolveRelease("agroportal", "ONT", ReleaseSelector.pin(OLDER)).isEmpty());
    assertTrue(catalog.resolveRelease("bioportal", "OTHER", ReleaseSelector.pin(HELD)).isEmpty());
    assertTrue(catalog.resolveExact("bioportal", "ont", HELD).isEmpty(), "acronyms compare exactly");
  }

  @Test
  void discoveryTriesTheIdentifierThenATagThenADateThenADeclaredVersion() throws Exception {
    catalog.addSnapshot(snapshot("bioportal", "short-id", "v9", "2023-01-01"));
    catalog.setTag("bioportal", "ONT", "historic", OLDER);
    assertEquals("short-id", resolve(ReleaseSelector.parse("short-id")));
    assertEquals(OLDER, resolve(ReleaseSelector.parse("historic")));
    assertEquals(OLDER, resolve(ReleaseSelector.parse("2025-03-01")));
    assertEquals("releaseDate", catalog.resolveRelease("bioportal", "ONT", ReleaseSelector.parse("2025-03-01"))
        .orElseThrow().matchKind());
    assertEquals("short-id", resolve(ReleaseSelector.parse("v9")));
    assertEquals(HELD, resolve(ReleaseSelector.parse("latest")));
    assertEquals(HELD, resolve(ReleaseSelector.parse(null)));
    assertTrue(catalog.resolveRelease("bioportal", "ONT", ReleaseSelector.parse("nothing")).isEmpty());
    assertEquals(OLDER, resolve(new ReleaseSelector.AsOfDate("2025-05-31")));
  }

  @Test
  void aPinOfAnyFormIsExactAndLatestIsNotAPin() throws Exception {
    assertInstanceOf(ReleaseSelector.Exact.class, ReleaseSelector.pin("historic"));
    assertInstanceOf(ReleaseSelector.Exact.class, ReleaseSelector.pin("latest"));
    assertInstanceOf(ReleaseSelector.Exact.class, ReleaseSelector.pin("LATEST"));
    assertInstanceOf(ReleaseSelector.Exact.class, ReleaseSelector.pin(" latest "));
    assertEquals(" " + HELD + " ", assertInstanceOf(ReleaseSelector.Exact.class,
        ReleaseSelector.pin(" " + HELD + " ")).versionId());
    assertTrue(catalog.resolveRelease("bioportal", "ONT", ReleaseSelector.pin("latest")).isEmpty());
    assertTrue(catalog.resolveRelease("bioportal", "ONT", ReleaseSelector.pin("LATEST")).isEmpty());
    assertTrue(catalog.resolveRelease("bioportal", "ONT", ReleaseSelector.pin(" " + HELD + " ")).isEmpty());
    assertThrows(IllegalArgumentException.class, () -> ReleaseSelector.pin(""));
    assertThrows(IllegalArgumentException.class, () -> ReleaseSelector.pin("   "));
    assertInstanceOf(ReleaseSelector.Latest.class, ReleaseSelector.pin(null));
    assertInstanceOf(ReleaseSelector.Latest.class, ReleaseSelector.parse("latest"));
    assertInstanceOf(ReleaseSelector.Latest.class, ReleaseSelector.parse(" latest "));
    assertInstanceOf(ReleaseSelector.Discovery.class, ReleaseSelector.parse("historic"));
    assertFalse(ReleaseSelector.isContentHash(HELD.substring(1)));
    assertFalse(ReleaseSelector.isContentHash(HELD.substring(1) + "g"));
    assertThrows(IllegalArgumentException.class, () -> new ReleaseSelector.Exact(" "));
    assertEquals("release " + HELD, ReleaseSelector.pin(HELD).describe());
    assertEquals(List.of("latest", "tag t", "the release current on 2025-01-01", "declared version d", "'x'"),
        List.of(ReleaseSelector.LATEST.describe(), new ReleaseSelector.Tag("t").describe(),
            new ReleaseSelector.AsOfDate("2025-01-01").describe(), new ReleaseSelector.Declared("d").describe(),
            new ReleaseSelector.Discovery("x").describe()));
    assertEquals(java.util.Arrays.asList(null, "t", "2025-01-01", "d", "x", HELD),
        java.util.Arrays.asList(ReleaseSelector.LATEST.requestText(), new ReleaseSelector.Tag("t").requestText(),
            new ReleaseSelector.AsOfDate("2025-01-01").requestText(), new ReleaseSelector.Declared("d").requestText(),
            new ReleaseSelector.Discovery("x").requestText(), ReleaseSelector.pin(HELD).requestText()));
    assertTrue(ReleaseSelector.pin(HELD).exact());
    assertFalse(ReleaseSelector.LATEST.exact());
  }

  @Test
  void aReleaseObservedUnderTwoDeclaredVersionsIsFoundByEither() throws Exception {
    // The second observation of identical content keeps the first row and records its own name on the event.
    catalog.recordIngestEvent(new CatalogStore.IngestEvent("e2", "ONT", OLDER, "ingest", "succeeded", "bioportal", 7,
        "renamed-release", null, null, "2025-07-01T00:00:00Z", null, "2025-07-01T00:00:00Z", null, null, null,
        "bioportal"));
    // A failed event names nothing.
    catalog.recordIngestEvent(new CatalogStore.IngestEvent("e3", "ONT", null, "ingest", "failed", "bioportal", 8,
        "broken-release", null, null, "2025-07-02T00:00:00Z", null, "2025-07-02T00:00:00Z", null, null, "parse",
        "bioportal"));
    assertEquals(OLDER, resolve(new ReleaseSelector.Declared("renamed-release")));
    assertEquals(OLDER, resolve(new ReleaseSelector.Declared("2025-01-01")));
    assertEquals(List.of(OLDER), catalog.releasesDeclaredAs("bioportal", "ONT", "renamed-release").stream()
        .map(SnapshotInfo::versionId).toList());
    assertTrue(catalog.resolveRelease("bioportal", "ONT", new ReleaseSelector.Declared("broken-release")).isEmpty());
    assertTrue(catalog.releasesDeclaredAs("agroportal", "ONT", "renamed-release").isEmpty());
  }

  @Test
  void anAmbiguousDeclaredVersionServesTheNewestAndSaysHowManyMatched() throws Exception {
    catalog.recordIngestEvent(new CatalogStore.IngestEvent("e4", "ONT", HELD, "ingest", "succeeded", "bioportal", 9,
        "2025-01-01", null, null, "2025-07-01T00:00:00Z", null, "2025-07-01T00:00:00Z", null, null, null,
        "bioportal"));
    Optional<CatalogStore.ResolvedRelease> resolved =
        catalog.resolveRelease("bioportal", "ONT", new ReleaseSelector.Declared("2025-01-01"));
    assertEquals(HELD, resolved.orElseThrow().snapshot().versionId());
    assertEquals(2, resolved.get().candidates());
    assertTrue(resolved.get().ambiguous());
    assertEquals("declaredVersion", resolved.get().matchKind());
  }

  /**
   * A date selects by release date alone: the newest release the source dated on or before it. A release with no
   * release date is never selected by date, although its effective date falls back to the day it was ingested.
   * {@code latest} names whatever release its tag names, never the one with the newest date.
   */
  @Test
  void aDateSelectsByReleaseDateAndLatestFollowsOnlyItsTag() throws Exception {
    String undated = "4".repeat(64);
    String newestDated = "5".repeat(64);
    catalog.addSnapshot(new SnapshotInfo(undated, "ONT", "u", null, "2025-03-01T08:00:00Z", "OWL", "subsumption", 1,
        0, "/snapshots/u.sqlite", "raw-u", "open", "bioportal"));
    catalog.addSnapshot(snapshot("bioportal", newestDated, "2026-01-01", "2026-01-01"));
    assertEquals("2025-03-01", catalog.resolveVersion("bioportal", "ONT", undated).orElseThrow().effectiveDate(),
        "the effective date of an undated release is the day it was ingested");

    assertEquals(OLDER, catalog.resolveRelease("bioportal", "ONT", new ReleaseSelector.AsOfDate("2025-03-15"))
        .orElseThrow().snapshot().versionId(), "the undated release ingested on 2025-03-01 is not selected by date");
    assertEquals(HELD, catalog.resolveRelease("bioportal", "ONT", new ReleaseSelector.AsOfDate("2025-12-31"))
        .orElseThrow().snapshot().versionId());
    assertEquals(newestDated, catalog.resolveRelease("bioportal", "ONT", new ReleaseSelector.AsOfDate("2026-01-01"))
        .orElseThrow().snapshot().versionId(), "the release dated on the day is included");
    assertTrue(catalog.resolveRelease("bioportal", "ONT", new ReleaseSelector.AsOfDate("2024-12-31")).isEmpty(),
        "nothing was released by then");

    // Adding a release with a newer date does not move latest.
    assertEquals(HELD, catalog.resolveRelease("bioportal", "ONT", ReleaseSelector.LATEST).orElseThrow()
        .snapshot().versionId());
  }

  /**
   * A release ingested long after it was published is placed by its release date. Of two releases with the same
   * date, the later ingest wins, and the identifier breaks a tie of both. A newer release held back as a candidate
   * and a deliberate rollback of {@code latest} change only the tag: neither moves a date selection, and an exact pin
   * of any of them still resolves.
   */
  @Test
  void historicalIngestionEqualDatesHeldCandidatesAndRollbacksKeepTheirMeanings() throws Exception {
    String historical = "6".repeat(64);
    catalog.addSnapshot(new SnapshotInfo(historical, "ONT", "0.9", "2024-06-01", "2026-12-01T00:00:00Z", "OWL",
        "subsumption", 1, 0, "/snapshots/h.sqlite", "raw-h", "open", "bioportal"));
    assertEquals(historical, resolve(new ReleaseSelector.AsOfDate("2024-12-31")),
        "a late ingest is placed by its release date");
    assertEquals("2024-06-01", catalog.resolveVersion("bioportal", "ONT", historical).orElseThrow().effectiveDate());

    String sameDayEarlier = "7".repeat(64);
    String sameDayLater = "8".repeat(64);
    catalog.addSnapshot(new SnapshotInfo(sameDayEarlier, "ONT", "1.1", "2025-09-01", "2025-09-02T00:00:00Z", "OWL",
        "subsumption", 1, 0, "/snapshots/a.sqlite", "raw-a", "open", "bioportal"));
    catalog.addSnapshot(new SnapshotInfo(sameDayLater, "ONT", "1.1", "2025-09-01", "2025-09-03T00:00:00Z", "OWL",
        "subsumption", 1, 0, "/snapshots/b.sqlite", "raw-b", "open", "bioportal"));
    assertEquals(sameDayLater, resolve(new ReleaseSelector.AsOfDate("2025-09-30")), "the later ingest of one day");

    // A candidate held back is reachable by its identifier only.
    String candidate = "9".repeat(64);
    catalog.addSnapshot(snapshot("bioportal", candidate, "2.0", "2026-02-01"));
    assertEquals(HELD, resolve(ReleaseSelector.LATEST));
    assertEquals(candidate, resolve(ReleaseSelector.parse(candidate)));

    // Rolling latest back to an older release moves the tag and nothing else.
    catalog.setTag("bioportal", "ONT", CatalogStore.TAG_LATEST, OLDER);
    assertEquals(OLDER, resolve(ReleaseSelector.LATEST));
    assertEquals(candidate, resolve(new ReleaseSelector.AsOfDate("2026-06-01")),
        "a date answers what had been published, not what latest named");
    assertEquals(HELD, resolve(ReleaseSelector.parse(HELD)), "the rolled-back release keeps its pin");
  }

  @Test
  void anIsoDatePrefixMustBeACalendarDate() {
    assertEquals(Optional.of("2024-02-29"), CatalogStore.isoDatePrefix("2024-02-29T10:00:00Z"));
    assertTrue(CatalogStore.isoDatePrefix("2023-02-29").isEmpty());
    assertTrue(CatalogStore.isoDatePrefix("2024-01").isEmpty());
    assertTrue(CatalogStore.isoDatePrefix(null).isEmpty());
  }

  private String resolve(ReleaseSelector selector) throws Exception {
    return catalog.resolveRelease("bioportal", "ONT", selector).orElseThrow().snapshot().versionId();
  }
}
