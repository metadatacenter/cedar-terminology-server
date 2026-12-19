package org.metadatacenter.cedar.terminology;

import com.fasterxml.jackson.databind.JsonMappingException;
import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.CodedCompositionException;
import org.metadatacenter.cedar.util.dw.CedarJsonProcessingExceptionMapper;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.util.http.CedarResponse;

/**
 * Answers a request body whose composed coded rule cannot be read with 400 and the reason the rule was refused, such
 * as {@code unsupported-operator} for an operand type the server does not evaluate. Every other unreadable body keeps
 * the common CEDAR answer.
 */
@Provider
@Priority(Priorities.USER - 100)
public final class CodedCompositionRefusalMapper implements ExceptionMapper<JsonMappingException> {

  private final CedarJsonProcessingExceptionMapper common = new CedarJsonProcessingExceptionMapper();

  @Override
  public Response toResponse(JsonMappingException exception) {
    CodedCompositionException refusal = CodedCompositionException.find(exception);
    if (refusal == null) {
      return common.toResponse(exception);
    }
    return refusal(refusal);
  }

  /** The 400 answer naming why a composed rule was refused. */
  public static Response refusal(CodedCompositionException refusal) {
    return CedarResponse.badRequest()
        .errorKey(CedarErrorKey.MALFORMED_JSON_REQUEST_BODY)
        .errorReasonKey(CedarErrorReasonKey.fromCode(refusal.failure().code()))
        .message(refusal.getMessage())
        .build();
  }
}
