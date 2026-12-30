package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.SourcePresentation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;

/**
 * A local {@link SubmissionSource} reading a standards-agnostic {@code CEDAR-VOCAB-JSON} v1 file.
 *
 * <p>Derives {@code sourceSystem}, {@code backendId}, {@code acronym}, {@code presentation},
 * {@code version}, and {@code ontologyAccess} directly from the validated file, with optional CLI
 * overrides for {@code sourceSystem} and {@code backendId}.
 */
public final class NeutralVocabularySource implements SubmissionSource {

  static final int SYNTHETIC_SUBMISSION_ID = 1;

  private final Path file;
  private final String acronym;
  private final String sourceSystem;
  private final String backendId;
  private final @Nullable String version;
  private final @Nullable String releasedAt;
  private final OntologyAccess access;
  private final SourcePresentation presentation;
  private final @Nullable String retrievalUrl;

  public NeutralVocabularySource(Path file) throws IOException {
    this(file, null, null);
  }

  public NeutralVocabularySource(Path file, @Nullable String sourceSystemOverride, @Nullable String backendOverride)
      throws IOException {
    Objects.requireNonNull(file, "file");
    this.file = file.toAbsolutePath().normalize();
    JsonNode root = NeutralVocabularyFormat.readAndValidate(this.file);

    this.acronym = Objects.requireNonNull(NeutralVocabularyFormat.text(root, "acronym"));
    String fileSourceSystem = NeutralVocabularyFormat.text(root, "sourceSystem");
    String resolvedSystem = (sourceSystemOverride != null && !sourceSystemOverride.isBlank())
        ? sourceSystemOverride
        : (fileSourceSystem != null ? fileSourceSystem : NeutralVocabularyFormat.DEFAULT_SOURCE_SYSTEM);
    this.sourceSystem = SourceKey.normalizeSystem(resolvedSystem);

    String fileBackend = NeutralVocabularyFormat.text(root, "backend");
    this.backendId = (backendOverride != null && !backendOverride.isBlank())
        ? backendOverride.trim()
        : (fileBackend != null ? fileBackend : NeutralVocabularyFormat.DEFAULT_BACKEND);

    this.version = NeutralVocabularyFormat.text(root, "version");
    this.releasedAt = NeutralVocabularyFormat.text(root, "releasedAt");

    String viewingRestriction = NeutralVocabularyFormat.text(root, "viewingRestriction");
    String license = NeutralVocabularyFormat.text(root, "license");
    String title = Objects.requireNonNull(NeutralVocabularyFormat.text(root, "title"));
    this.access = new OntologyAccess(
        viewingRestriction != null ? viewingRestriction : NeutralVocabularyFormat.DEFAULT_VIEWING_RESTRICTION,
        license,
        title);

    this.presentation = NeutralVocabularyExtractor.readPresentation(root, this.sourceSystem, this.backendId);

    String sourceUrl = NeutralVocabularyFormat.text(root.get("provenance"), "sourceUrl");
    this.retrievalUrl = (sourceUrl != null && (sourceUrl.startsWith("http://") || sourceUrl.startsWith("https://")))
        ? sourceUrl : null;
  }

  /** The vocabulary acronym declared in the neutral file. */
  public String acronym() {
    return acronym;
  }

  /** The source file path on disk. */
  public Path file() {
    return file;
  }

  @Override
  public String sourceSystem() {
    return sourceSystem;
  }

  @Override
  public String backendId() {
    return backendId;
  }

  @Override
  public SourcePresentation presentation(String acronym) {
    return presentation;
  }

  @Override
  public OntologyAccess accessInfo(String acronym) {
    return access;
  }

  @Override
  public List<Submission> listSubmissions(String acronym) {
    return List.of(new Submission(SYNTHETIC_SUBMISSION_ID, version, releasedAt, NeutralVocabularyFormat.FORMAT));
  }

  @Override
  public Submission latestSubmission(String acronym) {
    return listSubmissions(acronym).get(0);
  }

  @Override
  public Path download(String acronym, int submissionId, Path targetDir) throws IOException {
    if (submissionId != SYNTHETIC_SUBMISSION_ID) {
      throw new IllegalArgumentException("Neutral file source has only submission " + SYNTHETIC_SUBMISSION_ID);
    }
    Files.createDirectories(targetDir);
    Path copy = Files.createTempFile(targetDir, "neutral-", ".json");
    Files.copy(file, copy, StandardCopyOption.REPLACE_EXISTING);
    return copy;
  }

  @Override
  public @Nullable String retrievalUrl(String acronym, Submission submission) {
    return retrievalUrl;
  }
}
