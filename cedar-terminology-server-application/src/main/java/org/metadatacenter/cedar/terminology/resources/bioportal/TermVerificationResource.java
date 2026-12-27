package org.metadatacenter.cedar.terminology.resources.bioportal;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.metadatacenter.cedar.terminology.resources.AbstractTerminologyServerResource;
import org.metadatacenter.cedar.terminology.resources.ValueConstraintsInput;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.validation.IriReference;
import org.metadatacenter.terms.codesystem.CodeMapping;
import org.metadatacenter.terms.TermVerification;
import org.metadatacenter.terms.evaluation.ValueConstraintEvaluationService;
import org.metadatacenter.util.http.CedarError;

import java.util.Set;

/** Anonymous like integrated-search, for embedded clients. No labels enter the membership proof. */
@Path("/bioportal/validate-term")
@Produces(MediaType.APPLICATION_JSON)
public class TermVerificationResource extends AbstractTerminologyServerResource {
  @Schema(name = "TermVerificationRequest", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
      description = "The term to check, identified either by termIri or by system and code, and the field's value "
          + "constraints. A request that sends termIri together with system or code is refused.")
  public record VerificationRequest(
      @Schema(description = "The exact identifier of the term to check: an absolute IRI.", nullable = true)
      @Nullable String termIri,
      @Schema(description = "The code system that code belongs to: a canonical code system URI such as "
          + "http://purl.obolibrary.org/obo/hp.owl, which may carry an inline |version, or the acronym of a locally "
          + "served vocabulary. Sent with code.", nullable = true)
      @Nullable String system,
      @Schema(description = "A code of system, such as HP:0000118. It is looked up among the notations the release "
          + "declares, then as the identifier the code system derives from it. Sent with system.", nullable = true)
      @Nullable String code,
      @Schema(description = "The release of system to read: a release identifier, tag or release date. A release "
          + "identifier reads that release or none. Without it the latest release held is read. Sent only with system "
          + "and code.", nullable = true)
      @Nullable String version,
      @Schema(description = "The codeMapping a previous answer reported under resolution, as its identifier or "
          + "whole. The code is then resolved under that mapping, which also names the release when version is "
          + "absent, or reported unavailable when this server does not hold it. Sent only with system and code.",
          nullable = true, oneOf = {String.class, CodeMapping.class})
      @Nullable Object codeMapping,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ValueConstraints valueConstraints) {}

  private static final Set<String> KEYS = Set.of("termIri", "system", "code", "version", "codeMapping",
      "valueConstraints");
  private static final String SHAPE = "Expected an object containing termIri (string), or system and code (strings) "
      + "with an optional version, and valueConstraints (object).";
  private static final String MALFORMED = "The term verification request is malformed.";

  // Resolves a (system, code) pair to the term it names. Null when no local catalog is configured, so that a code
  // can be resolved by no release and every such request is unavailable.
  private static volatile @Nullable ValueConstraintEvaluationService evaluationService;

  public TermVerificationResource(CedarConfig config) { super(config); }

  public static void injectEvaluationService(@Nullable ValueConstraintEvaluationService value) {
    evaluationService = value;
  }

  @AnonymousAccess
  @POST @Timed @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Verify an exact term identifier, or a code of a code system, against complete field value "
      + "constraints",
      description = "Returns passed, failed, notChecked or unavailable independently of save policy. "
          + "An unavailable release, incomplete lookup or outage is never a failed membership check. "
          + "No constraints means notChecked, not proof of existence. Identifier spelling is preserved. "
          + "Send the field's constraints as it stores them: literals and the rules for text, numbers and dates say "
          + "nothing about a term and are ignored. "
          + "A branch admits what its operator states: is-a (the default) admits the branch class and every class "
          + "below it, descendant-of every class below it, and descendant-leaf the classes below it that have no "
          + "subclasses. Unless includeInactive is true, a term its source marks obsolete is admitted by no "
          + "constraint. A descendant-leaf branch only BioPortal can answer is unavailable. A composed rule, which states "
          + "values and, optionally, exclude, is checked exactly: the identifier must be admitted by one value and by no "
          + "exclusion, and by every operand of an intersection. Any operand that cannot be read, such as a reference "
          + "without resolved rules or a release that is not served, makes the answer unavailable. "
          + "A term may instead be identified by system and code. The code is resolved in a locally held release of "
          + "that code system, and the term it names is checked as termIri would be and reported as iri. A code the "
          + "release does not hold fails with controlledTermCodeNotFound and no iri. A code that names several terms "
          + "fails with controlledTermCodeAmbiguous and no iri, and candidates lists each term with the status it "
          + "would receive; send the intended term as termIri. The answer to a code reports under resolution the "
          + "release and the codeMapping it was resolved under; sending both back resolves the code the same way, "
          + "or reports it unavailable when that mapping is no longer held. A code system this server does not know, "
          + "hold or serve is unavailable.")
  @RequestBody(required = true, content = @Content(schema = @Schema(implementation = VerificationRequest.class)))
  @ApiResponse(responseCode = "200", description = "Semantic verification facts", content = @Content(schema = @Schema(implementation = TermVerification.class)))
  @ApiResponse(responseCode = "400", description = "Malformed identifier or value-constraint shape, a request that "
      + "sends termIri together with system or code, or one that sends only one of system and code. A composed rule "
      + "the server cannot read names its reason, such as unsupported-operator for an unknown operand type.", content = @Content(schema = @Schema(implementation = CedarError.class)))
  @ApiResponse(responseCode = "415", description = "Unsupported media type", content = @Content(schema = @Schema(implementation = CedarError.class)))
  @ApiResponse(responseCode = "429", description = ANONYMOUS_RATE_LIMITED, content = @Content(schema = @Schema(implementation = CedarError.class)))
  public Response verify(@Parameter(hidden = true) @Nullable JsonNode body) {
    chargeBioPortalAllowance();
    try {
      if (body == null || !body.isObject() || !body.path("valueConstraints").isObject()) {
        throw ValueConstraintsInput.refused(SHAPE);
      }
      for (var names = body.fieldNames(); names.hasNext(); ) {
        if (!KEYS.contains(names.next())) throw ValueConstraintsInput.refused(SHAPE);
      }
      if (body.has("termIri")) {
        if (body.has("system") || body.has("code") || body.has("version") || body.has("codeMapping")) {
          throw ValueConstraintsInput.refused("Send either termIri, or system and code, not both.");
        }
        return verifyIri(body);
      }
      if (!body.has("system") || !body.has("code")) {
        throw ValueConstraintsInput.refused("A code is identified by both system and code.");
      }
      return verifyCode(body);
    } catch (ValueConstraintsInput.Refused refused) {
      return refused.response();
    }
  }

  private Response verifyIri(JsonNode body) throws ValueConstraintsInput.Refused {
    if (!body.path("termIri").isTextual()) throw ValueConstraintsInput.refused(SHAPE);
    String iri = body.path("termIri").textValue();
    try {
      if (!IriReference.toUri(iri).isAbsolute()) throw ValueConstraintsInput.refused("termIri must be an absolute IRI.");
    } catch (java.net.URISyntaxException | IllegalArgumentException e) {
      throw ValueConstraintsInput.refusal(e, MALFORMED);
    }
    ValueConstraints constraints = ValueConstraintsInput.read(body.path("valueConstraints"), MALFORMED);
    if (terminologyService == null) return Response.ok(TermVerification.unavailable(iri, "Terminology verification is not configured.")).build();
    return Response.ok(terminologyService().verifyTerm(iri, constraints, apiKey)).build();
  }

  private Response verifyCode(JsonNode body) throws ValueConstraintsInput.Refused {
    String system = text(body, "system");
    String code = text(body, "code");
    String version = body.has("version") ? text(body, "version") : null;
    CodeMapping.Requested codeMapping;
    try {
      codeMapping = CodeMapping.Requested.read(body.get("codeMapping"));
    } catch (IllegalArgumentException e) {
      throw ValueConstraintsInput.refused(String.valueOf(e.getMessage()));
    }
    ValueConstraints constraints = ValueConstraintsInput.read(body.path("valueConstraints"), MALFORMED);
    ValueConstraintEvaluationService service = evaluationService;
    if (service == null || terminologyService == null) {
      return Response.ok(TermVerification.unavailable(null, "Code verification needs a local terminology store, and "
          + "none is configured.")).build();
    }
    try {
      return Response.ok(service.verifyCode(system, version, code, codeMapping, constraints,
          (iri, field) -> terminologyService().verifyTerm(iri, field, apiKey))).build();
    } catch (IllegalArgumentException e) {
      String reason = e.getMessage();
      throw ValueConstraintsInput.refused(reason == null ? MALFORMED : reason);
    }
  }

  private static String text(JsonNode body, String key) throws ValueConstraintsInput.Refused {
    JsonNode value = body.path(key);
    if (!value.isTextual() || value.textValue().isBlank()) {
      throw ValueConstraintsInput.refused(key + " must be a nonblank string.");
    }
    return value.textValue();
  }
}
