package org.metadatacenter.terms.ingest;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * A source of ontology submissions and their raw files. Implemented by {@link BioPortalDownloader},
 * {@link OboFoundrySubmissionSource}, {@link DirectUrlSubmissionSource}, and {@link NeutralVocabularySource},
 * as well as stubs in tests.
 */
public interface SubmissionSource {

  /** Public link configuration, captured alongside each ingested snapshot. */
  default org.metadatacenter.terms.store.SourcePresentation presentation(String acronym) {
    // An unfamiliar download authority does not acquire BioPortal landing pages by inheritance.
    return new org.metadatacenter.terms.store.SourcePresentation(sourceSystem(), backendId(),
        java.util.Map.of(), java.util.Map.of());
  }

  /**
   * The addressing namespace ({@code source_system}) under which this source registers acronyms in
   * the catalog. Defaults to {@link org.metadatacenter.terms.store.SourceKey#DEFAULT_SYSTEM} so
   * secondary mirrors (OBO Foundry PURLs, direct URLs refreshing BioPortal ontologies) stay
   * targeting the ontology's addressing namespace unless overridden via {@code --source-system} or
   * by an authority-specific adapter such as {@link BioPortalDownloader} (for AgroPortal/EcoPortal)
   * or {@link NeutralVocabularySource}.
   */
  default String sourceSystem() {
    return org.metadatacenter.terms.store.SourceKey.DEFAULT_SYSTEM;
  }

  /**
   * The backend this source ingests from, recorded on each snapshot as audit provenance (the
   * {@code snapshot.backend} column). BioPortal is the default; a second backend overrides it so the
   * catalog records which authority a snapshot's bytes came from. It does not affect identity — the
   * {@code version_id} is the normalized content hash, source-independent by design.
   */
  default String backendId() {
    return "bioportal";
  }

  /** Access metadata (viewing restriction / license) for an ontology, for the licensing guard. */
  OntologyAccess accessInfo(String acronym) throws IOException, InterruptedException;

  /** All submissions (versions) for an ontology, in the source's order. */
  List<Submission> listSubmissions(String acronym) throws IOException, InterruptedException;

  /** The latest submission (highest submission id) for an ontology. */
  Submission latestSubmission(String acronym) throws IOException, InterruptedException;

  /** Downloads a submission's raw file into {@code targetDir} and returns its path. */
  Path download(String acronym, int submissionId, Path targetDir) throws IOException, InterruptedException;

  /**
   * The URL a submission's raw file is retrieved from, without credentials, or null when it is not retrieved from a
   * URL. Extraction reads the download under it, so relative IRIs resolve against where the document was published
   * rather than where it was saved ({@link DocumentBase}).
   */
  default @org.jspecify.annotations.Nullable String retrievalUrl(String acronym, Submission submission) {
    return null;
  }
}
