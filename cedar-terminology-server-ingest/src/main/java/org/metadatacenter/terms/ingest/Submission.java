package org.metadatacenter.terms.ingest;

import org.jspecify.annotations.Nullable;

/**
 * Metadata for one BioPortal ontology submission (a single version of an ontology).
 *
 * {@code format} is BioPortal's {@code hasOntologyLanguage} (e.g. {@code OWL}, {@code OBO},
 * {@code SKOS}, {@code UMLS}); it selects the extraction rule.
 */
public record Submission(int submissionId, @Nullable String version, @Nullable String released, @Nullable String format,
                         @Nullable String masterFileName) {
  public Submission(int submissionId, @Nullable String version, @Nullable String released, @Nullable String format) {
    this(submissionId, version, released, format, null);
  }
}
