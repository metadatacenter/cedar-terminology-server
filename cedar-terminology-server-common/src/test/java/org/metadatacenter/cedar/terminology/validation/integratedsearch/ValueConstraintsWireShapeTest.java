package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.metadatacenter.artifacts.model.core.fields.constraints.ControlledTermValueConstraints;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ValueConstraintsWireShapeTest {

  private final ObjectMapper mapper = org.metadatacenter.model.policy.JsonSourcePolicy.apply(new ObjectMapper());

  @Test
  void terminologyDtosMatchArtifactLibraryWireShape() {
    assertEquals(abstractProperties(ControlledTermValueConstraints.class), localFields(ValueConstraints.class));
    assertEquals(recordComponents(
            org.metadatacenter.artifacts.model.core.fields.constraints.OntologyValueConstraint.class),
        localFields(OntologyValueConstraint.class));
    assertEquals(recordComponents(
            org.metadatacenter.artifacts.model.core.fields.constraints.BranchValueConstraint.class),
        localFields(BranchValueConstraint.class));
    assertEquals(recordComponents(
            org.metadatacenter.artifacts.model.core.fields.constraints.ValueSetValueConstraint.class),
        localFields(ValueSetValueConstraint.class));
    assertEquals(recordComponents(
            org.metadatacenter.artifacts.model.core.fields.constraints.ClassValueConstraint.class),
        localFields(ClassValueConstraint.class));
    assertEquals(recordComponents(
            org.metadatacenter.artifacts.model.core.fields.constraints.ControlledTermValueConstraintsAction.class),
        localFields(Action.class));
    assertEquals(recordComponents(
            org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec.class),
        ConstraintVersionDeserializer.VERSION_FIELDS);
  }

  @Test
  void aPartCarriesItsConstraintsAndNoActions() throws Exception {
    BranchValueConstraint branch = mapper.readValue(
        "{\"acronym\":\"DOID\",\"uri\":\"http://purl.obolibrary.org/obo/DOID_4\",\"maxDepth\":1}",
        BranchValueConstraint.class);
    ValueConstraints part = ValueConstraints.part(java.util.List.of(), java.util.List.of(branch),
        java.util.List.of(), java.util.List.of());
    assertEquals(java.util.List.of(branch), part.getBranches());
    assertEquals(java.util.List.of(), part.getOntologies());
    assertEquals(java.util.List.of(), part.getValueSets());
    assertEquals(java.util.List.of(), part.getClasses());
    assertNull(part.getActions(), "actions apply to the combined answer, not to a part");
  }

  @Test
  void structuredVersionRetainsTheArtifactLibraryShape() throws Exception {
    String json = "{\"acronym\":\"DOID\",\"version\":{" +
        "\"id\":\"sha256:123\",\"effectiveDate\":\"2026-07-01\"," +
        "\"declaredVersion\":\"2026-07\"}}";

    OntologyValueConstraint constraint = mapper.readValue(json, OntologyValueConstraint.class);

    assertEquals("sha256:123", constraint.getVersion());
    assertEquals("2026-07-01", requireNonNull(constraint.versionSpec()).effectiveDate().orElseThrow());
    assertEquals("2026-07", constraint.versionSpec().declaredVersion().orElseThrow());
  }

  @Test
  void aVersionKeepsTheFormItWasWrittenIn() throws Exception {
    String hash = "a".repeat(64);
    for (Class<? extends RejectUnknownFields> type : java.util.List.of(OntologyValueConstraint.class,
        BranchValueConstraint.class, ValueSetValueConstraint.class, ClassValueConstraint.class)) {
      var mapping = mapper.readValue("{\"version\":{\"id\":\"" + hash + "\"}}", type);
      var text = mapper.readValue("{\"version\":\"" + hash + "\"}", type);
      var absent = mapper.readValue("{}", type);
      assertEquals(java.util.List.of(false, true, false),
          java.util.List.of(selectorText(mapping), selectorText(text), selectorText(absent)), type.getSimpleName());
      assertEquals(java.util.List.of(hash, hash),
          java.util.List.of(version(mapping), version(text)), type.getSimpleName());
    }
  }

  @Test
  void anEntryBuiltFromAComposedOperandIsPinnedByMapping() {
    var spec = new org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec("v1",
        java.util.Optional.empty(), java.util.Optional.empty());
    OntologyValueConstraint ontology = OntologyValueConstraint.of(null, "DOID", null, null, null, spec, null, null);
    assertEquals("v1", ontology.getVersion());
    assertEquals(false, ontology.versionIsSelectorText());
    assertNull(OntologyValueConstraint.of(null, "DOID", null, null, null, null, null, null).versionSpec());
    assertNull(ConstraintVersion.pinned(null));
  }

  private static boolean selectorText(Object entry) {
    if (entry instanceof OntologyValueConstraint c) return c.versionIsSelectorText();
    if (entry instanceof BranchValueConstraint c) return c.versionIsSelectorText();
    if (entry instanceof ValueSetValueConstraint c) return c.versionIsSelectorText();
    return ((ClassValueConstraint) entry).versionIsSelectorText();
  }

  private static @org.jspecify.annotations.Nullable String version(Object entry) {
    if (entry instanceof OntologyValueConstraint c) return c.getVersion();
    if (entry instanceof BranchValueConstraint c) return c.getVersion();
    if (entry instanceof ValueSetValueConstraint c) return c.getVersion();
    return ((ClassValueConstraint) entry).getVersion();
  }

  @Test
  void aBlankLegacyStringVersionReadsAsUnpinned() throws Exception {
    for (String blank : new String[] {"", "   "}) {
      OntologyValueConstraint constraint = mapper.readValue(
          "{\"acronym\":\"DOID\",\"version\":\"" + blank + "\"}", OntologyValueConstraint.class);
      assertNull(constraint.versionSpec(), "a blank legacy pin '" + blank + "' names no release");
      assertNull(constraint.getVersion());
    }
    assertEquals("2026-07", mapper.readValue("{\"acronym\":\"DOID\",\"version\":\"2026-07\"}",
        OntologyValueConstraint.class).getVersion());
  }

  @Test void linksAreReadThroughTheCoreModelEvenWithPermissiveHttpMapping() throws Exception {
    ObjectMapper http = org.metadatacenter.model.policy.JsonSourcePolicy.apply(new ObjectMapper())
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    var good = http.readValue("{\"links\":{\"landingPage\":\"https://example.org/set\",\"icon\":\"https://example.org/icon.svg\"}}", ValueSetValueConstraint.class);
    assertEquals("https://example.org/set", requireNonNull(good.getLinks()).landingPage());
    // The real HTTP mapper rejects trailing JSON. Nested readers must stay in the active
    // deserialization context, rather than treating the containing object's remainder as trailing data.
    var nested = http.readValue("{\"valueSets\":[{\"links\":{\"landingPage\":\"https://example.org/one\"}," +
        "\"uri\":\"urn:set:one\",\"vsCollection\":\"X\"}," +
        "{\"uri\":\"urn:set:two\",\"vsCollection\":\"X\",\"links\":{\"icon\":\"https://example.org/icon.svg\"}}]}",
        ValueConstraints.class);
    assertEquals(2, nested.getValueSets().size());
    assertEquals("https://example.org/one", requireNonNull(nested.getValueSets().get(0).getLinks()).landingPage());
    assertEquals("https://example.org/icon.svg", requireNonNull(nested.getValueSets().get(1).getLinks()).icon());
    for (String links : java.util.List.of("null", "{}", "{\"landingPage\":\"javascript:alert(1)\"}",
        "{\"landingPage\":\"https://example.org\",\"versionScope\":\"current\"}"))
      assertThrows(JsonMappingException.class, () -> http.readValue("{\"links\":" + links + "}", ValueSetValueConstraint.class));
  }

  @Test
  void unknownConstraintFieldsFailLoudly() {
    String json = "{\"ontologies\":[],\"branches\":[],\"valueSets\":[],\"classes\":[]," +
        "\"futureRoutingField\":\"do-not-drop-me\"}";
    ObjectMapper dropwizardStyleMapper = new ObjectMapper()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    assertThrows(JsonMappingException.class,
        () -> dropwizardStyleMapper.readValue(json, ValueConstraints.class));
  }

  @Test
  void unknownNestedConstraintFieldsFailLoudly() {
    String json = "{\"acronym\":\"DOID\",\"futureRoutingField\":\"do-not-drop-me\"}";
    ObjectMapper dropwizardStyleMapper = new ObjectMapper()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    assertThrows(JsonMappingException.class,
        () -> dropwizardStyleMapper.readValue(json, OntologyValueConstraint.class));
  }

  private static Set<String> abstractProperties(Class<?> sourceType) {
    return Arrays.stream(sourceType.getMethods())
        .filter(method -> Modifier.isAbstract(method.getModifiers()))
        .filter(method -> method.getParameterCount() == 0)
        .map(Method::getName)
        .collect(Collectors.toSet());
  }

  private static Set<String> recordComponents(Class<?> sourceType) {
    return Arrays.stream(sourceType.getRecordComponents())
        .map(RecordComponent::getName)
        .collect(Collectors.toSet());
  }

  private static Set<String> localFields(Class<?> localType) {
    return Arrays.stream(localType.getDeclaredFields())
        .filter(field -> !Modifier.isStatic(field.getModifiers()))
        .map(field -> field.getName())
        .collect(Collectors.toSet());
  }

  @Test
  void exclusionsAreDistinctAbsoluteIrisAndPreserveOrder() throws Exception {
    String body = "{\"acronym\":\"EX\",\"exclusions\":[\"urn:term:b\",\"urn:term:a\"]}";
    var source = mapper.readValue(body, OntologyValueConstraint.class);
    assertEquals(java.util.List.of("urn:term:b", "urn:term:a"), java.util.List.copyOf(source.getExclusions()));
    assertEquals(mapper.readTree(body).get("exclusions"), mapper.valueToTree(source).get("exclusions"));
    assertNull(mapper.valueToTree(new ValueSetValueConstraint()).get("exclusions"));
    for (String invalid : java.util.List.of("null", "{}", "\"urn:term:b\"", "[null]", "[2]",
        "[\"relative\"]", "[\"urn:term:b\",\"urn:term:b\"]")) {
      String json = "{\"exclusions\":" + invalid + "}";
      assertThrows(JsonMappingException.class, () -> mapper.readValue(json, ValueSetValueConstraint.class));
      assertThrows(JsonMappingException.class, () -> mapper.readValue(json, OntologyValueConstraint.class));
    }
  }
}
