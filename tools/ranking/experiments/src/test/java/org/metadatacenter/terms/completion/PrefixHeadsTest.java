package org.metadatacenter.terms.completion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.terms.completion.PrefixHeads.*;

class PrefixHeadsTest {
  @TempDir Path dir;

  private static final SearchRequest INPUT = SearchRequest.paged("cell", TYPES, List.of(), null, 10, 0);

  @Test void limitCountsGroupsNotMembersAndKeepsImportsAndIndependentBranches() throws Exception {
    var groups = new ArrayList<Group>();
    for (int i = 0; i < DEPTH; i++) {
      String label = "Cell " + i;
      var direct = new Member("class", "bioportal", "CL", "v1", "urn:" + i, label, "termLabel",
          false, false, "obofoundry", null);
      var imported = new Member("class", "bioportal", "OTHER", "v2", "urn:" + i, label, "synonym",
          false, true, "bioportal", List.of(new SearchResponse.MatchedLabel("Cell", "en")));
      groups.add(new Group(labelKey(label), List.of(direct, imported)));
    }
    var root = new Member("branch", "agroportal", "OTHER", "v3", "urn:1", "Cell 1", "termLabel",
        true, false, "agroportal", null);
    var branches = List.of(new Group("cell 1", List.of(root)));
    var all = new Suggestions(groups, branches);
    Path file = dir.resolve("heads.sqlite");
    try (var heads = new PrefixHeads(file)) {
      heads.add("cell", all);
      assertTrue(heads.lookup(INPUT).isEmpty());
      heads.seal();
      assertEquals(new Suggestions(groups.subList(0, 10), branches), heads.lookup(INPUT).orElseThrow());
      assertEquals(all, heads.lookup(SearchRequest.paged("cell", TYPES, null, null, 25, 0)).orElseThrow());
      assertThrows(IllegalArgumentException.class, () -> heads.add("other", all));
    }
    assertThrows(FileAlreadyExistsException.class, () -> new PrefixHeads(file));
  }

  @Test void extensionsPinsSubsetsLanguageAndPagesMustUseFullSearch() throws Exception {
    try (var heads = new PrefixHeads(dir.resolve("heads.sqlite"))) {
      heads.add("cell", new Suggestions(List.of(), List.of()));
      heads.seal();
      assertTrue(heads.lookup(INPUT).isPresent());
      var pin = new SearchRequest.SourceSelector("bioportal", "CL", new SearchRequest.VersionSelector("v1"));
      var scope = new SearchRequest.SourceSelector("bioportal", "CL", null);
      for (var r : List.of(
          SearchRequest.paged("cellu", TYPES, null, null, 10, 0),
          SearchRequest.paged("cell", TYPES, List.of(pin), null, 10, 0),
          SearchRequest.paged("cell", TYPES, List.of(scope), null, 10, 0),
          SearchRequest.paged("cell", TYPES, null, "fr", 10, 0),
          SearchRequest.paged("cell", TYPES, null, null, 10, 10),
          SearchRequest.paged("cell", TYPES, null, null, 50, 0),
          SearchRequest.paged("cell", List.of("class"), null, null, 10, 0),
          new SearchRequest("cell", TYPES, null, null, true, null, 10, 0))) {
        assertTrue(heads.lookup(r).isEmpty(), r.toString());
      }
    }
    assertEquals("École", labelKey("ÉCOLE"));
    assertNotEquals(labelKey("ÉCOLE"), labelKey("école"));
  }
}
