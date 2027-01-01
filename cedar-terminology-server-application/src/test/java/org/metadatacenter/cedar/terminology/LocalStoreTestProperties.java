package org.metadatacenter.cedar.terminology;

import org.metadatacenter.cedar.terminology.resources.VersionAwareSearchResource;

import java.util.List;

/**
 * The system properties through which a test points the application at a local store.
 *
 * <p>The application reads them once, at startup, and surefire runs every class in one JVM. A class
 * that sets them and leaves them set therefore decides how every later class boots: after the
 * equivalence harness, every suite ran in its strict local-only mode, and production's fallback
 * routing was never started. Each class that sets them clears them all when it finishes.
 */
public final class LocalStoreTestProperties {

  private static final List<String> NAMES = List.of(
      TerminologyServerApplication.PROP_CATALOG_PATH,
      TerminologyServerApplication.PROP_LOCAL_ONTOLOGIES,
      TerminologyServerApplication.PROP_LOCAL_ROOTS_ONTOLOGIES,
      TerminologyServerApplication.PROP_LOCAL_ONLY,
      TerminologyServerApplication.PROP_SEARCH_INDEX_PATH,
      TerminologyServerApplication.PROP_RANKING_ENABLED,
      TerminologyServerApplication.PROP_RANKING_DEF_BEFORE_PRIOR,
      TerminologyServerApplication.PROP_RANKING_DEF_BONUS,
      TerminologyServerApplication.PROP_RANKING_BRANCH_DEF_BONUS,
      TerminologyServerApplication.PROP_RANKING_BRANCH_BREADTH_BONUS,
      VersionAwareSearchResource.PROP_SEARCH_LIMIT_MILLIS,
      TerminologyServerApplication.PROP_TELEMETRY_ENABLED,
      TerminologyServerApplication.PROP_TELEMETRY_PATH);

  private LocalStoreTestProperties() {
  }

  public static void clear() {
    NAMES.forEach(System::clearProperty);
  }
}
