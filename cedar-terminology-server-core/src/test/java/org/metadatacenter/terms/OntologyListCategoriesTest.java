package org.metadatacenter.terms;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.bioportal.IBioPortalService;
import org.metadatacenter.terms.bioportal.domainObjects.BpOntology;
import org.metadatacenter.terms.bioportal.domainObjects.BpOntologyCategory;
import org.metadatacenter.terms.domainObjects.Ontology;
import org.metadatacenter.terms.util.HTTPException;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The categories in the ontology list, which BioPortal gives as identifiers there and names in a request of their own. */
class OntologyListCategoriesTest {

  private static final String BASE = "https://data.bioontology.org/";

  private final List<String> asked = new ArrayList<>();

  private static BpOntology ontology(String acronym, String... categories) {
    BpOntology ontology = new BpOntology(BASE + "ontologies/" + acronym, "Ontology", BASE + "ontology_types/ONTOLOGY",
        acronym, acronym + " by name", false);
    ontology.setHasDomain(List.of(categories));
    return ontology;
  }

  private static BpOntologyCategory category(String acronym, String name) {
    return new BpOntologyCategory(BASE + "categories/" + acronym, acronym, name, "", "", "");
  }

  private List<Ontology> listed(Callable<List<BpOntologyCategory>> categories) throws IOException {
    BpOntology bare = ontology("BARE");
    bare.setHasDomain(null);
    IBioPortalService bioPortal = (IBioPortalService) Proxy.newProxyInstance(
        getClass().getClassLoader(), new Class<?>[]{IBioPortalService.class}, (proxy, method, args) -> {
          asked.add(method.getName());
          return switch (method.getName()) {
            case "findAllOntologies" -> List.of(
                ontology("CL", BASE + "categories/Anatomy", BASE + "categories/Cell"),
                ontology("OLD", BASE + "categories/Retired", BASE + "categories/Cell"), ontology("NONE"), bare);
            case "findAllCategories" -> categories.call();
            default -> throw new UnsupportedOperationException(method.getName());
          };
        });
    return new TerminologyService(bioPortal).findAllOntologies(false, "key");
  }

  private static List<List<String>> categories(List<Ontology> ontologies) {
    return ontologies.stream().map(o -> requireNonNull(requireNonNull(o.getDetails()).getCategories())).toList();
  }

  @Test
  void eachOntologyCarriesTheNamesOfItsCategories() throws Exception {
    List<Ontology> ontologies = listed(() -> List.of(category("Cell", "Cell"), category("Anatomy", "Anatomy")));
    assertEquals(List.of(List.of("Anatomy", "Cell"), List.of("Cell"), List.of(), List.of()), categories(ontologies),
        "in BioPortal's order, without a category it no longer names");
    assertEquals(List.of("findAllOntologies", "findAllCategories"), asked, "one request names them all");
  }

  @Test
  void theListIsServedWithoutCategoriesWhenTheirNamesCannotBeFetched() throws Exception {
    for (Exception failure : List.of(new IOException("no answer"), new HTTPException(429))) {
      List<Ontology> ontologies = listed(() -> {
        throw failure;
      });
      assertEquals(4, ontologies.size());
      assertTrue(categories(ontologies).stream().allMatch(List::isEmpty));
    }
  }
}
