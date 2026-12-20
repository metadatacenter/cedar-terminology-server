package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.jackson.Jackson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A branch's {@code operator} and a field's {@code includeInactive}, read as the artifact library reads
 * them: an absent operator is {@code is-a}, an absent flag is false, and any other spelling is refused
 * whatever the mapper's coercion settings.
 */
class HierarchySemanticsWireTest {

  /** The mapper the routes read bodies with, which coerces scalars. */
  private static final ObjectMapper SERVED = Jackson.newObjectMapper()
      .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
  private static final ObjectMapper PLAIN = new ObjectMapper();

  private static final String BRANCH = "{\"acronym\":\"DOID\",\"uri\":\"http://purl.obolibrary.org/obo/DOID_4\"";

  @Test
  void anAbsentOperatorIsIsA() throws Exception {
    BranchValueConstraint branch = SERVED.readValue(BRANCH + "}", BranchValueConstraint.class);
    assertNull(branch.getOperator());
    assertEquals("is-a", branch.effectiveOperator());
    assertFalse(SERVED.valueToTree(branch).has("operator"), "an unstated operator is written unstated");
  }

  @ParameterizedTest
  @ValueSource(strings = {"is-a", "descendant-of", "descendant-leaf"})
  void eachOperatorIsKeptAsStated(String operator) throws Exception {
    BranchValueConstraint branch = SERVED.readValue(BRANCH + ",\"operator\":\"" + operator + "\"}",
        BranchValueConstraint.class);
    assertEquals(operator, branch.getOperator());
    assertEquals(operator, branch.effectiveOperator());
    assertEquals(operator, SERVED.valueToTree(branch).path("operator").asText());
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"child-of\"", "\"descendent-of\"", "\"\"", "\"IS-A\"", "\" is-a\"", "\"isA\"",
      "null", "1", "true", "[\"is-a\"]", "{}"})
  void anyOtherOperatorIsRefused(String operator) {
    for (ObjectMapper mapper : List.of(SERVED, PLAIN)) {
      assertThrows(JsonMappingException.class,
          () -> mapper.readValue(BRANCH + ",\"operator\":" + operator + "}", BranchValueConstraint.class), operator);
    }
  }

  @Test
  void anAbsentInactiveFlagIsFalseAndIsWrittenUnstated() throws Exception {
    ValueConstraints constraints = SERVED.readValue(
        "{\"ontologies\":[],\"branches\":[],\"valueSets\":[],\"classes\":[]}", ValueConstraints.class);
    assertFalse(constraints.isIncludeInactive());
    assertFalse(SERVED.valueToTree(constraints).has("includeInactive"));
  }

  @Test
  void aBooleanInactiveFlagIsRead() throws Exception {
    for (boolean flag : List.of(true, false)) {
      ValueConstraints constraints = SERVED.readValue("{\"ontologies\":[],\"branches\":[],\"valueSets\":[],"
          + "\"classes\":[],\"includeInactive\":" + flag + "}", ValueConstraints.class);
      assertEquals(flag, constraints.isIncludeInactive());
    }
    assertTrue(SERVED.valueToTree(SERVED.readValue("{\"includeInactive\":true}", ValueConstraints.class))
        .path("includeInactive").booleanValue());
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"true\"", "\"false\"", "1", "0", "null", "[]", "{}"})
  void aNonBooleanInactiveFlagIsRefusedEvenByACoercingMapper(String flag) {
    for (ObjectMapper mapper : List.of(SERVED, PLAIN)) {
      assertThrows(JsonMappingException.class,
          () -> mapper.readValue("{\"includeInactive\":" + flag + "}", ValueConstraints.class), flag);
    }
  }

  @Test
  void aPartKeepsTheFieldsInactiveFlag() throws Exception {
    BranchValueConstraint branch = SERVED.readValue(BRANCH + ",\"operator\":\"descendant-leaf\"}",
        BranchValueConstraint.class);
    for (boolean flag : List.of(true, false)) {
      ValueConstraints part = ValueConstraints.part(List.of(), List.of(branch), List.of(), List.of(), flag);
      assertEquals(flag, part.isIncludeInactive());
      assertEquals("descendant-leaf", part.getBranches().get(0).effectiveOperator());
    }
    assertFalse(ValueConstraints.part(List.of(), List.of(branch), List.of(), List.of()).isIncludeInactive(),
        "a part built without the flag admits no inactive term");
  }
}
