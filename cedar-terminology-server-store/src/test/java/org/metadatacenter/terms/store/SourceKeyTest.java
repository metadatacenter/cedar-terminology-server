package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class SourceKeyTest {

  @Test
  void normalizesSystemDefaultsToBioPortalAndTrimsAcronym() {
    assertEquals("bioportal", SourceKey.normalizeSystem(null));
    assertEquals("bioportal", SourceKey.normalizeSystem(""));
    assertEquals("bioportal", SourceKey.normalizeSystem("   "));
    assertEquals("agroportal", SourceKey.normalizeSystem("  AgroPortal "));
    assertEquals("fhir", SourceKey.normalizeSystem("FHIR"));

    SourceKey key = SourceKey.of("  OLS ", "  HP  ");
    assertEquals("ols", key.sourceSystem());
    assertEquals("HP", key.acronym());
    assertFalse(key.isBioPortal());
    assertEquals("ols:HP", key.format());
    assertEquals("ols:HP", key.toString());
    assertEquals("ols\u0000HP", key.compoundKey());

    SourceKey bp = SourceKey.bioPortal("NCIT");
    assertTrue(bp.isBioPortal());
    assertEquals("bioportal", bp.sourceSystem());
    assertEquals("NCIT", bp.acronym());
    assertEquals("NCIT", bp.format());
    assertEquals("NCIT", bp.toString());
    assertEquals("bioportal\u0000NCIT", bp.compoundKey());
    assertEquals(bp, SourceKey.of(null, "NCIT"));
    assertEquals(bp, SourceKey.of("", "NCIT"));
  }

  @Test
  void rejectsNullOrBlankAcronym() {
    assertThrows(IllegalArgumentException.class, () -> new SourceKey("bioportal", ""));
    assertThrows(IllegalArgumentException.class, () -> new SourceKey("bioportal", "   "));
    assertThrows(IllegalArgumentException.class, () -> SourceKey.parse("   "));
    assertThrows(IllegalArgumentException.class, () -> SourceKey.of("agroportal", "   "));
  }

  @Test
  void parsesBareAndQualifiedTokens() {
    SourceKey bare = SourceKey.parse("  NCIT  ");
    assertEquals(SourceKey.bioPortal("NCIT"), bare);

    SourceKey qualified = SourceKey.parse("AgroPortal:AGROVOC");
    assertEquals(SourceKey.of("agroportal", "AGROVOC"), qualified);

    SourceKey fhir = SourceKey.parse("fhir:tho-v2-0006");
    assertEquals(SourceKey.of("fhir", "tho-v2-0006"), fhir);

    // Leading or trailing colon is not a valid prefix:acronym separator; falls back to bare bioPortal token
    SourceKey leadingColon = SourceKey.parse(":WEIRD");
    assertEquals(SourceKey.bioPortal(":WEIRD"), leadingColon);

    SourceKey trailingColon = SourceKey.parse("WEIRD:");
    assertEquals(SourceKey.bioPortal("WEIRD:"), trailingColon);
  }

  @Test
  void comparesBySystemThenAcronym() {
    SourceKey a = SourceKey.of("agroportal", "B");
    SourceKey b = SourceKey.of("agroportal", "C");
    SourceKey c = SourceKey.of("bioportal", "A");
    SourceKey d = SourceKey.of("fhir", "tho-v2-0006");

    List<SourceKey> sorted = Stream.of(d, c, b, a).sorted().toList();
    assertEquals(List.of(a, b, c, d), sorted);
    assertEquals(0, a.compareTo(SourceKey.of("AGROPORTAL", "B")));
  }
}
