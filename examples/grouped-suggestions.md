# Opt-in Grouped Search Suggestions (`POST /search/suggestions`)

The grouped search suggestions component provides an opt-in, bounded fast path for precomputed
first-page `class` and `branch` label groups at 10 or 25 groups.

It is **disabled by default**. Existing `POST /search`, `POST /bioportal/integrated-search`,
`GET /search/hierarchy`, `POST /search/selections`, counts, and pagination keep their exact
behavior whether or not this capability is configured.

## 1. Build an Immutable Generation Offline

Prepare a finite, reviewed UTF-8 text file with one literal query per line (no query-log
harvesting, user-specific inputs, or automatic schedules). Run the offline builder against a
quiescent local catalog and search index, writing to a **dedicated output directory** separate
from the catalog, search index, snapshots, and query file:

```bash
java -jar cedar-terminology-server-application/target/cedar-terminology-server-application-3.0.8-SNAPSHOT.jar \
  build-suggestions \
  --catalog /path/to/store/catalog.sqlite \
  --index /path/to/store/search-index.sqlite \
  --local-ontologies CL,DOID,GO \
  --queries /path/to/reviewed-queries.txt \
  --output /path/to/suggestions-store
```

Or invoke `org.metadatacenter.terms.completion.GroupedSuggestionsBuilderCommand` directly on the
core/store classpath. The builder opens `catalog.sqlite`, `search-index.sqlite`, and snapshots
strictly read-only, rejects unsafe input/output path overlaps, bounds inputs/groups/storage/work,
marks any oversized group `UNSUPPORTED` without truncating, validates the staged SQLite artifact
and SHA-256 manifest, and atomically publishes `<output>/CURRENT` while preserving prior
generations under `<output>/generations/`.

If your serving JVM overrides ranking flags (`terminologyStore.rankingEnabled`,
`terminologyStore.rankingDefinitionBeforePrior`, `terminologyStore.rankingDefinitionBonus`,
`terminologyStore.rankingBranchDefinitionBonus`, `terminologyStore.rankingBranchBreadthBonus`),
pass the matching `--ranking-*` flags to the builder so the bound serving context matches.

## 2. Enable Opt-In Serving Locally

Register `POST /search/suggestions` explicitly via local JVM properties on startup (no global
configuration repo changes):

```bash
java \
  -DterminologyStore.catalogPath=/path/to/store/catalog.sqlite \
  -DterminologyStore.searchIndexPath=/path/to/store/search-index.sqlite \
  -DterminologyStore.localOntologies=CL,DOID,GO \
  -DterminologyStore.suggestionsEnabled=true \
  -DterminologyStore.suggestionsDir=/path/to/suggestions-store \
  -jar cedar-terminology-server-application/target/cedar-terminology-server-application-3.0.8-SNAPSHOT.jar \
  server config.yml
```

Without both `terminologyStore.suggestionsEnabled=true` and a non-blank
`terminologyStore.suggestionsDir`, `POST /search/suggestions` is not registered and returns `404`.

## 3. Request, Hit, and Fallback Examples

`POST /search/suggestions` requires CEDAR authentication (`Authorization: apiKey <key>` or
`Bearer <token>`) and sets `Cache-Control: no-store` on responses.

### Supported Hit (`200 OK`)

```bash
curl -i -X POST http://127.0.0.1:9004/search/suggestions \
  -H 'Authorization: apiKey <your-api-key>' \
  -H 'Content-Type: application/json' \
  -d '{"query":"cell","types":["class","branch"],"limit":10}'
```

Response (`200 OK`, `Cache-Control: no-store`):

```json
{
  "provisional": true,
  "mode": "provisionalGroupedSuggestions",
  "generationId": "gen-...",
  "query": "cell",
  "limit": 10,
  "classes": [
    {
      "labelKey": "cell",
      "members": [
        {
          "type": "class",
          "sourceSystem": "bioportal",
          "sourceAcronym": "CL",
          "authority": "obofoundry",
          "versionId": "<content-hash>",
          "effectiveDate": "2026-05-01",
          "declaredVersion": "2026-05-01",
          "termIri": "http://purl.obolibrary.org/obo/CL_0000000",
          "termLabel": "cell",
          "matchType": "termLabel",
          "obsolete": false,
          "hasChildren": true,
          "descendantCount": 3
        }
      ]
    }
  ],
  "branches": [ ... ]
}
```

### Miss and Fallback to `POST /search` (`204 No Content`)

Any valid request outside the bounded envelope (scoped `sources`, pinned versions, `lang`,
`includeVersions: true`, `ontologyOrder`, `offset > 0`, `limit` other than `10` or `25`, or
`types` other than `["class","branch"]`), any unmaterialized or oversized query, or any
absent/stale/invalidated generation returns `204 No Content` with an empty body:

```bash
# Scoped request -> 204 No Content (never widens scope)
curl -i -X POST http://127.0.0.1:9004/search/suggestions \
  -H 'Authorization: apiKey <your-api-key>' \
  -H 'Content-Type: application/json' \
  -d '{"query":"cell","types":["class","branch"],"sources":[{"sourceAcronym":"CL"}],"limit":10}'
```

On `204 No Content` (or `404` when the feature gate is off), clients fall back to `POST /search`:

```bash
curl -X POST http://127.0.0.1:9004/search \
  -H 'Content-Type: application/json' \
  -d '{"query":"cell","types":["class","branch"],"sources":[{"sourceAcronym":"CL"}],"limit":10}'
```

### Malformed Input (`400`) and Access Denial (`401`)

- Missing or invalid credentials return `401 Unauthorized` (`CedarError`).
- Malformed JSON, unknown fields (top-level or nested), duplicate keys, wrong scalar types,
  invalid types, or out-of-range `limit`/`offset` return `400 Bad Request` (`CedarError`,
  `errorKey: "invalidInput"`).

## 4. Rotation and Recovery

After updating `catalog.sqlite` or `search-index.sqlite`, the active generation is immediately
invalidated (`204 No Content`) on the next check. Rebuild into the same `--output` directory; the
reader verifies the new generation's SHA-256 digest, SQLite integrity, payload digest, and live
serving context on a background thread and atomically swaps active serving while closing prior
connections.

Build on the serving host against the actual local files. A copy or replacement of a catalog,
index or snapshot requires a new generation, even when it preserves timestamps. Reopen the
server's store after replacing databases so existing SQLite connections see the new files.
Each hit checks metadata for all served snapshots. Measure the cost with the intended allowlist
before enabling. Use a dedicated local directory with stable file identities, restrict write
access to the builder and keep the reviewed query list within 64 MiB. Old generations remain
available to readers during rotation. Prune them only after readers have drained.
