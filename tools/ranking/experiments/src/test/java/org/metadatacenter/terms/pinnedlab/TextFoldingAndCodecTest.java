package org.metadatacenter.terms.pinnedlab;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.StoreOracleBridge;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies low-level primitives: delta-varint posting codec, Unicode/UTF-8 prefix bounds against
 * SQLite BINARY collation, and whole-word extraction parity with {@code cedar_short_rank}.
 */
public class TextFoldingAndCodecTest {

  @Test
  public void deltaVarintRoundTripAndSetOperations() {
    long[] a = new long[]{1, 2, 5, 130, 16_500, 120_000, 250_001};
    long[] b = new long[]{2, 4, 5, 100, 130, 500, 900, 1_200, 5_000, 16_500, 99_999, 120_000, 250_000, 250_001, 300_000};

    var writer = new DeltaVarintCodec.StreamWriter();
    for (long id : a) writer.add(id, 100);
    assertFalse(writer.capped());
    assertEquals(a.length, writer.count());
    assertArrayEquals(a, DeltaVarintCodec.decode(writer.toBytesOrNull(), writer.count()));

    // Verify capping frees posting buffer while preserving exact df count
    var capped = new DeltaVarintCodec.StreamWriter();
    for (long id = 1; id <= 50; id++) capped.add(id, 10);
    assertTrue(capped.capped());
    assertEquals(50, capped.count());
    assertNull(capped.toBytesOrNull());

    assertArrayEquals(new long[]{2, 5, 130, 16_500, 120_000, 250_001}, DeltaVarintCodec.intersect(a, b));
    assertArrayEquals(new long[]{2, 5, 130, 16_500, 120_000, 250_001}, DeltaVarintCodec.intersect(b, a));
    assertArrayEquals(new long[]{1, 2, 4, 5, 100, 130, 500, 900, 1_200, 5_000, 16_500, 99_999, 120_000, 250_000, 250_001, 300_000},
        DeltaVarintCodec.union(a, b));
  }

  @Test
  public void asciiLowerAndReversePreserveNonAsciiAndSupplementaryCodePoints() {
    assertEquals("ab_é_É_σ_Σ_🧬", TextFolding.asciiLower("AB_é_É_σ_Σ_🧬"));
    assertEquals("b🧬a", TextFolding.reverseCodePoints("a🧬b"));
    assertEquals("🧬a", TextFolding.truncateCodePoints("🧬abc", 2));
    assertEquals("🧬", TextFolding.firstCodePoint("🧬abc"));

    Set<String> g1 = new LinkedHashSet<>();
    Set<String> g2 = new LinkedHashSet<>();
    TextFolding.collectGrams("A🧬b\0hidden", g1, g2);
    assertEquals(Set.of("a", "🧬", "b"), g1);
    assertEquals(Set.of("a🧬", "🧬b"), g2);
  }

  @Test
  public void utf8PrefixBoundsMatchSqliteLikeExactlyAcrossUnicodeAndSmp() throws Exception {
    List<String> strings = List.of(
        "a", "ab", "ac", "a/", "a#", "a0", "a$", "é", "éa", "É", "Éa",
        "α", "α1", "β", "細胞", "細胞分化", "🧬", "🧬a", "🧬🧬", "😁", "𝟙", "𝕏",
        "a\uD7FFz", "a\uE000z", "a\uFFFFz", "a\uD83E\uDDECz"
    );
    List<String> prefixes = List.of("a", "ab", "a/", "a#", "é", "É", "α", "細胞", "🧬", "a\uD7FF", "a\uFFFF");

    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:");
         var st = db.createStatement()) {
      st.executeUpdate("CREATE TABLE t (k TEXT PRIMARY KEY) WITHOUT ROWID");
      try (var ins = db.prepareStatement("INSERT OR IGNORE INTO t VALUES (?)")) {
        for (String s : strings) {
          ins.setString(1, TextFolding.asciiLower(s));
          ins.addBatch();
        }
        ins.executeBatch();
      }
      for (String pfx : prefixes) {
        String pLower = TextFolding.asciiLower(pfx);
        String upper = TextFolding.nextUtf8PrefixBound(pLower);
        List<String> byRange = new ArrayList<>();
        String rangeSql = upper != null
            ? "SELECT k FROM t WHERE k >= ? AND k < ? ORDER BY k"
            : "SELECT k FROM t WHERE k >= ? ORDER BY k";
        try (var ps = db.prepareStatement(rangeSql)) {
          ps.setString(1, pLower);
          if (upper != null) ps.setString(2, upper);
          try (var rs = ps.executeQuery()) {
            while (rs.next()) byRange.add(rs.getString(1));
          }
        }
        List<String> byLike = new ArrayList<>();
        try (var ps = db.prepareStatement("SELECT k FROM t WHERE k LIKE ? ESCAPE '\\' ORDER BY k")) {
          ps.setString(1, pLower.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
          try (var rs = ps.executeQuery()) {
            while (rs.next()) byLike.add(rs.getString(1));
          }
        }
        assertEquals(byLike, byRange, "Prefix bound mismatch for " + pfx);
      }
    }
  }

  @Test
  public void extractShortWholeWordsMatchesCedarShortRankTier1AcrossAllSeparators() throws Exception {
    List<String> separators = List.of("", " ", ",", "-", "(", ")", "/", ";", ":", ".", "'", "[", "]",
        "_", "%", "?", "*", "β", "x", "\n", "\t", "\0", "🧬");
    List<String> words = List.of("a", "ce", "c1", "9");

    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      StoreOracleBridge.registerShortRank(db);
      try (var ps = db.prepareStatement("SELECT cedar_short_rank(?, ?)")) {
        for (String w : words) {
          for (String left : separators) {
            for (String right : separators) {
              for (String label : List.of(
                  left + w.toUpperCase(java.util.Locale.ROOT) + right,
                  "prefix " + left + w + right + " suffix",
                  "x" + w + " " + w + "x" + left + w + right)) {
                ps.setString(1, label);
                ps.setString(2, w);
                try (var rs = ps.executeQuery()) {
                  assertTrue(rs.next());
                  boolean sqlIsTier1 = rs.getInt(1) == 1;
                  boolean extracted = TextFolding.extractShortWholeWords(label).contains(w);
                  assertEquals(sqlIsTier1, extracted,
                      "Whole-word mismatch for word='" + w + "' label=" + Arrays.toString(label.toCharArray()));
                }
              }
            }
          }
        }
      }
    }
  }
}
