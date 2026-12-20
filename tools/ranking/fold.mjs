// Bundle with the picker's esbuild so the same searchKey and model policy run offline.
import {searchKey} from '../../../cedar-embeddable-value-constraint-designer/src/app/search/text-match.ts';
import {createInterface} from 'node:readline';

for await (const line of createInterface({input: process.stdin})) {
  const {request, ms, response} = JSON.parse(line);
  const versions = new Map(response.sources.map(s => [s.sourceAcronym, s.version?.id]));
  const results = {};
  for (const [kind, block] of Object.entries(response.results)) {
    // Match classGroups and branchGroups. Preserve repeated hits and insertion order.
    const folds = new Map();
    for (const hit of block.collection) {
      const source = hit.sourceAcronym;
      const label = hit.termLabel ?? hit.termBaseLabel ?? source;
      const key = kind === 'ontology' ? source : searchKey(label);
      if (!folds.has(key)) folds.set(key, []);
      const group = folds.get(key);
      group.push({source, label, version: versions.get(source), iri: hit.termIri ?? hit.termBaseIri,
        path: hit.path?.map(p => p.termIri), descendants: hit.descendantCount, match: hit.matchType,
        matches: hit.matchCount, row: group.length + 1});
    }
    results[kind] = [...folds].map(([key, hits], i) => ({
      key, position: i + 1, sources: [...new Set(hits.map(h => h.source))], hits
    }));
  }
  console.log(JSON.stringify({request, ms, results}));
}
