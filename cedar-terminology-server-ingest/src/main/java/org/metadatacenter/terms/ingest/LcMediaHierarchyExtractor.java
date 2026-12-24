package org.metadatacenter.terms.ingest;

import java.sql.SQLException;
import java.util.Set;
import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLOntology;

/** LC-MEDIA moved from SKOS to MADS without changing BioPortal's format declaration. */
final class LcMediaHierarchyExtractor extends RelationHierarchyExtractor {
  static final String MADS = "http://www.loc.gov/mads/rdf/v1#";
  static final IRI SCHEME = IRI.create("http://id.loc.gov/vocabulary/mediaTypes");

  /** MADS names every authority with mads:authoritativeLabel, so no fallback label predicate is set. */
  LcMediaHierarchyExtractor() {
    super(new HierarchyConfig(Set.of(IRI.create(MADS + "hasBroaderAuthority")),
        Set.of(IRI.create(MADS + "hasNarrowerAuthority")), IRI.create(MADS + "authoritativeLabel"),
        "subsumption", false, SCHEME));
  }

  @Override
  Result extract(OWLOntology ontology, SourceOrder order, SnapshotStore store,
                 NotationProperties properties) throws SQLException {
    // Preserve extraction of earlier SKOS releases. Existing pinned snapshots are never rewritten.
    return madsMembers(ontology, SCHEME).isEmpty()
        ? new SkosHierarchyExtractor().extract(ontology, order, store, properties)
        : super.extract(ontology, order, store, properties);
  }
}
