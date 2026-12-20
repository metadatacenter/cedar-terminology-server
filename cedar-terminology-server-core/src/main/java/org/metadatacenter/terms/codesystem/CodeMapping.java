package org.metadatacenter.terms.codesystem;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CanonicalFrames;

import java.security.MessageDigest;

/**
 * Everything a code resolution depends on, identified as one immutable value.
 *
 * <p>A code names a term only through a mapping: the codes the release declares for its concepts (its notation map),
 * whether those codes are case-sensitive, the IRI the code system derives from a code, and the policy that decides
 * between candidates. None of these is part of the release's content identity, so a notation backfill or a change of
 * derivation rule can change which term a code names while the release pin stays the same. A code mapping names all
 * of them. A resolution replayed with the same release pin and the same code mapping gives the same answer, or is
 * unavailable when this server no longer holds that mapping; it is never answered under a different one.
 *
 * @param format            the format of this value and of its identifier, {@value #FORMAT}
 * @param release           the content identity of the release the codes are resolved in
 * @param notations         the digest of the release's notation map ({@code SnapshotStore.digestNotationMap})
 * @param notationsCaptured whether the release's notations were captured; when false only the derived IRI is checked
 * @param caseSensitive     whether codes compare case-sensitively; null where the code system says nothing
 * @param policy            the revision of the resolution policy ({@link CodeResolver#POLICY})
 * @param derivation        the rule deriving an IRI from a code, as {@code <codeStyle> <iriPrefix>}; null for none
 * @param id                the SHA-256 of the fields above, length-prefixed in this order
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonPropertyOrder({"id", "format", "release", "notations", "notationsCaptured", "caseSensitive", "policy",
    "derivation"})
@Schema(description = "The code mapping a code was resolved under. Send it back as codeMapping to resolve the code "
    + "under the same mapping again.")
public record CodeMapping(
    @Schema(description = "The mapping's format.") String format,
    @Schema(description = "The content identity of the release the code was resolved in.") String release,
    @Schema(description = "The digest of the release's notation map.") String notations,
    @Schema(description = "Whether the release's declared codes were captured. When false, only the IRI the code "
        + "system derives from the code was checked.") boolean notationsCaptured,
    @Schema(description = "Whether codes compare case-sensitively; null where the code system says nothing.",
        nullable = true) @Nullable Boolean caseSensitive,
    @Schema(description = "The revision of the resolution policy.") String policy,
    @Schema(description = "The rule deriving an IRI from a code: a code style and an IRI prefix. Null when the code "
        + "system derives none.", nullable = true) @Nullable String derivation,
    @Schema(description = "The mapping's identifier: a SHA-256 over the other fields.") String id) {

  public static final String FORMAT = "CEDAR-code-mapping-v1";

  /** A mapping with its identifier computed from its fields. */
  public static CodeMapping of(String release, String notations, boolean notationsCaptured,
                               @Nullable Boolean caseSensitive, String policy, @Nullable String derivation) {
    return new CodeMapping(FORMAT, release, notations, notationsCaptured, caseSensitive, policy, derivation,
        idOf(FORMAT, release, notations, notationsCaptured, caseSensitive, policy, derivation));
  }

  /** The identifier of a mapping with these fields. */
  public static String idOf(String format, String release, String notations, boolean notationsCaptured,
                            @Nullable Boolean caseSensitive, String policy, @Nullable String derivation) {
    MessageDigest md = CanonicalFrames.sha256();
    CanonicalFrames.field(md, format);
    CanonicalFrames.field(md, release);
    CanonicalFrames.field(md, notations);
    CanonicalFrames.field(md, Boolean.toString(notationsCaptured));
    CanonicalFrames.field(md, caseSensitive == null ? null : caseSensitive.toString());
    CanonicalFrames.field(md, policy);
    CanonicalFrames.field(md, derivation);
    return CanonicalFrames.hex(md.digest());
  }

  /** Whether the identifier is the one the other fields give. */
  public boolean intact() {
    return FORMAT.equals(format)
        && id.equals(idOf(format, release, notations, notationsCaptured, caseSensitive, policy, derivation));
  }

  /**
   * A mapping a caller sent back: its identifier alone, as a string, or the whole value, as an object.
   *
   * @param id   the identifier
   * @param full the whole mapping, when sent
   */
  public record Requested(String id, @Nullable CodeMapping full) {

    /**
     * Reads a {@code codeMapping} request value.
     *
     * @throws IllegalArgumentException when the value is neither an identifier nor a complete mapping
     */
    public static @Nullable Requested read(@Nullable JsonNode value) {
      if (value == null || value.isNull() || value.isMissingNode()) {
        return null;
      }
      if (value.isTextual()) {
        String id = value.textValue().trim();
        if (!id.matches("[0-9a-f]{64}")) {
          throw new IllegalArgumentException("codeMapping must be a mapping's 64-character identifier or the whole "
              + "mapping a resolution returned.");
        }
        return new Requested(id, null);
      }
      if (!value.isObject()) {
        throw new IllegalArgumentException("codeMapping must be an identifier or an object.");
      }
      CodeMapping full = new CodeMapping(required(value, "format"), required(value, "release"),
          required(value, "notations"), bool(value, "notationsCaptured"), nullableBool(value, "caseSensitive"),
          required(value, "policy"), optional(value, "derivation"), required(value, "id"));
      if (!full.intact()) {
        throw new IllegalArgumentException("codeMapping does not match its identifier; send it back unchanged.");
      }
      return new Requested(full.id(), full);
    }

    private static String required(JsonNode object, String field) {
      String value = optional(object, field);
      if (value == null) {
        throw new IllegalArgumentException("codeMapping." + field + " is required.");
      }
      return value;
    }

    private static @Nullable String optional(JsonNode object, String field) {
      JsonNode value = object.get(field);
      if (value == null || value.isNull()) {
        return null;
      }
      if (!value.isTextual()) {
        throw new IllegalArgumentException("codeMapping." + field + " must be a string.");
      }
      return value.textValue();
    }

    private static boolean bool(JsonNode object, String field) {
      JsonNode value = object.get(field);
      if (value == null || !value.isBoolean()) {
        throw new IllegalArgumentException("codeMapping." + field + " must be true or false.");
      }
      return value.booleanValue();
    }

    private static @Nullable Boolean nullableBool(JsonNode object, String field) {
      JsonNode value = object.get(field);
      if (value == null || value.isNull()) {
        return null;
      }
      if (!value.isBoolean()) {
        throw new IllegalArgumentException("codeMapping." + field + " must be true, false or null.");
      }
      return value.booleanValue();
    }
  }
}
