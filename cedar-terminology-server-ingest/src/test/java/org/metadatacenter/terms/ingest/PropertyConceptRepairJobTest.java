package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.SnapshotStore;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The repair stores a rebuild only when it differs from the served snapshot by declared properties alone. */
public class PropertyConceptRepairJobTest {

  private static final String BASE = "http://ex/fields/";

  private static SnapshotStore snapshot(boolean withField, String unitLabel) throws Exception {
    SnapshotStore store = SnapshotStore.openInMemory();
    store.initSchema();
    store.addConcept(BASE + "unit", unitLabel, false, null);
    store.addConcept(BASE + "mm", "mm", false, null);
    if (withField) {
      store.addConcept(BASE + "sample_id", "sample_id", false, null);
      store.addLabels(List.of(new SnapshotStore.LabelRow(BASE + "sample_id", "skos:prefLabel", "", "sample_id")));
    }
    store.addLabels(List.of(new SnapshotStore.LabelRow(BASE + "unit", "skos:prefLabel", "en", unitLabel)));
    store.addEdge(BASE + "mm", BASE + "unit", "hierarchy");
    store.materialize();
    return store;
  }

  private static List<String> compare(SnapshotStore served, SnapshotStore rebuilt, Set<String> declared)
      throws Exception {
    Set<String> before = new HashSet<>();
    served.allConceptStates().forEach(s -> before.add(s.iri()));
    Set<String> after = new HashSet<>();
    rebuilt.allConceptStates().forEach(s -> after.add(s.iri()));
    Set<String> gone = new HashSet<>(before);
    gone.removeAll(after);
    return PropertyConceptRepairJob.compare(served, rebuilt, before, after, gone, declared);
  }

  @Test
  public void removalReachesTheIdentityOfASnapshotThatNeverHeldTheConcept() throws Exception {
    try (SnapshotStore served = snapshot(true, "Unit"); SnapshotStore clean = snapshot(false, "Unit")) {
      served.addEdge(BASE + "sample_id", BASE + "unit", "hierarchy");
      served.materialize();
      assertEquals(List.of(BASE + "mm", BASE + "sample_id"), served.descendants(BASE + "unit"));
      served.removeConcepts(List.of(BASE + "sample_id", BASE + "absent"));
      assertEquals(clean.normalizedContentHash(true), served.normalizedContentHash(true));
      assertEquals(List.of(BASE + "unit"), served.roots());
      assertEquals(List.of(BASE + "mm"), served.descendants(BASE + "unit"));
      assertEquals(List.of(), served.allLabels().stream().filter(l -> l.conceptIri().equals(BASE + "sample_id")).toList());
    }
  }

  @Test
  public void aConceptUnderARemovedPropertyBecomesARoot() throws Exception {
    // HIVHPVSCHISTOSOM files its districts under "District", which it declares an object property.
    try (SnapshotStore served = snapshot(false, "Unit")) {
      served.addConcept(BASE + "district", "District", false, null);
      served.addConcept(BASE + "lira", "Lira", false, null);
      served.addEdge(BASE + "lira", BASE + "district", "hierarchy");
      served.materialize();
      assertEquals(List.of(BASE + "district", BASE + "unit"), served.roots().stream().sorted().toList());
      served.removeConcepts(List.of(BASE + "district"));
      assertEquals(List.of(BASE + "lira", BASE + "unit"), served.roots().stream().sorted().toList());
    }
  }

  @Test
  public void removingOnlyDeclaredPropertiesIsNotDrift() throws Exception {
    try (SnapshotStore served = snapshot(true, "Unit"); SnapshotStore rebuilt = snapshot(false, "Unit")) {
      assertEquals(List.of(), compare(served, rebuilt, Set.of(BASE + "sample_id")));
    }
  }

  @Test
  public void removingAnUndeclaredConceptIsDrift() throws Exception {
    try (SnapshotStore served = snapshot(true, "Unit"); SnapshotStore rebuilt = snapshot(false, "Unit")) {
      List<String> drift = compare(served, rebuilt, Set.of());
      assertEquals(1, drift.size());
      assertTrue(drift.get(0).contains("not declared properties"), drift.toString());
    }
  }

  @Test
  public void anyOtherChangeIsDrift() throws Exception {
    try (SnapshotStore served = snapshot(true, "Unit"); SnapshotStore rebuilt = snapshot(false, "Units")) {
      List<String> drift = compare(served, rebuilt, Set.of(BASE + "sample_id"));
      assertEquals(2, drift.size(), drift.toString());
      assertTrue(drift.get(0).startsWith("concept states differ"), drift.toString());
      assertTrue(drift.get(1).startsWith("names differ"), drift.toString());
    }
  }
}
