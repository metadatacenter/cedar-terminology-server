package org.metadatacenter.terms.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SourcePresentation;
import org.metadatacenter.terms.store.SnapshotStore;

import java.net.URI;
import org.metadatacenter.artifacts.model.core.fields.constraints.ConstraintLinks;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.*;
import org.jspecify.annotations.Nullable;

/** Public presentation from CEDAR constraint identity. Never substitutes a missing pin. */
public final class ResourceDescriptionService {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final @Nullable CatalogSnapshotProvider provider;
  private static @Nullable String publicBase;
  public static void configurePublicBase(String base) { publicBase = base == null ? null : base.replaceAll("/+$", ""); }


  private record Release(String acronym, String version) {}
  private record Metadata(Optional<SourcePresentation> profile, @Nullable String iri, CatalogStore.SnapshotInfo info) {}

  // Only a search response can reuse immutable release metadata. Always ask the provider for the
  // live store when checking a member, since an idle snapshot can be evicted between lookups.
  private final @Nullable Map<Release, Metadata> releases;

  public ResourceDescriptionService(@Nullable CatalogSnapshotProvider provider) {
    this(provider, null);
  }

  private ResourceDescriptionService(@Nullable CatalogSnapshotProvider provider, @Nullable Map<Release, Metadata> releases) {
    this.provider = provider;
    this.releases = releases;
  }

  static ResourceDescriptionService forSearchResponse(CatalogSnapshotProvider provider) {
    return new ResourceDescriptionService(provider, new HashMap<>());
  }

  void remember(CatalogStore.IndexedRelease release, Optional<SourcePresentation> profile) {
    var snapshot = release.snapshot();
    if (releases != null) {
      releases.put(new Release(snapshot.acronym(), snapshot.versionId()),
          new Metadata(profile, release.iri(), snapshot));
    }
  }

  private @Nullable Metadata cached(String acronym, @Nullable String version) {
    return releases == null || version == null ? null : releases.get(new Release(acronym, version));
  }

  Optional<SourcePresentation> presentationFor(ResourceDescription.Reference source) throws SQLException {
    String version = source.version() == null ? null : source.version().id();
    Metadata known = cached(source.sourceAcronym(), version);
    if (known != null) return known.profile();
    if (provider == null) return Optional.empty();
    var store = provider.forOntology(source.sourceAcronym(), version);
    return store.isEmpty() ? Optional.empty() : presentation(store.get());
  }

  public static Optional<SourcePresentation> presentation(SnapshotStore store) throws SQLException {
    var encoded = store.getMeta(SourcePresentation.META_KEY);
    if (encoded.isEmpty()) return Optional.empty();
    try {
      return Optional.ofNullable(JSON.readValue(encoded.get(), SourcePresentation.class));
    } catch (java.io.IOException e) {
      throw new SQLException("Invalid stored resource presentation", e);
    }
  }

  public ResourceDescription describe(ResourceDescription.Reference requested) throws SQLException {
    String type = requested.type();
    if (type == null || !Set.of("class", "branch", "ontology", "valueSet", "property").contains(type))
      throw new IllegalArgumentException("Unknown constraint type");
    String acronym = requested.sourceAcronym();
    if (acronym == null || acronym.isBlank()) throw new IllegalArgumentException("sourceAcronym is required");
    String iri = switch (type) {
      case "ontology" -> requested.sourceIri();
      case "branch", "valueSet" -> requested.termBaseIri();
      default -> requested.termIri();
    };
    if (!type.equals("ontology") && (iri == null || iri.isBlank()))
      throw new IllegalArgumentException("The constraint needs its termIri or termBaseIri");
    String version = requested.version() == null ? null : requested.version().id();
    var store = provider == null ? Optional.<SnapshotStore>empty() : provider.forOntology(acronym, version);
    if (provider == null || store.isEmpty()) {
      boolean pinned = version != null && !version.isBlank() && !"latest".equalsIgnoreCase(version.trim());
      throw new NotFoundException(pinned ? "The requested version is not held" : "The source is not served");
    }
    SnapshotStore snapshot = store.get();
    Metadata metadata = cached(acronym, version);
    if (metadata == null) {
      var profile = presentation(snapshot);
      String sourceIri = provider.sourceIdentity(acronym, version).map(CatalogStore.SnapshotIdentity::iri).orElse(null);
      var info = provider.snapshotInfo(acronym, version).orElseThrow();
      metadata = new Metadata(profile, sourceIri, info);
      // Tags, dates and latest may move. Cache only a request for the resolved content ID.
      if (releases != null && info.versionId().equals(version)) {
        releases.put(new Release(acronym, info.versionId()), metadata);
      }
    }
    var profile = metadata.profile();
    String sourceIri = metadata.iri();
    if (requested.sourceSystem() != null && profile.isPresent()
        && !requested.sourceSystem().equals(profile.get().sourceSystem()))
      throw new NotFoundException("The source identity does not match");
    if (requested.sourceIri() != null && !requested.sourceIri().equals(sourceIri))
      throw new NotFoundException("The source identity does not match");
    var info = metadata.info();
    var resolved = new SearchResponse.VersionInfo(info.versionId(), info.effectiveDate(), info.declaredVersion());
    var constraint = new ResourceDescription.Reference(type,
        profile.map(SourcePresentation::sourceSystem).orElse(requested.sourceSystem()), acronym, sourceIri,
        requested.termIri(), requested.termBaseIri(), resolved);
    if (type.equals("property")) {
      boolean found = false;
      if (snapshot.properties().available()) {
        for (String propertyKind : List.of("object", "datatype", "annotation"))
          if (snapshot.properties().property(iri, propertyKind).isPresent()) { found = true; break; }
      }
      if (!found) throw new NotFoundException("The property is not held in this version");
    } else if (!type.equals("ontology") && snapshot.get(iri).isEmpty()) {
      throw new NotFoundException("The resource is not held in this version");
    }
    return new ResourceDescription(constraint,
        profile.map(p -> landingPage(p, type, acronym, iri, info.versionId())).orElse(null));
  }

  /** Optional enrichment must not turn an otherwise usable search result into a failed search. */
  public @Nullable ConstraintLinks linksFor(ResourceDescription.Reference reference) throws SQLException {
    try { return describe(reference).links(); }
    catch (NotFoundException e) { return null; }
  }

  public static final class NotFoundException extends RuntimeException {
    public NotFoundException(String message) { super(message); }
  }

  static @Nullable ConstraintLinks landingPage(SourcePresentation profile, String type, String acronym, @Nullable String iri,
                                               @Nullable String version) {
    var pattern = profile.links() == null ? null : profile.links().get(type);
    if (iri != null && profile.resourceLinks() != null && profile.resourceLinks().containsKey(iri))
      pattern = profile.resourceLinks().get(iri);
    if (pattern == null) return null;
    String page = expand(pattern.landingPage(), type, acronym, iri, version);
    String icon = expand(pattern.icon(), type, acronym, iri, version);
    return page == null && icon == null ? null : new ConstraintLinks(page, icon);
  }

  private static @Nullable String expand(@Nullable String pattern, String type, String acronym, @Nullable String iri,
                                         @Nullable String version) {
    if (pattern == null || pattern.contains("{serviceBase}") && publicBase == null
        || version == null && pattern.contains("{version.id}")) return null;
    String href = pattern.replace("{sourceAcronym}", encode(acronym))
        .replace("{sourceIri}", "ontology".equals(type) ? encode(iri) : "")
        .replace("{termIri}", encode(iri)).replace("{termBaseIri}", encode(iri))
        .replace("{termIriRaw}", iri == null ? "" : iri).replace("{version.id}", encode(version))
        .replace("{serviceBase}", publicBase == null ? "" : publicBase);
    try {
      URI uri = URI.create(href);
      if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
          || uri.getHost() == null || uri.getUserInfo() != null) return null;
      return uri.toASCIIString();
    } catch (IllegalArgumentException ignored) { return null; }
  }

  private static String encode(@Nullable String text) {
    return URLEncoder.encode(text == null ? "" : text, StandardCharsets.UTF_8).replace("+", "%20");
  }
}
