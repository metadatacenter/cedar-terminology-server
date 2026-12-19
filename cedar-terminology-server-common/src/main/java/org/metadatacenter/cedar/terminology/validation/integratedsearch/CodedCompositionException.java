package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintFailure;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * A composed coded constraint this server refuses to read, with the artifact library's reason for it.
 *
 * <p>A type this server does not evaluate, an intersection nested in another, or composed operands beside
 * grouped entries would each change which terms the constraint admits if they were read leniently. The
 * request is refused instead, and the reason travels with the refusal so that a route can report it.
 *
 * <p>Jackson wraps an exception raised while it reads a request body, so a route finds this one in the
 * cause chain with {@link #find(Throwable)}.
 */
public final class CodedCompositionException extends IllegalArgumentException {

  private final ValueConstraintFailure failure;

  public CodedCompositionException(ValueConstraintFailure failure, String message) {
    super(message);
    this.failure = failure;
  }

  /** The reason, as the artifact library classifies a refused value constraint. */
  public ValueConstraintFailure failure() {
    return failure;
  }

  /** The refusal an exception carries, itself or in its cause chain, if any. */
  public static @Nullable CodedCompositionException find(@Nullable Throwable thrown) {
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Throwable next = thrown; next != null && seen.add(next); next = next.getCause()) {
      if (next instanceof CodedCompositionException refusal) {
        return refusal;
      }
    }
    return null;
  }

  static CodedCompositionException unsupportedOperator(String message) {
    return new CodedCompositionException(ValueConstraintFailure.UNSUPPORTED_OPERATOR, message);
  }

  static CodedCompositionException invalidRule(String message) {
    return new CodedCompositionException(ValueConstraintFailure.INVALID_RULE, message);
  }

  static CodedCompositionException malformedSnapshot(String message) {
    return new CodedCompositionException(ValueConstraintFailure.MALFORMED_SNAPSHOT, message);
  }

  static CodedCompositionException malformedReference(String message) {
    return new CodedCompositionException(ValueConstraintFailure.MALFORMED_REFERENCE, message);
  }
}
