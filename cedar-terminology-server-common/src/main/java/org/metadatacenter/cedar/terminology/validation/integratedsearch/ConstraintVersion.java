package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;

import java.io.IOException;

/**
 * A grouped entry's release together with the form it was written in.
 *
 * <p>A version mapping pins one release by its identifier: its {@code id} is resolved exactly, or not at all. A
 * bare string is the legacy form, which predates pinning at publication. It is read as a selector: text with the
 * form of a content identity is exact, and other text names a tag, a date or a declared version. The two forms
 * carry the same identifier text, so the form has to be kept beside it.
 *
 * @param spec the release as the artifact library models it
 * @param selectorText whether the release was written as a bare string rather than a mapping
 */
public record ConstraintVersion(VersionSpec spec, boolean selectorText) {

  /** A release pinned by a mapping, as publication writes it and as a composed operand states it. */
  static @Nullable ConstraintVersion pinned(@Nullable VersionSpec spec) {
    return spec == null ? null : new ConstraintVersion(spec, false);
  }

  /** Reads either form through {@link ConstraintVersionDeserializer} and records which one it was. */
  public static final class Deserializer extends JsonDeserializer<ConstraintVersion> {

    private final ConstraintVersionDeserializer delegate = new ConstraintVersionDeserializer();

    @Override
    public @Nullable ConstraintVersion deserialize(JsonParser parser, DeserializationContext context)
        throws IOException {
      boolean text = parser.currentToken() == JsonToken.VALUE_STRING;
      VersionSpec spec = delegate.deserialize(parser, context);
      return spec == null ? null : new ConstraintVersion(spec, text);
    }
  }
}
