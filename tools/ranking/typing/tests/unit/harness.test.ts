import { collectCases } from '../../src/run-gate.ts';
import type { JSONReportSuite } from '@playwright/test/reporter';
import { verifyAssets } from '../../src/verify-assets.ts';
import type { BuildManifest } from '../../src/build-variants.ts';
import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, it } from 'node:test';
import { VARIANTS_DIR, resolveCevcdCheckout } from '../../src/config.ts';
import { createRng, rotatedOrder } from '../../src/prng.ts';
import { percentile, summarizeTrials, type TrialRecord } from '../../src/stats.ts';
import {
  CL_LATEST_VERSION,
  CL_PINNED_VERSION,
  OBO_BASE,
  exactIris,
  executeSyntheticHierarchy,
  executeSyntheticIntegratedSearch,
  executeSyntheticPropertySearch,
  executeSyntheticSearch,
} from '../../src/synthetic-corpus.ts';
import { computeSimulatedDelay } from '../../src/synthetic-router.ts';
import {
  VARIANT_SPECS,
  computeLineDiff,
  getVariantSpec,
} from '../../src/variants.ts';

/**
 * Mirrors the term picker's response-validation.ts rules so synthetic answers are guaranteed to be
 * accepted by the real compiled component at the transport boundary.
 */
function assertValidCetpSearchEnvelope(payload: unknown): void {
  assert.equal(typeof payload, 'object');
  assert.ok(payload !== null && !Array.isArray(payload));
  const env = payload as Record<string, unknown>;
  assert.equal(typeof env['query'], 'string');
  assert.ok(Array.isArray(env['sources']));
  assert.equal(typeof env['results'], 'object');
  assert.ok(env['results'] !== null);

  for (const s of env['sources'] as Record<string, unknown>[]) {
    assert.equal(typeof s['sourceSystem'], 'string');
    assert.equal(typeof s['sourceAcronym'], 'string');
    assert.ok(['local', 'proxied', 'unavailable'].includes(String(s['served'])));
    assert.equal(typeof s['pinnable'], 'boolean');
    if (s['version'] !== undefined) {
      const v = s['version'] as Record<string, unknown>;
      assert.equal(typeof v['id'], 'string');
      assert.match(String(v['id']), /^[0-9a-f]{64}$/);
    }
  }

  const results = env['results'] as Record<string, Record<string, unknown>>;
  for (const [kind, block] of Object.entries(results)) {
    assert.ok(['class', 'branch', 'ontology', 'valueSet', 'property'].includes(kind));
    assert.ok(Number.isSafeInteger(block['totalCount']) && (block['totalCount'] as number) >= 0);
    assert.equal(typeof block['countCapped'], 'boolean');
    assert.ok(Array.isArray(block['collection']));
    assert.equal(typeof block['currentOffset'], 'number');
    const req = block['request'] as Record<string, unknown>;
    assert.ok(Number.isSafeInteger(req['limit']) && (req['limit'] as number) >= 1);
    assert.ok(Number.isSafeInteger(req['offset']) && (req['offset'] as number) >= 0);

    for (const hit of block['collection'] as Record<string, unknown>[]) {
      assert.equal(hit['type'], kind);
      assert.equal(typeof hit['sourceSystem'], 'string');
      assert.equal(typeof hit['sourceAcronym'], 'string');
      if (kind === 'class') {
        assert.match(String(hit['termIri']), /^https?:\/\//);
        assert.equal(typeof hit['termLabel'], 'string');
      } else if (kind === 'branch') {
        assert.match(String(hit['termBaseIri']), /^https?:\/\//);
        assert.equal(typeof hit['termBaseLabel'], 'string');
        assert.ok((hit['descendantCount'] as number) > 0, 'Leaves must never be returned as branches');
      }
    }
  }
}

describe('exact identifier rules (TermIdentifiers.java parity)', () => {
  it('expands numeric OBO spellings and preserves full scheme IRIs literally', () => {
    assert.deepEqual(exactIris('CL:0000066'), ['CL:0000066', `${OBO_BASE}CL_0000066`]);
    assert.deepEqual(exactIris('CL_0000066'), ['CL_0000066', `${OBO_BASE}CL_0000066`]);
    assert.deepEqual(exactIris(`${OBO_BASE}CL_0000084`), [`${OBO_BASE}CL_0000084`]);
    assert.deepEqual(exactIris('GO_0005634'), ['GO_0005634', `${OBO_BASE}GO_0005634`]);
  });

  it('does not falsely match partial prefixes, bare words, or suffix-only numbers', () => {
    assert.deepEqual(exactIris('epithelial cell'), []);
    assert.deepEqual(exactIris('0000066'), []);
    assert.deepEqual(exactIris('CL:'), []);
  });

  it('places exact identifier matches first, deduplicated, and rejects partial CL:00000 as identifier', () => {
    const exactRes = executeSyntheticSearch({
      query: 'CL:0000066',
      types: ['class', 'branch', 'ontology', 'valueSet'],
      sources: [{ sourceSystem: 'bioportal', sourceAcronym: 'CL' }],
      limit: 25,
    });
    assert.equal(exactRes.status, 200);
    assertValidCetpSearchEnvelope(exactRes.json);
    const body = exactRes.json as {
      sources: { sourceAcronym: string; version: { id: string } }[];
      results: { class: { collection: { termIri: string; matchType: string; termLabel: string }[] } };
    };
    assert.equal(body.sources[0]?.version.id, CL_LATEST_VERSION);
    assert.equal(body.results.class.collection.length, 1);
    assert.equal(body.results.class.collection[0]?.termIri, `${OBO_BASE}CL_0000066`);
    assert.equal(body.results.class.collection[0]?.matchType, 'identifier');
    assert.equal(body.results.class.collection[0]?.termLabel, 'epithelial cell');

    const partialRes = executeSyntheticSearch({
      query: 'CL:00000',
      types: ['class', 'branch'],
      sources: [{ sourceSystem: 'bioportal', sourceAcronym: 'CL' }],
      limit: 25,
    });
    assert.equal(partialRes.status, 200);
    assertValidCetpSearchEnvelope(partialRes.json);
    const partialBody = partialRes.json as { results: { class: { collection: unknown[] } } };
    assert.equal(partialBody.results.class.collection.length, 0);
  });
});

describe('schema-faithful synthetic corpus', () => {
  it('serves cell, cellu, cellular, epithelial cell, and multi-page pagination cleanly', () => {
    for (const q of ['cell', 'cellu', 'cellular', 'epithelial cell', 'CL:0000066', 'epitheliocyte']) {
      const res = executeSyntheticSearch({
        query: q,
        types: ['class', 'branch', 'ontology', 'valueSet'],
        limit: 25,
        offset: 0,
      });
      assert.equal(res.status, 200, `Expected 200 for "${q}"`);
      assertValidCetpSearchEnvelope(res.json);
    }

    // "cellular" spans > 25 distinct labels -> page 1 has 25 labels, page 2 has the remainder
    const p1 = executeSyntheticSearch({ query: 'cellular', types: ['class'], limit: 25, offset: 0 });
    const p2 = executeSyntheticSearch({ query: 'cellular', types: ['class'], limit: 25, offset: 25 });
    assertValidCetpSearchEnvelope(p1.json);
    assertValidCetpSearchEnvelope(p2.json);
    const c1 = (p1.json as { results: { class: { collection: { termLabel: string }[]; distinctLabelCount: number } } })
      .results.class;
    const c2 = (p2.json as { results: { class: { collection: { termLabel: string }[] } } }).results.class;
    assert.ok(c1.distinctLabelCount > 25, 'cellular should have > 25 distinct labels for pagination tests');
    assert.equal(new Set(c1.collection.map((h) => h.termLabel.toLowerCase())).size, 25);
    assert.ok(c2.collection.length > 0 && c2.collection.length < 25);

    // Broad corpus-wide "cell" reports capped 10000+ badge
    const cellCorpus = executeSyntheticSearch({ query: 'cell', types: ['class', 'branch'], limit: 25, offset: 0 });
    const cellCls = (cellCorpus.json as { results: { class: { distinctLabelCount: number; distinctLabelCountCapped: boolean } } }).results.class;
    assert.equal(cellCls.distinctLabelCount, 10000);
    assert.equal(cellCls.distinctLabelCountCapped, true);
  });

  it('honors pinned releases, unavailable releases, hierarchy, properties, and integrated search', () => {
    const pinnedRes = executeSyntheticSearch({
      query: 'epithelial cell',
      types: ['class', 'branch'],
      sources: [{ sourceSystem: 'bioportal', sourceAcronym: 'CL', version: { id: CL_PINNED_VERSION } }],
      limit: 25,
    });
    assert.equal(pinnedRes.status, 200);
    assertValidCetpSearchEnvelope(pinnedRes.json);
    const pinnedBody = pinnedRes.json as {
      sources: { version: { id: string } }[];
      results: { branch: { collection: { descendantCount: number }[] } };
    };
    assert.equal(pinnedBody.sources[0]?.version.id, CL_PINNED_VERSION);
    assert.equal(pinnedBody.results.branch.collection[0]?.descendantCount, 410);

    // Unavailable version never falls back to latest
    const missingPin = executeSyntheticSearch({
      query: 'epithelial cell',
      types: ['class'],
      sources: [{ sourceSystem: 'bioportal', sourceAcronym: 'CL', version: { id: 'deadbeef'.repeat(8) } }],
      limit: 25,
    });
    assert.equal(missingPin.status, 200);
    assertValidCetpSearchEnvelope(missingPin.json);
    const missingSource = (missingPin.json as { sources: { served: string; reason: string }[] }).sources[0];
    assert.equal(missingSource?.served, 'unavailable');
    assert.equal(missingSource?.reason, 'versionNotHeld');

    // Latest-only term exists in latest hierarchy, 404 in historical pin
    const hLatest = executeSyntheticHierarchy(
      new URLSearchParams({ source_acronym: 'CL', term_iri: `${OBO_BASE}CL_0009999`, version_id: CL_LATEST_VERSION }),
    );
    assert.equal(hLatest.status, 200);
    const hPinned = executeSyntheticHierarchy(
      new URLSearchParams({ source_acronym: 'CL', term_iri: `${OBO_BASE}CL_0009999`, version_id: CL_PINNED_VERSION }),
    );
    assert.equal(hPinned.status, 404);

    // Property search & integrated search shapes
    const propRes = executeSyntheticPropertySearch({ query: 'cellular', limit: 25, offset: 0 });
    assert.equal(propRes.status, 200);
    assert.equal((propRes.json as { totalCount: number }).totalCount, 1);

    const intRes = executeSyntheticIntegratedSearch({
      inputText: 'epithelial cell',
      limit: 25,
      offset: 0,
      valueConstraints: { ontologies: [{ acronym: 'CL', version: { id: CL_PINNED_VERSION } }] },
    });
    assert.equal(intRes.status, 200);
    assert.ok((intRes.json as { collection: unknown[] }).collection.length >= 1);
  });
});

describe('variant diff validator and build manifest integrity', () => {
  it('validates all 5 controlled variants against read-only CEVCD component source', () => {
    const cevcd = resolveCevcdCheckout();
    const original = readFileSync(join(cevcd, 'src/app/cedar-embeddable-term-picker.ts'), 'utf8');
    for (const spec of VARIANT_SPECS) {
      const patched = spec.apply(original);
      const diff = computeLineDiff(original, patched);
      assert.doesNotThrow(() => spec.validateDiff(diff), `Variant ${spec.id} failed self-validation`);
    }
  });

  it('rejects unintended modifications when validating constant debounce variants', () => {
    const spec150 = getVariantSpec('debounce-150ms');
    const badDiff = computeLineDiff(
      'const DEBOUNCE_MS = 250;\nconst PAGE_SIZE = 25;',
      'const DEBOUNCE_MS = 150;\nconst PAGE_SIZE = 10;',
    );
    assert.throws(() => spec150.validateDiff(badDiff), /diff invariant violated/);
  });

  it('records verified isolated builds in variants/manifest.json', () => {
    const manifestPath = join(VARIANTS_DIR, 'manifest.json');
    assert.ok(existsSync(manifestPath), 'Expected variants/manifest.json to exist');
    const manifest = JSON.parse(readFileSync(manifestPath, 'utf8')) as {
      variants: Record<string, { mainJsSha256: string; matchesCheckoutDistMainJs?: boolean }>;
    };
    // A prebuilt checkout dist is optional and may be from a different source tree.
    const verified = JSON.parse(readFileSync(manifestPath, 'utf8')) as BuildManifest;
    verifyAssets(verified, VARIANT_SPECS.map(s => s.id), VARIANTS_DIR);
    const control = verified.variants['baseline-250ms']!;
    verified.variants[control.id] = { ...control, mainJsSha256: 'bad-digest' };
    assert.throws(() => verifyAssets(verified, [control.id], VARIANTS_DIR), /Asset mismatch/);
    const hashes = new Set(Object.values(manifest.variants).map((v) => v.mainJsSha256));
    assert.equal(hashes.size, 5, 'Every variant should compile to a distinct main.js hash');
  });
});

describe('seeded PRNG, delay model, and statistics denominator invariants', () => {
  it('produces identical sequences and balanced rotations for a fixed seed', () => {
    const a = createRng('cedar-typing-seed-42');
    const b = createRng('cedar-typing-seed-42');
    const seqA = Array.from({ length: 10 }, () => a.next());
    const seqB = Array.from({ length: 10 }, () => b.next());
    assert.deepEqual(seqA, seqB);

    const items = ['A', 'B', 'C', 'D'];
    const seenFirst = new Set<string>();
    for (let cycle = 0; cycle < 4; cycle++) {
      const order = rotatedOrder(items, cycle);
      seenFirst.add(order[0]!);
    }
    assert.equal(seenFirst.size, 4);
  });

  it('keeps failures and timeouts in rate denominators and computes accurate p50/p95', () => {
    assert.equal(percentile([10, 20, 30, 40, 50, 60, 70, 80, 90, 100], 0.5), 50);
    assert.equal(percentile([10, 20, 30, 40, 50, 60, 70, 80, 90, 100], 0.95), 100);

    const makeTrial = (overrides: Partial<TrialRecord>): TrialRecord => ({
      trialId: 1,
      cycle: 0,
      engine: 'chromium',
      variant: 'baseline-250ms',
      delayProfile: 'fast-local',
      scenarioId: 's1',
      query: 'cell',
      scope: 'all',
      kind: 'class',
      status: 'ok',
      editsCount: 4,
      requestsTotal: 1,
      requestsPerEdit: 0.25,
      requestsPerFinishedQuery: 1,
      cancellations: 0,
      maxInFlightOverlap: 1,
      hadInFlightOverlap: false,
      maxServerInFlightOverlap: 1,
      hadServerInFlightOverlap: false,
      obsoleteResponses: 0,
      staleViolations: 0,
      inputToDispatchMs: 250,
      simulatedServiceMs: 50,
      simulatedNetworkMs: 4,
      observedFetchAndDecodeMs: 60,
      firstUsefulMs: 200,
      fullPageMs: 320,
      browserOverheadFirstMs: 146,
      browserOverheadFullMs: 266,
      browserOverheadExDebounceFirstMs: 16,
      clientFetchOverheadMs: 6,
      renderToFirstMs: 10,
      renderToFullMs: 12,
      totalSimulatedServiceWorkMs: 50,
      ...overrides,
    });

    const summary = summarizeTrials([
      makeTrial({ trialId: 1, firstUsefulMs: 180, fullPageMs: 220 }),
      makeTrial({ trialId: 2, firstUsefulMs: 240, fullPageMs: 480 }),
      makeTrial({ trialId: 3, status: 'timeout', firstUsefulMs: null, fullPageMs: null }),
      makeTrial({ trialId: 4, status: 'failed', error: 'stale', staleViolations: 1, firstUsefulMs: 120, fullPageMs: 150 }),
    ]);

    // 2 ok trials <=250ms out of 4 total attempts (timeout & failed remain in denominator!)
    assert.equal(summary.sampleSize, 4);
    assert.equal(summary.okCount, 2);
    assert.equal(summary.timeoutCount, 1);
    assert.equal(summary.failedCount, 1);
    assert.equal(summary.within250msFirstRate, 0.5);
    assert.equal(summary.within500msFullRate, 0.5);
    assert.equal(summary.firstUsefulMs.count, 2);
  });

  it('distinguishes simulated service and network latencies across profiles', () => {
    const z = computeSimulatedDelay('zero', '/search', { query: 'cell' });
    assert.deepEqual(z, { serviceMs: 0, networkMs: 0 });
    const shortCorpus = computeSimulatedDelay('realistic-corpus', '/search', { query: 'cel' });
    const exactId = computeSimulatedDelay('realistic-corpus', '/search', {
      query: 'CL:0000066',
      sources: [{ sourceAcronym: 'CL' }],
    });
    assert.ok(shortCorpus.serviceMs > exactId.serviceMs * 5);
    assert.equal(shortCorpus.networkMs, 18);
  });
});


it('reports tests at file level and inside arbitrarily nested suites', () => {
  const spec = (title: string) => ({ title, tests: [{ projectName: 'webkit', results: [{ status: 'passed' }] }] });
  const suites = [{ specs: [spec('file')], suites: [{ suites: [{ specs: [spec('nested')] }] }] }];
  assert.deepEqual(collectCases(suites as JSONReportSuite[]).map(c => c.title), ['file', 'nested']);
});
