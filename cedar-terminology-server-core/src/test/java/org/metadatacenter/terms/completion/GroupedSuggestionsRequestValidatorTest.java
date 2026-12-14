package org.metadatacenter.terms.completion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.terms.completion.GroupedSuggestionsRequestValidator.BadRequestException;
import org.metadatacenter.terms.completion.GroupedSuggestionsRequestValidator.ValidatedRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GroupedSuggestionsRequestValidatorTest {

  @Test
  void acceptsSupportedFirstPageClassAndBranchRequestsAt10And25() {
    var r10 = GroupedSuggestionsRequestValidator.parseAndValidate(
        "{\"query\":\"  cell  \",\"types\":[\"class\",\"branch\"],\"limit\":10}");
    assertEquals(new ValidatedRequest.Supported("cell", 10), r10);

    var r25 = GroupedSuggestionsRequestValidator.parseAndValidate(
        "{\"query\":\"CL:0000066\",\"types\":[\"branch\",\"class\"],\"sources\":[],\"lang\":null,"
            + "\"includeVersions\":false,\"ontologyOrder\":null,\"limit\":25,\"offset\":0}");
    assertEquals(new ValidatedRequest.Supported("CL:0000066", 25), r25);
  }

  @ParameterizedTest
  @ValueSource(strings = {
      // Scoped or pinned sources (never relaxed into unrestricted lookups)
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceAcronym\":\"CL\"}],\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceSystem\":\"bioportal\",\"sourceAcronym\":\"CL\",\"version\":{\"id\":\"abc\"}}],\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceAcronym\":\"CL\",\"version\":\"latest\"}],\"limit\":25}",
      "{\"query\":\"a\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceAcronym\":\"CL\"}],\"limit\":10}",
      // Locale
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"lang\":\"fr\",\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"lang\":\"en\",\"limit\":10}",
      // Version history
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"includeVersions\":true,\"limit\":10}",
      // Alternate order
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"ontologyOrder\":\"matches\",\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"ontologyOrder\":\"relevance\",\"limit\":10}",
      // Non-first page
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10,\"offset\":10}",
      // Unsupported valid limits
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"]}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":5}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":20}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":100}",
      // Unsupported valid types
      "{\"query\":\"cell\",\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[],\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\"],\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"branch\"],\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"ontology\",\"branch\",\"class\",\"valueSet\"],\"limit\":10}"
  })
  void classifiesValidOutOfEnvelopeRequestsAsUnsupported(String body) {
    ValidatedRequest result = GroupedSuggestionsRequestValidator.parseAndValidate(body);
    assertInstanceOf(ValidatedRequest.Unsupported.class, result, body);
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "",
      "   ",
      "not json",
      "[]",
      "\"cell\"",
      "42",
      "null",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10} trailing",
      // Extra unknown fields (top-level and nested)
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10,\"extra\":true}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10,\"page\":1}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceAcronym\":\"CL\",\"extra\":1}],\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceAcronym\":\"CL\",\"version\":{\"id\":\"v1\",\"extra\":1}}],\"limit\":10}",
      // Duplicate keys
      "{\"query\":\"cell\",\"query\":\"lung\",\"types\":[\"class\",\"branch\"],\"limit\":10}",
      // Missing / invalid query
      "{\"types\":[\"class\",\"branch\"],\"limit\":10}",
      "{\"query\":null,\"types\":[\"class\",\"branch\"],\"limit\":10}",
      "{\"query\":\"   \",\"types\":[\"class\",\"branch\"],\"limit\":10}",
      "{\"query\":\"a\",\"types\":[\"class\",\"branch\"],\"limit\":10}",
      "{\"query\":123,\"types\":[\"class\",\"branch\"],\"limit\":10}",
      "{\"query\":\"cell\\u0000x\",\"types\":[\"class\",\"branch\"],\"limit\":10}",
      // Invalid types
      "{\"query\":\"cell\",\"types\":\"class\",\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[123],\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"bogus\"],\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"class\"],\"limit\":10}",
      // Invalid sources
      "{\"query\":\"cell\",\"sources\":\"CL\",\"limit\":10}",
      "{\"query\":\"cell\",\"sources\":[null],\"limit\":10}",
      "{\"query\":\"cell\",\"sources\":[{\"sourceAcronym\":\"  \"}],\"limit\":10}",
      "{\"query\":\"cell\",\"sources\":[{\"sourceAcronym\":\"CL\",\"sourceSystem\":123}],\"limit\":10}",
      "{\"query\":\"cell\",\"sources\":[{\"sourceAcronym\":\"CL\",\"version\":\"  \"}],\"limit\":10}",
      "{\"query\":\"cell\",\"sources\":[{\"sourceAcronym\":\"CL\",\"version\":123}],\"limit\":10}",
      "{\"query\":\"cell\",\"sources\":[{\"sourceAcronym\":\"CL\"},{\"sourceAcronym\":\"CL\"}],\"limit\":10}",
      // Invalid scalar types & ranges
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"lang\":123,\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"lang\":\"   \",\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"includeVersions\":\"false\",\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"ontologyOrder\":1,\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"ontologyOrder\":\"unknown\",\"limit\":10}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":\"10\"}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10.5}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":0}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":501}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10,\"offset\":-1}",
      "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10,\"offset\":\"0\"}"
  })
  void rejectsMalformedInputsWithBadRequest(String body) {
    assertThrows(BadRequestException.class, () -> GroupedSuggestionsRequestValidator.parseAndValidate(body), body);
  }

  @Test
  void rejectsNullBodyAndOversizedQuery() {
    assertThrows(BadRequestException.class, () -> GroupedSuggestionsRequestValidator.parseAndValidate(null));
    String tooLong = "a".repeat(GroupedSuggestionsContract.MAX_QUERY_LENGTH + 1);
    assertThrows(BadRequestException.class, () -> GroupedSuggestionsRequestValidator.parseAndValidate(
        "{\"query\":\"" + tooLong + "\",\"types\":[\"class\",\"branch\"],\"limit\":10}"));
  }

  @Test
  void validatesSafeGenerationIdsAndAsciiLabelKeys() {
    assertTrue(GroupedSuggestionsContract.isSafeGenerationId("gen-0123456789abcdef_v1.0"));
    assertFalse(GroupedSuggestionsContract.isSafeGenerationId(null));
    assertFalse(GroupedSuggestionsContract.isSafeGenerationId(""));
    assertFalse(GroupedSuggestionsContract.isSafeGenerationId("."));
    assertFalse(GroupedSuggestionsContract.isSafeGenerationId(".."));
    assertFalse(GroupedSuggestionsContract.isSafeGenerationId("../escape"));
    assertFalse(GroupedSuggestionsContract.isSafeGenerationId("a/b"));
    assertFalse(GroupedSuggestionsContract.isSafeGenerationId("a\\b"));
    assertFalse(GroupedSuggestionsContract.isSafeGenerationId("gen..1"));

    assertEquals("École", GroupedSuggestionsContract.labelKey("ÉCOLE"));
    assertEquals("école", GroupedSuggestionsContract.labelKey("école"));
    assertEquals("cell_123", GroupedSuggestionsContract.labelKey("CELL_123"));
  }
}
