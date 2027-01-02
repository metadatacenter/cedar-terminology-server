# cedar-terminology-server

[![CI](https://github.com/metadatacenter/cedar-terminology-server/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/metadatacenter/cedar-terminology-server/actions/workflows/ci.yml)

CEDAR's terminology service. It exposes the BioPortal-compatible endpoints used by CEDAR clients and
the version-aware search and hierarchy API backed by the local terminology store.

`POST /bioportal/validate-term` accepts `{ "termIri": "...", "valueConstraints": { ... } }` with the
field's complete `_valueConstraints`. It verifies exact identifiers against ontology, branch,
and class constraints, including release pins and exclusion/move actions. Branch depth
zero means unlimited depth. Label search is never used as
membership evidence. An unavailable source, release or incomplete lookup produces `unavailable`;
an unconstrained field produces `notChecked`. The other statuses are `passed` and `failed`.
Responses also carry `code`, `message` and the unchanged `iri`; malformed requests return 400.
These are semantic facts: callers decide whether a finding blocks a template or is instance quality.

The same route also accepts `{ "system": "...", "code": "...", "version": "...", "valueConstraints": { ... } }`,
where `version` is optional. The code is resolved through the code system registry in a locally held release, and
the term it names is checked as a `termIri` would be and reported as `iri`. A code the release does not hold fails
with `controlledTermCodeNotFound` and no `iri`. A code system the server does not know, hold or serve is
`unavailable`. A request that sends `termIri` together with `system` or `code`, or only one of `system` and `code`,
returns 400.

`POST /bioportal/integrated-search` and `POST /bioportal/integrated-retrieve` answer with the terms that may fill
a controlled-term field. Each result identifies where it came from, so that an editor can record the source beside
the value it fills. `sourceSystem` identifies the system the vocabulary is addressed in, such as `bioportal`, and
`sourceIri` the vocabulary's canonical IRI where the catalog records one. A result read from a local snapshot also
carries `version`, the release of that snapshot: its content hash as `id`, its release date as `effectiveDate` and
the version its source declares as `declaredVersion`, the last two only when known. A result proxied from BioPortal
carries no `version`, since BioPortal identifies no release. `notation` is `null` when the term has none. The three
keys follow every older key and appear only when known.

`POST /value-constraints/expand` lists the terms a field's value constraints admit, one page at a time, with each
term's code, code system and release. `POST /value-constraints/diff` compares the terms two value constraints admit
and reports the terms added, removed or newly obsolete and the terms whose label, path or metadata changed. Both
read local snapshots alone and never ask BioPortal. A source that is not served locally makes the answer
`unavailable` rather than partial. The OpenAPI document describes their parameters and limits.

The reactor has five modules:

- `cedar-terminology-server-common` — shared terminology records and utilities
- `cedar-terminology-server-store` — versioned SQLite catalog and search index
- `cedar-terminology-server-core` — BioPortal and local-store service logic
- `cedar-terminology-server-ingest` — catalog ingestion, validation, and maintenance tools
- `cedar-terminology-server-application` — the deployable Dropwizard service

## Development

Requires Java 21. From a configured CEDAR workspace, build and run the stack with `cedarcli`
(`cedarcli build java`, `cedarcli native start all`), or run this repository's tests directly with
`./mvnw verify`.

The service configuration is
`cedar-terminology-server-application/src/main/resources/config.yml`; the committed OpenAPI files are
under that module's `src/main/resources/assets/swagger-api/` directory.

Setup, build, test, dependency, and runtime instructions are maintained in the
[CEDAR backend runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/BACKEND-RUNBOOK.md).
Local terminology-store ingestion, ranking signal refresh, shadow telemetry, and version-aware serving are documented in the
[terminology runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/TERMINOLOGY-RUNBOOK.md).

## Questions

If you have questions about this repository, please subscribe to the [CEDAR Developer Support
mailing list](https://mailman.stanford.edu/mailman/listinfo/cedar-developers).
After subscribing, send messages to cedar-developers at lists.stanford.edu.
