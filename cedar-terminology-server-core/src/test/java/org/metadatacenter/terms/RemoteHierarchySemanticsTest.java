package org.metadatacenter.terms;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.bioportal.IBioPortalService;
import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.BpClass;
import org.metadatacenter.terms.bioportal.domainObjects.BpLinks;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.util.HTTPException;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Branch operators and inactive terms when BioPortal answers a field.
 *
 * <p>The scripted BioPortal holds one branch: the root "Heart", with "Heart valve" and the obsolete
 * "Heart chamber" below it. Its subtree search answers with the root as well as its descendants, so a
 * root a field leaves out has to be removed rather than merely not added.
 */
class RemoteHierarchySemanticsTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String BASE = "http://example.org/";
  private static final String ROOT = BASE + "root";
  private static final String VALVE = BASE + "valve";
  private static final String CHAMBER = BASE + "chamber";

  private final Map<String, BpClass> classes = new LinkedHashMap<>();
  private final List<String> upstreamCalls = new ArrayList<>();

  RemoteHierarchySemanticsTest() {
    classes.put(ROOT, term(ROOT, "Heart", false));
    classes.put(VALVE, term(VALVE, "Heart valve", false));
    classes.put(CHAMBER, term(CHAMBER, "Heart chamber", true));
  }

  private static BpClass term(String iri, String label, boolean obsolete) {
    BpLinks links = new BpLinks();
    links.setOntology("http://data.bioontology.org/ontologies/EX");
    BpClass c = new BpClass(iri, "http://www.w3.org/2002/07/owl#Class", label, null, List.of(), false, links,
        iri.equals(ROOT), null, "prefLabel");
    c.setObsolete(obsolete);
    return c;
  }

  private List<BpClass> below() {
    return List.of(classes.get(VALVE), classes.get(CHAMBER));
  }

  private TerminologyService service() {
    IBioPortalService bioPortal = (IBioPortalService) Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[]{IBioPortalService.class}, (proxy, method, args) -> {
          upstreamCalls.add(method.getName());
          return switch (method.getName()) {
            case "findBpClassById" -> {
              BpClass found = classes.get((String) args[0]);
              if (found == null) throw new HTTPException(404);
              yield found;
            }
            case "findBpProvisionalClassById" -> throw new HTTPException(404);
            case "getClassDescendants" -> page(ROOT.equals(args[0]) ? below() : List.of(), (int) args[2], (int) args[3]);
            case "getClassChildren" -> page(ROOT.equals(args[0]) ? below() : List.of(), (int) args[2], (int) args[3]);
            case "getClassParents" -> ROOT.equals(args[0]) ? List.of() : List.of(classes.get(ROOT));
            case "search" -> {
              String q = ((String) args[0]).toLowerCase();
              List<BpClass> matches = new ArrayList<>(classes.values());
              matches.removeIf(c -> !java.util.Objects.requireNonNull(c.getPrefLabel()).toLowerCase().contains(q));
              yield page(matches, (int) args[7], (int) args[8]);
            }
            default -> throw new UnsupportedOperationException(method.getName());
          };
        });
    return new TerminologyService(bioPortal);
  }

  private static BpPagedResults<BpClass> page(List<BpClass> all, int page, int size) {
    int from = Math.min((page - 1) * size, all.size());
    int to = Math.min(page * size, all.size());
    return new BpPagedResults<>(page, (all.size() + size - 1) / size, all.size(), page > 1 ? page - 1 : null,
        to < all.size() ? page + 1 : null, new ArrayList<>(all.subList(from, to)));
  }

  /** The field, with every operand list it leaves out present and empty, as the resources supply them. */
  private static ValueConstraints constraints(String json) throws Exception {
    for (String kind : List.of("ontologies", "branches", "valueSets", "classes")) {
      if (!json.contains("\"" + kind + "\"")) {
        json = "{\"" + kind + "\":[]," + json.substring(1);
      }
    }
    return JSON.readValue(json, ValueConstraints.class);
  }

  private static ValueConstraints branch(String extra) throws Exception {
    return constraints("{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + ROOT + "\"" + extra + "}]}");
  }

  private static ValueConstraints inactive(String json) throws Exception {
    return constraints(json.substring(0, json.length() - 1) + ",\"includeInactive\":true}");
  }

  private List<String> search(Optional<String> q, ValueConstraints vc) throws Exception {
    return ids(service().integratedSearch(q, vc, 1, 50, "key", null).getCollection());
  }

  private List<String> retrieve(ValueConstraints vc) throws Exception {
    return ids(service().integratedRetrieve(vc, 1, 50, "key").getCollection());
  }

  private static List<String> ids(List<SearchResult> results) {
    return results.stream().map(SearchResult::getLdId).toList();
  }

  @Test
  void anIsABranchOffersItsRootOnceAheadOfItsDescendants() throws Exception {
    assertEquals(List.of(ROOT, VALVE), search(Optional.of("heart"), branch("")));
    assertEquals(List.of(ROOT, VALVE), search(Optional.of("heart"), branch(",\"operator\":\"is-a\"")));
    assertEquals(List.of(ROOT, VALVE), search(Optional.empty(), branch("")));
    assertEquals(List.of(ROOT, VALVE), retrieve(branch("")));
    assertEquals(List.of(VALVE), search(Optional.of("valve"), branch("")), "the root's label must match too");
  }

  @Test
  void aDescendantOfBranchLeavesTheRootOutEvenWhenTheSubtreeSearchReturnsIt() throws Exception {
    String operator = ",\"operator\":\"descendant-of\"";
    assertEquals(List.of(VALVE), search(Optional.of("heart"), branch(operator)));
    assertEquals(List.of(VALVE), search(Optional.empty(), branch(operator)));
    assertEquals(List.of(VALVE), retrieve(branch(operator)));
    assertTrue(upstreamCalls.stream().noneMatch("findBpClassById"::equals), "no root lookup: " + upstreamCalls);
  }

  @Test
  void inactiveTermsBioPortalMarksAreOfferedOnlyWhenTheFieldAdmitsThem() throws Exception {
    String json = "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + ROOT + "\"}]}";
    assertEquals(List.of(ROOT, CHAMBER, VALVE), search(Optional.empty(), inactive(json)));
    assertEquals(List.of(ROOT, VALVE, CHAMBER), search(Optional.of("heart"), inactive(json)));
    assertEquals(List.of(ROOT, VALVE, CHAMBER), retrieve(inactive(json)));

    classes.put(ROOT, term(ROOT, "Heart", true));
    assertEquals(List.of(VALVE), search(Optional.of("heart"), branch("")));
    assertEquals(List.of(VALVE), retrieve(branch("")));
    assertEquals(List.of(ROOT, VALVE, CHAMBER), search(Optional.of("heart"), inactive(json)));
  }

  @Test
  void aSeveralSourceSearchOffersAnIsARootOnce() throws Exception {
    ValueConstraints twice = constraints("{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + ROOT + "\"},"
        + "{\"acronym\":\"EX\",\"uri\":\"" + ROOT + "\",\"operator\":\"descendant-of\"}]}");
    List<String> found = search(Optional.of("heart"), twice);
    assertEquals(1, found.stream().filter(ROOT::equals).count(), found.toString());
    assertTrue(found.contains(VALVE));
  }

  @Test
  void aLeafBranchIsRefusedBeforeAnyRequestSinceBioPortalCannotListLeaves() throws Exception {
    ValueConstraints leaves = branch(",\"operator\":\"descendant-leaf\"");
    assertThrows(UnsupportedConstraintException.class, () -> search(Optional.of("heart"), leaves));
    assertThrows(UnsupportedConstraintException.class, () -> search(Optional.empty(), leaves));
    assertThrows(UnsupportedConstraintException.class, () -> retrieve(leaves));
    assertEquals(List.of(), upstreamCalls);
  }

  @Test
  void theRemoteMembershipCheckReadsOperatorsAndInactiveTermsAsSearchDoes() throws Exception {
    TermMembershipVerifier verifier = new TermMembershipVerifier(null, service());
    ValueConstraints isA = branch("");
    assertEquals("passed", verifier.verify(ROOT, isA, "key").status());
    assertEquals("passed", verifier.verify(VALVE, isA, "key").status());
    assertEquals("failed", verifier.verify(CHAMBER, isA, "key").status());
    assertEquals("passed", verifier.verify(CHAMBER,
        inactive("{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + ROOT + "\"}]}"), "key").status());

    ValueConstraints descendants = branch(",\"operator\":\"descendant-of\"");
    assertEquals("failed", verifier.verify(ROOT, descendants, "key").status());
    assertEquals("passed", verifier.verify(VALVE, descendants, "key").status());

    upstreamCalls.clear();
    assertEquals("unavailable", verifier.verify(VALVE, branch(",\"operator\":\"descendant-leaf\""), "key").status());
    assertEquals(List.of(), upstreamCalls);

    String ontology = "{\"ontologies\":[{\"acronym\":\"EX\"}]}";
    assertEquals("failed", verifier.verify(CHAMBER, constraints(ontology), "key").status());
    assertEquals("passed", verifier.verify(CHAMBER, inactive(ontology), "key").status());
    String listed = "{\"classes\":[{\"uri\":\"" + CHAMBER + "\",\"prefLabel\":\"Heart chamber\","
        + "\"type\":\"OntologyClass\",\"source\":\"EX\"}]}";
    assertEquals("failed", verifier.verify(CHAMBER, constraints(listed), "key").status());
    assertEquals("passed", verifier.verify(CHAMBER, inactive(listed), "key").status());
  }
}
