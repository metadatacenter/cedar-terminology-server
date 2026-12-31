package org.metadatacenter.cedar.terminology;

import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import org.metadatacenter.cedar.cache.Cache;
import org.metadatacenter.cedar.terminology.resources.AbstractTerminologyServerResource;
import org.metadatacenter.cedar.terminology.resources.VersionAwareSearchResource;
import org.metadatacenter.cedar.terminology.resources.ResourceDescriptionResource;
import org.metadatacenter.cedar.terminology.resources.ValueConstraintEvaluationResource;
import org.metadatacenter.cedar.terminology.resources.VersionedPropertyResource;
import org.metadatacenter.cedar.terminology.resources.bioportal.*;
import org.metadatacenter.cedar.terminology.utils.logging.LogResponseFilter;
import org.metadatacenter.cedar.util.dw.CedarDependencyHealthCheck;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceIndexResource;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceApplication;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.LocalStoreConfig;
import org.metadatacenter.model.ServerName;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.ITerminologyService;
import org.metadatacenter.terms.LocalStoreReadiness;
import org.metadatacenter.terms.RoutingTerminologyService;
import org.metadatacenter.terms.SqliteTerminologyService;
import org.metadatacenter.terms.TerminologyService;
import org.metadatacenter.terms.TerminologyMonitor;
import org.metadatacenter.terms.codesystem.CodeSystemRegistry;
import org.metadatacenter.terms.evaluation.ValueConstraintEvaluationService;
import org.metadatacenter.terms.refresh.RefreshManager;
import org.metadatacenter.cedar.terminology.resources.TerminologyReportResource;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.AsyncPickerTelemetryWriter;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.PickerTelemetryStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.util.HttpUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

public class TerminologyServerApplication extends CedarMicroserviceApplication<TerminologyServerConfiguration> {

  private static final Logger log = LoggerFactory.getLogger(TerminologyServerApplication.class);

  // Optional overrides for the local-store config, primarily for tests and IDE run configs. They
  // deliberately avoid the "cedar." prefix: CedarConfig claims "cedar.*" system properties as
  // Dropwizard config overrides and applies them to every config it builds (main, search, rules),
  // so a "cedar.terminology.*" property breaks the search/rules configs. The declarative source is
  // terminology.localStore in cedar-main.yml; these properties, when set, take precedence.
  static final String PROP_CATALOG_PATH = "terminologyStore.catalogPath";
  static final String PROP_LOCAL_ONTOLOGIES = "terminologyStore.localOntologies";
  // The subset of localOntologies whose roots are also proven BioPortal-equivalent, so the tree-browse
  // entry points (root classes, class tree) are served locally too. An ontology in localOntologies but
  // not here is served locally for search/integrated-search but browses from BioPortal (its local
  // roots still diverge). Blank => same as localOntologies (browse everything local).
  static final String PROP_LOCAL_ROOTS_ONTOLOGIES = "terminologyStore.localRootsOntologies";
  static final String PROP_LOCAL_IDENTIFIERS = "terminologyStore.localIdentifierOntologies";
  // Strict mode: locally-served ontologies never fall back to BioPortal (used by the equivalence
  // harness so a local gap fails loudly instead of being masked by a BioPortal answer).
  static final String PROP_LOCAL_ONLY = "terminologyStore.localOnly";
  // The cross-snapshot index, built by SearchIndexJob. Optional: without it a version-aware search
  // must name its sources, because the alternative is opening every snapshot in the catalog.
  static final String PROP_SEARCH_INDEX_PATH = "terminologyStore.searchIndexPath";
  // Intra-fold Terms-tab ontology ranking backed by ontology_prior / ontology_base_prefix in catalog.db.
  static final String PROP_RANKING_ENABLED = "terminologyStore.rankingEnabled";
  static final String PROP_RANKING_DEF_BEFORE_PRIOR = "terminologyStore.rankingDefinitionBeforePrior";
  static final String PROP_RANKING_DEF_BONUS = "terminologyStore.rankingDefinitionBonus";
  static final String PROP_RANKING_BRANCH_DEF_BONUS = "terminologyStore.rankingBranchDefinitionBonus";
  static final String PROP_RANKING_BRANCH_BREADTH_BONUS = "terminologyStore.rankingBranchBreadthBonus";
  // Separate SQLite WAL store for shadow-logged picker selection events (never touches catalog.sqlite).
  static final String PROP_TELEMETRY_ENABLED = "terminologyStore.telemetryEnabled";
  static final String PROP_TELEMETRY_PATH = "terminologyStore.telemetryPath";

  private @Nullable TerminologyMonitor monitor;
  private @Nullable RefreshManager refresh;
  // The configured catalog, and why it is not served. Both are null when the local store is disabled;
  // the failure is null when the store is served.
  private @Nullable String localStorePath;
  private @Nullable Exception localStoreFailure;
  // The configured cross-snapshot index, and why it is not searched. Both are null when no index
  // is configured; the failure is null when it is searched.
  private @Nullable String searchIndexPath;
  private @Nullable Exception searchIndexFailure;
  protected static @Nullable ITerminologyService terminologyService;
  // Version-aware search needs the store itself rather than the routed service: it assumes the local
  // catalog and reports unavailable without one, so it cannot be expressed as a route to BioPortal.
  // Null when no catalog is configured, which is what the endpoint reports.
  protected static @Nullable VersionAwareSearchService versionAwareSearchService;
  protected static @Nullable AsyncPickerTelemetryWriter pickerTelemetryWriter;

  public static void main(String[] args) throws Exception {
    new TerminologyServerApplication().run(args);
  }

  @Override
  protected ServerName getServerName() {
    return ServerName.TERMINOLOGY;
  }

  @Override
  protected void initializeWithBootstrap(Bootstrap<TerminologyServerConfiguration> bootstrap, CedarConfig cedarConfig) {
  }

  @Override
  public void initializeApp() {
    // Links go to the browser-facing HTTPS endpoint. The inter-service base is a private hop,
    // and its host is deliberately not part of this service's own filtered environment.
    org.metadatacenter.terms.search.ResourceDescriptionService.configurePublicBase(
        "https://terminology." + cedarConfig.getHost());
    // BioPortal's own connect and response timeouts, over the shared external class of outbound
    // call. Done before the service below makes its first request.
    HttpUtil.install(cedarConfig.getTerminologyConfig().getBioPortal().getConnectTimeout(),
        cedarConfig.getTerminologyConfig().getBioPortal().getSocketTimeout());

    TerminologyService bioPortalService =
        new TerminologyService(cedarConfig.getTerminologyConfig().getBioPortal().getBasePath(),
            cedarConfig.getTerminologyConfig().getBioPortal().getConnectTimeout(),
            cedarConfig.getTerminologyConfig().getBioPortal().getSocketTimeout());
    // The cache's holds are static; what an earlier start in this JVM fetched came from another backend.
    Cache.clear();
    Cache.injectBioPortalApiKey(cedarConfig.getTerminologyConfig().getBioPortal().getApiKey());
    // Route each request to a local (version-aware) backend when the ontology is served locally,
    // else BioPortal. The local backend is enabled only when a catalog path and a non-empty
    // allowlist are configured; otherwise every request is served by BioPortal (behavior unchanged).
    ITerminologyService service = buildTerminologyService(bioPortalService);
    terminologyService = service;
    AbstractTerminologyServerResource.injectTerminologyService(service);
    VersionAwareSearchResource.injectSearchService(versionAwareSearchService);
  }

  /**
   * Builds the terminology service from {@code terminology.localStore} configuration. When a
   * catalog path and a non-empty ontology list are configured, routed requests for those ingested
   * ontologies are served from the local SQLite store, falling back to BioPortal for everything
   * else. Otherwise, or on any failure opening the catalog, the service is BioPortal-only.
   */
  private ITerminologyService buildTerminologyService(TerminologyService bioPortalService) {
    LocalStoreConfig localStore = cedarConfig.getTerminologyConfig().getLocalStore();
    String catalogPath = firstNonBlank(System.getProperty(PROP_CATALOG_PATH),
        localStore == null ? null : localStore.getCatalogPath());
    // Every service a catalog opens is static, so a start without one must clear what an earlier start in the same
    // JVM opened, or it serves that store instead of answering that none is configured.
    monitor = null;
    refresh = null;
    localStorePath = null;
    localStoreFailure = null;
    searchIndexPath = null;
    searchIndexFailure = null;
    versionAwareSearchService = null;
    pickerTelemetryWriter = null;
    VersionAwareSearchResource.injectTelemetryWriter(null);
    VersionedPropertyResource.injectService(null);
    ResourceDescriptionResource.injectService(new org.metadatacenter.terms.search.ResourceDescriptionService(null));
    String bpApiKey = cedarConfig.getTerminologyConfig().getBioPortal().getApiKey();
    CodeSystemRegistry.LiveTermVerifier liveVerifier = (bpApiKey == null || bpApiKey.isBlank())
        ? null
        : new org.metadatacenter.terms.codesystem.BioPortalLiveTermVerifier(bioPortalService, bpApiKey);
    ValueConstraintEvaluationResource.injectService(null);
    TermVerificationResource.injectEvaluationService(null);
    Set<String> localOntologies = parseAllowlist(firstNonBlank(System.getProperty(PROP_LOCAL_ONTOLOGIES),
        localStore == null ? null : localStore.getLocalOntologies()));
    Set<String> localIdentifiers = parseAllowlist(System.getProperty(PROP_LOCAL_IDENTIFIERS));
    if (catalogPath == null || catalogPath.isBlank() || localOntologies.isEmpty()) {
      if (!localIdentifiers.isEmpty()) throw new IllegalStateException("Local identifiers require a terminology store");
      log.info("Local terminology store disabled; serving all ontologies via BioPortal");
      return new RoutingTerminologyService(bioPortalService);
    }
    localStorePath = catalogPath;
    try {
      // Bring the catalog to the current schema before serving. Idempotent and additive, so a catalog
      // built by the ingest tools is unchanged; a pre-re-key acronym-keyed catalog is migrated to the
      // iri-keyed identity + ontology_source split this server queries. Without this the server would
      // query ontology_source against an unmigrated catalog that has none. A catalog that needs no
      // migration is not written, so this also succeeds on a read-only mount.
      CatalogStore catalog = CatalogStore.openForServing(catalogPath);
      // Roots-browse allowlist: blank means browse everything local (same as search). Otherwise only
      // these ontologies browse locally; the rest are local for search but browse from BioPortal.
      Set<String> rootsOntologies = parseAllowlist(System.getProperty(PROP_LOCAL_ROOTS_ONTOLOGIES));
      // The provider must resolve any ontology served on EITHER endpoint, so its allowlist is the
      // union of the search and browse sets. Availability is then gated per endpoint below, keeping
      // the two independent: an ontology may browse locally without searching locally (it passed the
      // roots gate but not the search gate) and vice versa. Gating browse on local.isAvailable alone
      // — which reflects the provider's allowlist — would silently require roots ⊆ search and drop
      // every browse-only ontology back to BioPortal.
      Set<String> served = new LinkedHashSet<>(localOntologies);
      served.addAll(rootsOntologies);
      CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, served);
      try {
        LocalStoreReadiness.requireServableCatalog(provider);
      } catch (SQLException | RuntimeException e) {
        provider.close(); // also closes the catalog
        throw e;
      }
      // One index, opened once and shared: version-aware search reads it, and integrated-search
      // reads it for the ontologies large enough that a snapshot answers them slowly.
      SearchIndexStore index = openSearchIndex(provider);
      SqliteTerminologyService local = new SqliteTerminologyService(provider, index, bioPortalService.bioPortalBase(),
          localIdentifiers);
      for (String acronym : localIdentifiers) {
        if (!localOntologies.contains(acronym) || (!rootsOntologies.isEmpty() && !rootsOntologies.contains(acronym))
            || !local.isAvailable(acronym)) {
          throw new IllegalStateException(acronym + " must serve both local search and browsing");
        }
      }
      // Over the union of the search and browse sets, like the provider: version-aware search has no
      // reason to refuse an ontology whose tree is served but whose search allowlist entry is absent.
      boolean rankingEnabled = Boolean.parseBoolean(System.getProperty(PROP_RANKING_ENABLED, "true"));
      boolean rankingDefBeforePrior = Boolean.parseBoolean(System.getProperty(PROP_RANKING_DEF_BEFORE_PRIOR, "false"));
      double rankingDefBonus = Double.parseDouble(System.getProperty(PROP_RANKING_DEF_BONUS,
          Double.toString(VersionAwareSearchService.DEFAULT_DEFINITION_BONUS)));
      double rankingBranchDefBonus = Double.parseDouble(System.getProperty(PROP_RANKING_BRANCH_DEF_BONUS,
          Double.toString(VersionAwareSearchService.DEFAULT_BRANCH_DEFINITION_BONUS)));
      double rankingBranchBreadthBonus = Double.parseDouble(System.getProperty(PROP_RANKING_BRANCH_BREADTH_BONUS,
          Double.toString(VersionAwareSearchService.DEFAULT_BRANCH_BREADTH_BONUS)));
      versionAwareSearchService = new VersionAwareSearchService(
          provider, index, rankingEnabled, rankingDefBeforePrior, rankingDefBonus,
          rankingBranchDefBonus, rankingBranchBreadthBonus);
      pickerTelemetryWriter = openPickerTelemetry(catalogPath);
      VersionAwareSearchResource.injectTelemetryWriter(pickerTelemetryWriter);
      ResourceDescriptionResource.injectService(new org.metadatacenter.terms.search.ResourceDescriptionService(provider));
      CodeSystemRegistry registry = CodeSystemRegistry.withProviderAndLiveVerifier(provider, liveVerifier);
      // Expansion, diff and code verification read the served snapshots alone, so they share the provider's
      // allowlist and the registry that maps a code system to the vocabulary that holds it.
      ValueConstraintEvaluationService evaluation = new ValueConstraintEvaluationService(provider, registry);
      ValueConstraintEvaluationResource.injectService(evaluation);
      TermVerificationResource.injectEvaluationService(evaluation);
      VersionedPropertyResource.injectService(new org.metadatacenter.terms.search.VersionedPropertyService(provider, index));
      boolean localOnly = Boolean.parseBoolean(System.getProperty(PROP_LOCAL_ONLY, "false"));
      RoutingTerminologyService.LocalAvailability search = localAvailability(localOntologies, local);
      RoutingTerminologyService.LocalAvailability browse = rootsOntologies.isEmpty()
          ? search
          : localAvailability(rootsOntologies, local);
      log.info("Local terminology store enabled from {} for {} search / {} browse ontologies (localOnly={})",
          catalogPath, localOntologies.size(), rootsOntologies.isEmpty() ? localOntologies.size() : rootsOntologies.size(),
          localOnly);
      monitor = new TerminologyMonitor(catalog, index, localOntologies, rootsOntologies, Path.of(catalogPath),
          index == null ? null : Path.of(System.getProperty(PROP_SEARCH_INDEX_PATH)), telemetryPath(catalogPath),
          java.time.Clock.systemUTC());
      if (cedarConfig.getTerminologyPolicy().refresh().enabled()) {
        var portal = cedarConfig.getTerminologyConfig().getBioPortal();
        refresh = new RefreshManager(Path.of(catalogPath), served, cedarConfig.getTerminologyPolicy(),
            portal.getBasePath(), portal.getApiKey(), cedarConfig.getExternalAuthorities().getEpaCompTox().getApiKey(),
            index == null ? null : Path.of(System.getProperty(PROP_SEARCH_INDEX_PATH)));
      }
      return new RoutingTerminologyService(bioPortalService, local, search, browse, localOnly);
    } catch (Exception e) {
      if (!localIdentifiers.isEmpty()) {
        throw new IllegalStateException("Cannot serve remote identifiers for " + localIdentifiers, e);
      }
      log.error("Failed to enable local terminology store from {}; serving via BioPortal only",
          catalogPath, e);
      localStoreFailure = e;
      return new RoutingTerminologyService(bioPortalService);
    }
  }

  /**
   * Opens the cross-snapshot index, or returns null when none is configured, it cannot be read, or it
   * holds nothing the catalog serves.
   *
   * Null is a working state rather than a failure: a search that names its sources is served from
   * the snapshots either way, and only a corpus-wide query needs this. It is logged either way, so
   * "why does a corpus-wide search say it needs a source" has an answer in the startup log. A
   * reason a configured index is not used is also kept, and the health report names it.
   */
  private @Nullable SearchIndexStore openSearchIndex(CatalogSnapshotProvider provider) {
    String path = System.getProperty(PROP_SEARCH_INDEX_PATH);
    if (path == null || path.isBlank()) {
      log.info("No cross-snapshot search index configured; a version-aware search must name its sources");
      return null;
    }
    searchIndexPath = path;
    try {
      SearchIndexStore index = SearchIndexStore.openForServing(path);
      try {
        LocalStoreReadiness.requireSearchableIndex(index, provider);
      } catch (SQLException | RuntimeException e) {
        index.close();
        throw e;
      }
      log.info("Cross-snapshot search index opened from {}: {} ontologies, {} terms",
          path, index.indexedOntologyCount(), index.termCount());
      return index;
    } catch (Exception e) {
      log.error("Failed to open the cross-snapshot search index at {}; corpus-wide search is off", path, e);
      searchIndexFailure = e;
      return null;
    }
  }

  public static @Nullable AsyncPickerTelemetryWriter openPickerTelemetry(String catalogPath) {
    if (!Boolean.parseBoolean(System.getProperty(PROP_TELEMETRY_ENABLED, "true"))) {
      return null;
    }
    Path target = telemetryPath(catalogPath);
    try {
      PickerTelemetryStore store = PickerTelemetryStore.openFile(target.toString());
      store.initSchema();
      log.info("Picker selection telemetry enabled at {} (weight 0 shadow capture)", target);
      return new AsyncPickerTelemetryWriter(store);
    } catch (Exception e) {
      log.warn("Failed to open picker telemetry store at {}; selection telemetry disabled", target, e);
      return null;
    }
  }

  private static Path telemetryPath(String catalogPath) {
    String explicit = System.getProperty(PROP_TELEMETRY_PATH);
    return (explicit != null && !explicit.isBlank())
        ? Path.of(explicit)
        : Path.of(catalogPath).toAbsolutePath().normalize().resolveSibling("telemetry.sqlite");
  }

  private static @Nullable String firstNonBlank(@Nullable String a, @Nullable String b) {
    if (a != null && !a.isBlank()) {
      return a;
    }
    return b;
  }

  private static RoutingTerminologyService.LocalAvailability localAvailability(
      Set<String> allowlist, SqliteTerminologyService local) {
    Set<SourceKey> allowedKeys = new LinkedHashSet<>();
    Set<String> allowedSystems = new LinkedHashSet<>();
    for (String token : allowlist) {
      if (token == null || token.isBlank()) continue;
      String trimmed = token.trim();
      if (trimmed.endsWith(":*") && trimmed.length() > 2) {
        allowedSystems.add(SourceKey.normalizeSystem(trimmed.substring(0, trimmed.length() - 2)));
      } else {
        allowedKeys.add(SourceKey.parse(trimmed));
      }
    }
    return new RoutingTerminologyService.LocalAvailability() {
      @Override
      public boolean isLocal(String ontology) {
        return isLocal(SourceKey.DEFAULT_SYSTEM, ontology);
      }

      @Override
      public boolean isLocal(@Nullable String sourceSystem, String ontology) {
        if (ontology == null || ontology.isBlank()) {
          return false;
        }
        SourceKey key = SourceKey.of(sourceSystem, ontology);
        boolean permitted = allowedKeys.contains(key) || allowedSystems.contains(key.sourceSystem())
            || key.isBioPortal() && local.servesUnversioned(sourceSystem, ontology);
        return permitted && local.isAvailable(key.sourceSystem(), key.acronym());
      }
    };
  }

  private static Set<String> parseAllowlist(@Nullable String csv) {
    if (csv == null || csv.isBlank()) {
      return Set.of();
    }
    return Arrays.stream(csv.split(","))
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  /**
   * Reports a configured catalog that is not served, because it did not open or holds no usable content.
   *
   * <p>BioPortal answers in its place by default, so the check reports and the server stays healthy: a
   * new Docker stack starts this way. A server set to serve locally only has nothing to fall back to
   * by its own configuration, so there the check fails.
   */
  private void registerLocalStoreHealth(Environment environment) {
    String path = localStorePath;
    if (path == null) {
      return;
    }
    Exception failure = localStoreFailure;
    String name = "The local terminology store at " + path;
    boolean localOnly = Boolean.parseBoolean(System.getProperty(PROP_LOCAL_ONLY, "false"));
    environment.healthChecks().register("terminology-store", localOnly
        ? CedarDependencyHealthCheck.gating(name, () -> rethrow(failure))
        : CedarDependencyHealthCheck.reporting(name, () -> rethrow(failure)));
  }

  private static void rethrow(@Nullable Exception failure) throws Exception {
    if (failure != null) {
      throw failure;
    }
  }

  /**
   * Reports a configured cross-snapshot index that did not open or holds no usable content.
   *
   * <p>Reporting rather than gating: the server keeps answering every request that names its
   * sources, and only corpus-wide search is lost. Without this check the loss appeared only in the
   * startup log, while the term picker's corpus-wide searches failed. The health message reaches
   * Monitoring, where an operator reads it.
   */
  private void registerSearchIndexHealth(Environment environment) {
    String path = searchIndexPath;
    if (path == null) {
      return;
    }
    Exception failure = searchIndexFailure;
    environment.healthChecks().register("search-index", CedarDependencyHealthCheck.reporting(
        "The cross-snapshot search index at " + path, () -> rethrow(failure)));
  }

  @Override
  public void runApp(TerminologyServerConfiguration configuration, Environment environment) {

    final CedarMicroserviceIndexResource index =
        new CedarMicroserviceIndexResource(cedarConfig, getServerName());

    registerLocalStoreHealth(environment);
    registerSearchIndexHealth(environment);
    environment.jersey().register(new RetiredTerminologyQueryFilter());
    environment.jersey().register(new CodedCompositionRefusalMapper());
    environment.jersey().register(index);
    // Register resources
    var manager = refresh;
    if (manager != null) {
      environment.lifecycle().manage(new io.dropwizard.lifecycle.Managed() {
        @Override public void start() throws Exception { manager.start(); }
        @Override public void stop() throws Exception { manager.close(); }
      });
    }
    environment.jersey().register(new TerminologyReportResource(cedarConfig, monitor, manager));
    environment.jersey().register(new SearchResource(cedarConfig));
    environment.jersey().register(new VersionAwareSearchResource(cedarConfig, environment.metrics()));
    environment.jersey().register(new VersionedPropertyResource());
    environment.jersey().register(new ResourceDescriptionResource());
    environment.jersey().register(new org.metadatacenter.cedar.terminology.resources.ResourceIconResource());
    environment.jersey().register(new IntegratedSearchResource(cedarConfig));
    environment.jersey().register(new TermVerificationResource(cedarConfig));
    environment.jersey().register(new ValueConstraintEvaluationResource());
    environment.jersey().register(new IntegratedRetrieveResource(cedarConfig));
    environment.jersey().register(new ClassResource(cedarConfig));
    environment.jersey().register(new org.metadatacenter.cedar.terminology.resources.CurrentVersionResource(cedarConfig));
    environment.jersey().register(new OntologyResource(cedarConfig));
    environment.jersey().register(new RelationResource(cedarConfig));
    AsyncPickerTelemetryWriter writer = pickerTelemetryWriter;
    if (writer != null) {
      environment.lifecycle().manage(new io.dropwizard.lifecycle.Managed() {
        @Override
        public void start() {}

        @Override
        public void stop() throws Exception {
          writer.close();
        }
      });
    }
    environment.jersey().register(new PropertyResource(cedarConfig));

    // Register logging filter
    environment.jersey().register(new LogResponseFilter());

  }

}
