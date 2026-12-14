package org.metadatacenter.terms.store;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * Package-local bridge exposing read-only helpers on the live server
 * {@link SnapshotStore} and {@link SnapshotLabelIndex} oracle classes without modifying them.
 */
public final class StoreOracleBridge {
  private StoreOracleBridge() {}

  public static boolean hasLabelIndex(SnapshotStore store) throws SQLException {
    return store.hasLabelIndex();
  }

  public static boolean hasLabelTable(SnapshotStore store) throws SQLException {
    return store.hasLabelTable();
  }

  public static String candidateTrigrams(String query, String commonPrefix) {
    return SnapshotStore.candidateTrigrams(query, commonPrefix);
  }

  public static List<String> searchWords(String query) {
    return SnapshotStore.searchWords(query);
  }

  public static String wordForm(String column) {
    return SnapshotStore.wordForm(column);
  }

  public static String rankWords(List<String> words, boolean whole, List<Object> params) {
    return SnapshotStore.rankWords(words, whole, params);
  }

  public static void registerShortRank(Connection db) throws SQLException {
    SnapshotStore.registerShortRank(db);
  }

  public static Path trigramFileFor(Path snapshot) {
    return SnapshotLabelIndex.fileFor(snapshot);
  }
}
