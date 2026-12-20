package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

import java.sql.SQLException;
import java.util.Map;

/**
 * The IRI an extraction reads a document under, against which OWLAPI resolves the document's relative IRIs, and the
 * rule that chose it.
 *
 * <p>A document that writes a relative IRI and declares no {@code xml:base} or {@code @base} gets its concepts' IRIs
 * from the location it is read from. Reading a download from its local path made those IRIs, and the release's
 * identity, depend on the directory of the machine that ingested it: COGAT submission 8 extracted from two
 * directories produced two identities, and 4,051 of its 4,053 concepts carried a workstation path. Every extraction
 * now reads the document under a base chosen by these rules, in order:
 * <ol>
 *   <li>{@value #SOURCE_OVERRIDE}: a submission listed in {@link #OVERRIDES} is read under the base its distributor
 *       published identifiers under. BioPortal resolved COGAT submission 8 against its repository file, and
 *       production artifacts store those IRIs, so the same base reproduces them.</li>
 *   <li>{@value #RETRIEVAL_URL}: otherwise the URL the submission is retrieved from, such as BioPortal's
 *       {@code /ontologies/<ACRONYM>/submissions/<id>/download} ({@link SubmissionSource#retrievalUrl}).</li>
 *   <li>{@value #DETERMINISTIC}: a submission retrieved from no URL, such as a local or synthetic file, is read
 *       under {@code cedar-ingest:/<sourceSystem>/<acronym>/<fileHash>}, each segment percent-encoded.</li>
 * </ol>
 * None of these is a local path. The last is hierarchical on purpose: a relative reference cannot be resolved against
 * an opaque IRI such as a {@code urn:}, so RDF4J refuses to parse a document that writes one under such a base and
 * OWLAPI leaves the reference unresolved. Its scheme is one no fetcher serves, so an import resolved against it is
 * recorded as missing rather than fetched.
 *
 * <p>A replay of an existing snapshot reads the download under the base the snapshot recorded ({@value #RECORDED}); a
 * snapshot extracted before this rule recorded none, and is replayed under the local document its concepts name
 * ({@value #LEGACY_FILE}), or, when none does, under the deterministic base, since it resolved no relative concept
 * IRI. An IRI a publisher wrote in full, {@code file:} IRIs included, is unaffected.
 */
record DocumentBase(String documentIri, String policy) {

  /** A distributor's published base for one submission ({@link #OVERRIDES}). */
  static final String SOURCE_OVERRIDE = "source-override";
  /** The URL the submission was retrieved from. */
  static final String RETRIEVAL_URL = "retrieval-url";
  /** A base derived from the source and the download's hash, for a submission with no retrieval URL. */
  static final String DETERMINISTIC = "deterministic";

  /** The scheme of the deterministic base. */
  static final String DETERMINISTIC_SCHEME = "cedar-ingest";
  /** The base an existing snapshot recorded, for a replay of it. */
  static final String RECORDED = "recorded";
  /** The local document a snapshot extracted before this rule resolved its relative IRIs against. */
  static final String LEGACY_FILE = "legacy-file";

  /**
   * Submissions read under their distributor's published base, keyed by {@code <backend>:<ACRONYM>:<submissionId>}.
   * Each entry is the base the distributor resolved the submission's relative IRIs against when it published them;
   * add one only when production artifacts already store identifiers under that base.
   */
  static final Map<String, String> OVERRIDES = Map.of(
      // BioPortal parsed COGAT submission 8 from its repository file; its classes are published as
      // file:/srv/ncbo/repository/COGAT/8/cogat.owl#<name>, and production templates store those IRIs.
      "bioportal:COGAT:8", "file:/srv/ncbo/repository/COGAT/8/cogat.owl");

  private static final ObjectMapper JSON = new ObjectMapper();

  /** The base a new extraction of a submission reads its document under. */
  static DocumentBase forSubmission(String backend, String sourceSystem, String acronym, int submissionId,
                                    @Nullable String retrievalUrl, String fileHash) {
    String override = OVERRIDES.get(backend + ":" + acronym + ":" + submissionId);
    if (override != null) {
      return new DocumentBase(override, SOURCE_OVERRIDE);
    }
    if (retrievalUrl != null && !retrievalUrl.isBlank() && !retrievalUrl.regionMatches(true, 0, "file:", 0, 5)) {
      return new DocumentBase(retrievalUrl, RETRIEVAL_URL);
    }
    return deterministic(sourceSystem, acronym, fileHash);
  }

  /** The deterministic base of a submission retrieved from no URL. */
  static DocumentBase deterministic(String sourceSystem, String acronym, String fileHash) {
    return new DocumentBase(DETERMINISTIC_SCHEME + ":/" + segment(SourceKey.normalizeSystem(sourceSystem)) + "/"
        + segment(acronym) + "/" + segment(fileHash), DETERMINISTIC);
  }

  /** A path segment holding {@code value}: every byte outside RFC 3986's unreserved set is percent-encoded. */
  private static String segment(String value) {
    StringBuilder out = new StringBuilder();
    for (byte b : value.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
      int c = b & 0xff;
      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.'
          || c == '_' || c == '~') {
        out.append((char) c);
      } else {
        out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
            .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
      }
    }
    return out.toString();
  }

  /**
   * The base a replay of {@code snapshot}, whose download hashes to {@code fileHash}, reads the download under: the
   * base the snapshot recorded, else the local document its concepts resolved against, else the deterministic base.
   */
  static DocumentBase forReplay(SnapshotStore snapshot, String sourceSystem, String acronym, String fileHash)
      throws SQLException {
    String recorded = recordedDocumentIri(snapshot);
    if (recorded != null) {
      return new DocumentBase(recorded, RECORDED);
    }
    var legacy = snapshot.uniqueFileDocumentIri();
    if (legacy.isPresent()) {
      return new DocumentBase(legacy.get(), LEGACY_FILE);
    }
    return deterministic(sourceSystem, acronym, fileHash);
  }

  /** The document IRI a snapshot's {@code extraction_provenance} records, or null. */
  static @Nullable String recordedDocumentIri(SnapshotStore snapshot) throws SQLException {
    String provenance = snapshot.getMeta(ExtractionProvenance.META_KEY).orElse(null);
    if (provenance == null) return null;
    try {
      JsonNode node = JSON.readTree(provenance).path("documentIri");
      return node.isTextual() && !node.asText().isBlank() ? node.asText() : null;
    } catch (JsonProcessingException e) {
      return null;
    }
  }
}
