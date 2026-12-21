# Determinism Fixtures

`ExtractionDeterminismTest` extracts each of these releases twice and checks the expected version IDs.
Each file is an unmodified, gzip-compressed copy of a real release, kept small so the test runs
offline in a few seconds.

| File | Release | Syntax | Licence |
| --- | --- | --- | --- |
| `fb-dv.obo.gz` | FlyBase Development (FB-DV), 2025-10-16 | OBO | CC BY 4.0 |
| `iao.owl.gz` | Information Artifact Ontology (IAO), 2026-03-30 | OWL, RDF/XML | CC BY 4.0 |
| `iaml-mop.ttl.gz` | IAML Medium of Performance (IAML-MOP) | SKOS, Turtle | CC BY 4.0 |
| `doremus-keys.rdf.gz` | DOREMUS Keys (DOREMUS-KEYS) | SKOS, RDF/XML | CC BY 4.0 |
| `lc-media.nt.gz` | Library of Congress Media Types (LC-MEDIA) | MADS, N-Triples | Public domain |
| `fhir-r4-v3-RoleClass.json.gz` | HL7 FHIR R4 4.0.1, `CodeSystem-v3-RoleClass.json` | FHIR JSON | CC0 1.0 |

The ontologies were downloaded from BioPortal and the CodeSystem from the `hl7.fhir.r4.core` 4.0.1
package. A replaced file extracts to a different version id, and the test fails until the expected
id is updated with it.

The additional derived fixture `fb-dv-v4.sqlite.gz` is the archived CEDAR projection
of the bundled FlyBase Development release (CC BY 4.0). It was made with OWLAPI
4.5.16 at terminology revision `b6233087f110841c686f6910b5544fc3f835d4b1` via
the same IngestJob.extract call as the test, into an empty on-disk SnapshotStore.
Keep this projection fixed. It verifies both historical IDs independently of
the current parser. OWLAPI 5.5.1 removes the synthetic owl_versionInfo property
and adds a label on oboInOwl:id. Its projection has separate expected IDs.
