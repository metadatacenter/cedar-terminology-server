package org.metadatacenter.terms.search;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SourcePresentation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Revision signals for public resource descriptions.
 *
 * <p>Two opaque tokens let a client keep a description without downloading it again. A validator
 * identifies one description as the server would produce it now for one requested reference. It is a
 * hash over the contract revision, the visibility class of the resolved release, the requested
 * identity (kind, authority, acronym, source IRI, resource IRI and exact pin or moving alias) and the
 * complete serialized description (resolved release, canonical source and public links). A source
 * revision identifies the catalog state of one served acronym: whether it is served, every held
 * release, the release {@code latest} points to, that release's identity and its stored public-link
 * presentation.
 *
 * <p>Both tokens hash public catalog data only. Neither carries a credential, a principal, a file
 * path or anything a request supplied other than the public reference it names.
 */
public final class ResourceRevisions {
  private static final Logger log = LoggerFactory.getLogger(ResourceRevisions.class);

  /** Media type that negotiates the revision extension of {@code POST /resources/describe}. */
  public static final String MEDIA_TYPE = "application/vnd.cedar.resource-revision+json";
  /** Longest validator or revision token accepted from a client. */
  public static final int MAX_TOKEN_LENGTH = 64;
  /** Most sources one revision request may name. */
  public static final int MAX_SOURCES = BatchResourceDescription.MAX_ITEMS;
  /** How long a computed source revision is reused before the catalog is read again. */
  public static final long DEFAULT_REFRESH_MILLIS = 2_000L;

  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._-]{1," + MAX_TOKEN_LENGTH + "}");
  private static final String PROTOCOL = "cedar-resource-revision/1";
  /**
   * Changes whenever the closed links contract changes, so every validator and source revision issued
   * under an earlier contract stops matching.
   */
  static final String CONTRACT_REVISION = contractRevision();

  private final @Nullable CatalogSnapshotProvider provider;
  private final long refreshNanos;
  private final LongSupplier nanoClock;
  // Only served acronyms are remembered, so the map is bounded by the serving allowlist rather than
  // by what clients send.
  private final ConcurrentHashMap<String, Memo> memo = new ConcurrentHashMap<>();

  private record Memo(String revision, long computedAt) {}

  /** The answer to {@code GET /resources/revision}. */
  @Schema(
      name = "ResourceRevisionSignal",
      description = "Opaque revision of each requested source acronym. A changed value means descriptions "
          + "from that source must be revalidated; an unchanged value does not prove that a stored public "
          + "link is current, which per-reference validators decide.",
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record Signal(
      @Schema(
          requiredMode = Schema.RequiredMode.REQUIRED,
          description = "Source acronym to opaque source revision, in acronym order. An acronym the server "
              + "does not serve has a revision too, so a source that stops being served is reported as a change.")
      SortedMap<String, String> sources) {}

  public ResourceRevisions(@Nullable CatalogSnapshotProvider provider) {
    this(provider, DEFAULT_REFRESH_MILLIS, System::nanoTime);
  }

  /** A tracker that reuses a revision for {@code refreshMillis}, measured on {@code nanoClock}. */
  public ResourceRevisions(@Nullable CatalogSnapshotProvider provider, long refreshMillis, LongSupplier nanoClock) {
    this.provider = provider;
    this.refreshNanos = Math.max(0L, refreshMillis) * 1_000_000L;
    this.nanoClock = nanoClock;
  }

  /** Whether a client-supplied validator could have been issued by this server. */
  public static boolean isWellFormedToken(@Nullable String value) {
    return value != null && TOKEN.matcher(value).matches();
  }

  /**
   * Revision of each acronym, in acronym order. An acronym whose catalog state cannot be read is left
   * out, so the caller reports no revision for it rather than one that claims stability.
   */
  public SortedMap<String, String> sourceRevisions(Collection<String> acronyms) {
    SortedMap<String, String> out = new TreeMap<>();
    for (String acronym : acronyms) {
      if (out.containsKey(acronym)) continue;
      String revision = sourceRevision(acronym);
      if (revision != null) out.put(acronym, revision);
    }
    return out;
  }

  /** Revision of one acronym, or null when its catalog state cannot be read. */
  public @Nullable String sourceRevision(String acronym) {
    if (provider == null || !provider.serves(acronym)) {
      return token("s1-", List.of(PROTOCOL, CONTRACT_REVISION, "unserved", acronym));
    }
    // The time is taken before the catalog is read. A revision is then never newer than the
    // descriptions resolved after it, so a client can only revalidate once too often, never miss a change.
    long startedAt = nanoClock.getAsLong();
    Memo known = memo.get(acronym);
    if (known != null && startedAt - known.computedAt() < refreshNanos) return known.revision();
    try {
      String revision = computeSourceRevision(provider, acronym);
      memo.put(acronym, new Memo(revision, startedAt));
      return revision;
    } catch (SQLException | RuntimeException e) {
      log.warn("Could not compute the revision of terminology source {}", acronym, e);
      memo.remove(acronym);
      return null;
    }
  }

  private static String computeSourceRevision(CatalogSnapshotProvider provider, String acronym) throws SQLException {
    List<@Nullable String> material = new ArrayList<>();
    material.add(PROTOCOL);
    material.add(CONTRACT_REVISION);
    material.add("served");
    material.add(acronym);
    material.add(ResourceDescriptionService.publicBase());
    var snapshots = new ArrayList<>(provider.catalog().listSnapshots(acronym));
    snapshots.sort(Comparator.comparing(CatalogStore.SnapshotInfo::versionId));
    material.add(Integer.toString(snapshots.size()));
    for (CatalogStore.SnapshotInfo snapshot : snapshots) {
      material.add(snapshot.versionId());
      material.add(snapshot.fileHash());
      material.add(snapshot.licenseTier());
      material.add(snapshot.declaredVersion());
      material.add(snapshot.releasedAt());
      material.add(snapshot.ingestedAt());
    }
    var latest = provider.snapshotInfo(acronym, null);
    if (latest.isEmpty()) {
      material.add("no-latest");
    } else {
      String version = latest.get().versionId();
      material.add(version);
      var identity = provider.sourceIdentity(acronym, version);
      material.add(identity.map(CatalogStore.SnapshotIdentity::name).orElse(null));
      material.add(identity.map(CatalogStore.SnapshotIdentity::iri).orElse(null));
      // Public links are corrected in place, without a new release, so the stored presentation of the
      // current release is part of the source revision.
      var store = provider.forOntology(acronym, version);
      material.add(store.isPresent() ? store.get().getMeta(SourcePresentation.META_KEY).orElse(null) : "unopened");
    }
    return token("s1-", material);
  }

  /**
   * Validator of one description for one requested reference.
   *
   * @param requested the canonical requested identity: kind, authority, acronym, source IRI, term IRI,
   *                  base IRI and exact pin, or null for the moving {@code latest} alias
   * @param visibility the visibility class of the resolved release, never a principal
   * @param description the description exactly as serialized for the client
   */
  static String validator(List<@Nullable String> requested, String visibility, byte[] description) {
    List<@Nullable String> material = new ArrayList<>(requested.size() + 4);
    material.add(PROTOCOL);
    material.add(CONTRACT_REVISION);
    material.add(visibility);
    material.addAll(requested);
    material.add(new String(description, StandardCharsets.UTF_8));
    return token("v1-", material);
  }

  /** Strong entity tag for a serialized revision signal. */
  public static String entityTag(byte[] body) {
    return token("e1-", List.of(PROTOCOL, new String(body, StandardCharsets.UTF_8)));
  }

  /**
   * Whether an {@code If-None-Match} header names the given entity tag, using the weak comparison that
   * RFC 9110 prescribes for that header.
   */
  public static boolean matchesIfNoneMatch(@Nullable String header, String tag) {
    if (header == null) return false;
    for (String candidate : header.split(",")) {
      String value = candidate.trim();
      if (value.equals("*")) return true;
      if (value.startsWith("W/")) value = value.substring(2);
      if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
          && value.substring(1, value.length() - 1).equals(tag)) {
        return true;
      }
    }
    return false;
  }

  // Each field is length-prefixed, so no two different field lists hash the same bytes.
  private static String token(String prefix, List<@Nullable String> fields) {
    MessageDigest digest = sha256();
    for (String field : fields) {
      if (field == null) {
        digest.update(new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff});
        continue;
      }
      byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
      int length = bytes.length;
      digest.update(new byte[] {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length});
      digest.update(bytes);
    }
    byte[] hash = digest.digest();
    // 128 bits is far beyond any collision a catalog could produce and keeps 100 tokens under 3 KiB.
    return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(java.util.Arrays.copyOf(hash, 16));
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  private static String contractRevision() {
    try (InputStream in = ResourceRevisions.class.getResourceAsStream("/contracts/terminology-links.schema.json")) {
      if (in == null) throw new IllegalStateException("Missing terminology links contract");
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      in.transferTo(bytes);
      return token("c1-", List.of(PROTOCOL, bytes.toString(StandardCharsets.UTF_8)));
    } catch (IOException e) {
      throw new IllegalStateException("Could not read the terminology links contract", e);
    }
  }
}
