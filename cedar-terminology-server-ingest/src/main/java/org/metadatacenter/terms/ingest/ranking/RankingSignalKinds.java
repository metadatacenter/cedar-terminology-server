package org.metadatacenter.terms.ingest.ranking;

/** Stable identifiers for ranking signals, authorities, and base-prefix provenance. */
public final class RankingSignalKinds {

  public static final String AUTHORITY_BIOPORTAL = "bioportal";
  public static final String AUTHORITY_OBOFOUNDRY = "obofoundry";
  public static final String AUTHORITY_LOCAL = "local";
  public static final String AUTHORITY_CEDAR = "cedar";

  public static final String PREFIX_SOURCE_OBO_DASHBOARD = "obo_dashboard";
  public static final String PREFIX_SOURCE_RAW_NAMESPACE = "raw_namespace";

  public static final String PORTAL_VISITS_MONTHLY = "portal_visits_monthly";
  public static final String PORTAL_STATUS_SUBMISSION = "portal_status_submission";
  public static final String PORTAL_RETIRED = "portal_retired";

  public static final String OBO_ACTIVE = "obo_active";
  public static final String OBO_DASHBOARD_SCORE = "obo_dashboard_score";
  public static final String OBO_IMPACT_SCORE = "obo_impact_score";
  public static final String OBO_IMPORTER_COUNT = "obo_importer_count";
  public static final String OBO_EXTERNAL_USES = "obo_external_uses";
  public static final String OBO_ENTITY_REUSE_PCT = "obo_entity_reuse_pct";

  public static final String SNAPSHOT_CLASS_COUNT = "snapshot_class_count";
  public static final String SNAPSHOT_NON_OBSOLETE_COUNT = "snapshot_non_obsolete_count";
  public static final String SNAPSHOT_NATIVE_COUNT = "snapshot_native_count";
  public static final String SNAPSHOT_NATIVE_DEF_COUNT = "snapshot_native_def_count";
  public static final String SNAPSHOT_TOTAL_DEF_COUNT = "snapshot_total_def_count";
  public static final String SNAPSHOT_CROSS_ONTOLOGY_IMPORTERS = "snapshot_cross_ontology_importers";

  public static final String CEDAR_TEMPLATE_COUNT = "cedar_template_count";
  public static final String CEDAR_AUTHOR_COUNT = "cedar_author_count";
  public static final String CEDAR_PICK_COUNT = "cedar_pick_count";

  private RankingSignalKinds() {}
}
