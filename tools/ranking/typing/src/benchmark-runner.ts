import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import type { Browser, Page } from '@playwright/test';
import {
  ALL_ENGINES,
  type BrowserEngine,
  LAB_ROOT,
  RESULTS_DIR,
  VARIANTS_DIR,
  ensureLabDirs,
  firefoxLaunchOptions,
} from './config.ts';
import { verifyAssets } from './verify-assets.ts';
import type { BuildManifest } from './build-variants.ts';
import { IN_PAGE_PROBE_INIT_SCRIPT } from './page-probe.ts';
import { createRng, rotatedOrder } from './prng.ts';
import { setupLocalLinks } from './setup-links.ts';
import { type GroupSummary, type TrialRecord, round1, round3, summarizeTrials } from './stats.ts';
import {
  CL_PINNED_VERSION, CL_LATEST_VERSION, GO_LATEST_VERSION,
  OBO_BASE,
  executeSyntheticSearch,
} from './synthetic-corpus.ts';
import {
  type DelayProfileId,
  type StaticVariantServer,
  attachSyntheticRouter,
  startVariantStaticServer,
} from './synthetic-router.ts';
import type { VariantId } from './variants.ts';

export interface TypingStep {
  readonly text: string;
  readonly pauseAfterMs: number;
  readonly inputType?: 'insertText' | 'insertFromPaste' | 'deleteContentBackward';
}

export interface BenchmarkScenario {
  readonly id: string;
  readonly category: 'steady' | 'burst' | 'variable-pause' | 'paste' | 'deletion' | 'exact-id';
  readonly query: string;
  readonly scope: 'all' | 'source' | 'pinned';
  readonly kind: 'class' | 'branch';
  readonly targetSource: string;
  readonly targetIri: string;
  readonly expectedLabel: string;
  readonly expectExactIdFirst?: boolean;
  readonly pinVersion?: string;
  readonly preSettleQuery?: string;
  readonly steps: readonly TypingStep[];
}

export const BENCHMARK_SCENARIOS: readonly BenchmarkScenario[] = [
  {
    id: 'cell_steady_all',
    category: 'steady',
    query: 'cell',
    scope: 'all',
    kind: 'class',
    targetSource: 'CL',
    targetIri: `${OBO_BASE}CL_0000000`,
    expectedLabel: 'cell',
    steps: [
      { text: 'c', pauseAfterMs: 85 },
      { text: 'ce', pauseAfterMs: 85 },
      { text: 'cel', pauseAfterMs: 85 },
      { text: 'cell', pauseAfterMs: 0 },
    ],
  },
  {
    id: 'cellu_burst_all',
    category: 'burst',
    query: 'cellu',
    scope: 'all',
    kind: 'class',
    targetSource: 'GO',
    targetIri: `${OBO_BASE}GO_0009987`,
    expectedLabel: 'cellular process',
    steps: [
      { text: 'c', pauseAfterMs: 55 },
      { text: 'ce', pauseAfterMs: 55 },
      { text: 'cel', pauseAfterMs: 55 },
      { text: 'cell', pauseAfterMs: 55 },
      { text: 'cellu', pauseAfterMs: 0 },
    ],
  },
  {
    id: 'cellular_varpause_all',
    category: 'variable-pause',
    query: 'cellular',
    scope: 'all',
    kind: 'class',
    targetSource: 'GO',
    targetIri: `${OBO_BASE}GO_0009987`,
    expectedLabel: 'cellular process',
    steps: [
      { text: 'cel', pauseAfterMs: 120 },
      { text: 'cell', pauseAfterMs: 175 },
      { text: 'cellu', pauseAfterMs: 110 },
      { text: 'cellular', pauseAfterMs: 0 },
    ],
  },
  {
    id: 'cellular_delete_to_cell_all',
    category: 'deletion',
    query: 'cell',
    scope: 'all',
    kind: 'class',
    targetSource: 'CL',
    targetIri: `${OBO_BASE}CL_0000000`,
    expectedLabel: 'cell',
    preSettleQuery: 'cellular',
    steps: [
      { text: 'cellula', pauseAfterMs: 65, inputType: 'deleteContentBackward' },
      { text: 'cellul', pauseAfterMs: 65, inputType: 'deleteContentBackward' },
      { text: 'cellu', pauseAfterMs: 105, inputType: 'deleteContentBackward' },
      { text: 'cell', pauseAfterMs: 0, inputType: 'deleteContentBackward' },
    ],
  },
  {
    id: 'epithelial_cell_varpause_all',
    category: 'variable-pause',
    query: 'epithelial cell',
    scope: 'all',
    kind: 'class',
    targetSource: 'CL',
    targetIri: `${OBO_BASE}CL_0000066`,
    expectedLabel: 'epithelial cell',
    steps: [
      { text: 'epi', pauseAfterMs: 85 },
      { text: 'epith', pauseAfterMs: 190 },
      { text: 'epithelial', pauseAfterMs: 125 },
      { text: 'epithelial cell', pauseAfterMs: 0 },
    ],
  },
  {
    id: 'epithelial_cell_varpause_source',
    category: 'variable-pause',
    query: 'epithelial cell',
    scope: 'source',
    kind: 'class',
    targetSource: 'CL',
    targetIri: `${OBO_BASE}CL_0000066`,
    expectedLabel: 'epithelial cell',
    steps: [
      { text: 'epi', pauseAfterMs: 85 },
      { text: 'epith', pauseAfterMs: 190 },
      { text: 'epithelial', pauseAfterMs: 125 },
      { text: 'epithelial cell', pauseAfterMs: 0 },
    ],
  },
  {
    id: 'epithelial_cell_branch_pinned',
    category: 'variable-pause',
    query: 'epithelial cell',
    scope: 'pinned',
    kind: 'branch',
    targetSource: 'CL',
    targetIri: `${OBO_BASE}CL_0000066`,
    expectedLabel: 'epithelial cell',
    pinVersion: CL_PINNED_VERSION,
    steps: [
      { text: 'epi', pauseAfterMs: 85 },
      { text: 'epith', pauseAfterMs: 165 },
      { text: 'epithelial cell', pauseAfterMs: 0 },
    ],
  },
  {
    id: 'epithelial_cell_paste_all',
    category: 'paste',
    query: 'epithelial cell',
    scope: 'all',
    kind: 'class',
    targetSource: 'CL',
    targetIri: `${OBO_BASE}CL_0000066`,
    expectedLabel: 'epithelial cell',
    steps: [{ text: 'epithelial cell', pauseAfterMs: 0, inputType: 'insertFromPaste' }],
  },
  {
    id: 'cl_id_partial_to_complete_source',
    category: 'exact-id',
    query: 'CL:0000066',
    scope: 'source',
    kind: 'class',
    targetSource: 'CL',
    targetIri: `${OBO_BASE}CL_0000066`,
    expectedLabel: 'epithelial cell',
    expectExactIdFirst: true,
    steps: [
      { text: 'CL:', pauseAfterMs: 90 },
      { text: 'CL:0000', pauseAfterMs: 165 },
      { text: 'CL:000006', pauseAfterMs: 105 },
      { text: 'CL:0000066', pauseAfterMs: 0 },
    ],
  },
  {
    id: 'cl_id_paste_source',
    category: 'exact-id',
    query: 'CL:0000066',
    scope: 'source',
    kind: 'class',
    targetSource: 'CL',
    targetIri: `${OBO_BASE}CL_0000066`,
    expectedLabel: 'epithelial cell',
    expectExactIdFirst: true,
    steps: [{ text: 'CL:0000066', pauseAfterMs: 0, inputType: 'insertFromPaste' }],
  },
  {
    id: 'cl_id_paste_pinned',
    category: 'exact-id',
    query: 'CL:0000066',
    scope: 'pinned',
    kind: 'class',
    targetSource: 'CL',
    targetIri: `${OBO_BASE}CL_0000066`,
    expectedLabel: 'epithelial cell',
    expectExactIdFirst: true,
    pinVersion: CL_PINNED_VERSION,
    steps: [{ text: 'CL:0000066', pauseAfterMs: 0, inputType: 'insertFromPaste' }],
  },
  {
    id: 'cl_iri_paste_all',
    category: 'exact-id',
    query: `${OBO_BASE}CL_0000084`,
    scope: 'all',
    kind: 'class',
    targetSource: 'CL',
    targetIri: `${OBO_BASE}CL_0000084`,
    expectedLabel: 'T cell',
    expectExactIdFirst: true,
    steps: [{ text: `${OBO_BASE}CL_0000084`, pauseAfterMs: 0, inputType: 'insertFromPaste' }],
  },
];

const BENCH_VARIANTS: readonly VariantId[] = ['baseline-250ms', 'debounce-150ms', 'debounce-75ms', 'adaptive'];
const BENCH_PROFILES: readonly DelayProfileId[] = ['fast-local', 'realistic-corpus'];

interface InPageTrialOutcome {
  readonly status: 'ok' | 'failed' | 'timeout';
  readonly error?: string;
  readonly sequenceStartEpochMs: number;
  readonly finalInputAt: number;
  readonly firstUsefulMs: number | null;
  readonly fullPageMs: number | null;
  readonly inputToDispatchMs: number | null;
  readonly simulatedServiceMs: number | null;
  readonly simulatedNetworkMs: number | null;
  readonly observedFetchAndDecodeMs: number | null;
  readonly requestsTotal: number;
  readonly totalSimulatedServiceWorkMs: number;
  readonly cancellations: number;
  readonly maxInFlightOverlap: number;
  readonly hadInFlightOverlap: boolean;
  readonly obsoleteResponses: number;
  readonly staleViolations: number;
}

function expectedReferenceForScenario(scenario: BenchmarkScenario): {
  readonly expectedBadges: Record<string, string>;
  readonly expectedFirstPageGroups: string[];
  readonly expectedVersionId: string;
} {
  const sources =
    scenario.scope === 'all'
      ? undefined
      : [
          {
            sourceSystem: 'bioportal',
            sourceAcronym: scenario.targetSource,
            ...(scenario.pinVersion ? { version: { id: scenario.pinVersion } } : {}),
          },
        ];

  const ref = executeSyntheticSearch({
    query: scenario.query,
    types: ['ontology', 'branch', 'class', 'valueSet'],
    sources,
    limit: 25,
    offset: 0,
  });

  const payload = ref.json as {
    sources: Array<{ sourceAcronym: string; version?: { id?: string } }>;
    results: Record<
      string,
      {
        totalCount: number;
        countCapped: boolean;
        distinctLabelCount?: number;
        distinctLabelCountCapped?: boolean;
        collection: Array<{ termLabel?: string; termBaseLabel?: string }>;
      }
    >;
  };

  const expectedBadges: Record<string, string> = {};
  for (const [kind, block] of Object.entries(payload.results)) {
    const val = block.distinctLabelCount ?? block.totalCount;
    const capped = block.distinctLabelCount !== undefined ? block.distinctLabelCountCapped : block.countCapped;
    expectedBadges[kind] = val.toLocaleString('en-US') + (capped ? '+' : '');
  }

  const activeBlock = payload.results[scenario.kind];
  const seen = new Set<string>();
  const groups: string[] = [];
  for (const hit of activeBlock?.collection ?? []) {
    const lbl = (scenario.kind === 'branch' ? hit.termBaseLabel : hit.termLabel) ?? '';
    const key = lbl.toLowerCase();
    if (!seen.has(key)) {
      seen.add(key);
      groups.push(key);
    }
  }

  return {
    expectedBadges,
    expectedFirstPageGroups: groups,
    expectedVersionId: scenario.pinVersion ?? (scenario.targetSource === 'GO' ? GO_LATEST_VERSION : CL_LATEST_VERSION),
  };
}

export async function runSingleTrial(
  browser: Browser,
  server: StaticVariantServer,
  engine: BrowserEngine,
  variant: VariantId,
  delayProfile: DelayProfileId,
  scenario: BenchmarkScenario,
  trialId: number,
  cycle: number,
  rng: ReturnType<typeof createRng>,
): Promise<TrialRecord> {
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 }, locale: 'en-US' });
  const page: Page = await context.newPage();
  const ref = expectedReferenceForScenario(scenario);

  try {
    await page.addInitScript(IN_PAGE_PROBE_INIT_SCRIPT);
    const router = await attachSyntheticRouter(page, server.origin, { delayProfile, rng });

    await page.goto(`${server.origin}/index.html?mode=constraint`, { timeout: 15_000 });
    await page.locator('cedar-embeddable-term-picker input[type=search]').waitFor({ state: 'visible', timeout: 15_000 });

    const outcome = await page.evaluate(
      async ({ scenarioArg, refArg }) => {
        const host = document.querySelector('cedar-embeddable-term-picker') as HTMLElement & {
          sources: unknown;
          disableSelectionTelemetry: boolean;
        };
        const root = host.shadowRoot!;
        const input = root.querySelector('input[type=search]') as HTMLInputElement;
        host.disableSelectionTelemetry = true;
        host.sources =
          scenarioArg.scope === 'all'
            ? []
            : [
                {
                  sourceSystem: 'bioportal',
                  sourceAcronym: scenarioArg.targetSource,
                  ...(scenarioArg.pinVersion ? { version: { id: scenarioArg.pinVersion } } : {}),
                },
              ];

        window.__cetpLab.attach();

        const wait = (ms: number) => new Promise((r) => setTimeout(r, ms));
        const frame = () => new Promise<number>((r) => requestAnimationFrame(() => r(performance.now())));

        // Switch to branches tab upfront if scenario evaluates Branches
        if (scenarioArg.kind === 'branch') {
          const branchBtn = root.querySelector('#cetp-tab-branch') as HTMLButtonElement | null;
          branchBtn?.click();
        }
        await frame();

        const emitInput = (text: string, inputType = 'insertText') => {
          input.value = text;
          const at = performance.now();
          input.dispatchEvent(new InputEvent('input', { bubbles: true, composed: true, inputType }));
          return at;
        };

        // Optional pre-settled query (e.g., deletion scenario starts from settled "cellular")
        if (scenarioArg.preSettleQuery) {
          emitInput(scenarioArg.preSettleQuery, 'insertText');
          let settled = false;
          const preDeadline = performance.now() + 8000;
          while (performance.now() < preDeadline) {
            await frame();
            const snap = window.__cetpLab.snapshot();
            const done = snap.fetches.some(
              (f) => f.endpoint === '/search' && f.query === scenarioArg.preSettleQuery && f.decodedMs !== null,
            );
            const idle = Boolean(root.querySelector('.working.idle'));
            if (done && idle) { settled = true; break; }
          }
          await frame();
          if (!settled) throw new Error('Precondition failed for deletion trial');
          window.__cetpLab.resetLogs();
        }

        // Execute typing sequence with exact in-page clocks
        const sequenceStartEpochMs = Date.now();
        let finalInputAt = performance.now();
        for (let i = 0; i < scenarioArg.steps.length; i++) {
          const step = scenarioArg.steps[i]!;
          finalInputAt = emitInput(step.text, step.inputType ?? 'insertText');
          if (step.pauseAfterMs > 0) {
            await wait(step.pauseAfterMs);
          }
        }

        const isVisible = (node: Element) => {
          const style = window.getComputedStyle(node);
          if (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0) return false;
          const box = node.getBoundingClientRect();
          const clip = node.closest('#cetp-results')?.getBoundingClientRect();
          if (box.height <= 0 || box.width <= 0) return false;
          if (!clip) return box.bottom > 0 && box.top < window.innerHeight;
          return box.top >= Math.max(0, clip.top) && box.bottom <= Math.min(window.innerHeight, clip.bottom);
        };

        const badgesMatch = () => {
          for (const [kind, expectedText] of Object.entries(refArg.expectedBadges)) {
            const el = root.querySelector(`#cetp-tab-${kind} .badge`);
            if (!el || (el.textContent ?? '').trim() !== expectedText) return false;
          }
          return true;
        };

        const groupsMatch = (shownLower: string[]) => {
          const exp = refArg.expectedFirstPageGroups;
          if (shownLower.length !== exp.length) return false;
          for (let i = 0; i < exp.length; i++) {
            if (shownLower[i] !== exp[i]) return false;
          }
          return true;
        };

        const targetLower = scenarioArg.expectedLabel.toLowerCase();
        const deadline = performance.now() + 12_000;
        let firstAt: number | null = null;
        let fullAt: number | null = null;

        while (performance.now() < deadline) {
          const at = await frame();
          const snap = window.__cetpLab.snapshot();
          const finalFetch = [...snap.fetches]
            .reverse()
            .find(
              (f) =>
                f.endpoint === '/search' &&
                f.query === scenarioArg.query && f.startMs >= finalInputAt &&
                f.offset === 0 &&
                f.decodedMs !== null &&
                !f.aborted &&
                f.ok === true,
            );
          if (!finalFetch) continue;

          // Verify source/release integrity on final fetch
          {
            const srcMatch = finalFetch.responseSourceVersions.find(
              (s) => s.system === 'bioportal' && s.acronym === scenarioArg.targetSource && s.versionId === refArg.expectedVersionId,
            );
            const hits = finalFetch.responseTerms.filter(h => h.kind === scenarioArg.kind &&
              h.system === 'bioportal' && h.source === scenarioArg.targetSource &&
              h.iri === scenarioArg.targetIri && h.label === scenarioArg.expectedLabel);
            if (!srcMatch || hits.length !== 1 || finalFetch.responseQuery !== scenarioArg.query) {
              return {
                status: 'failed' as const,
                error: `Unexpected query, target, source or release for ${scenarioArg.targetIri}: ${JSON.stringify(finalFetch.responseSourceVersions)}`,
                sequenceStartEpochMs,
                finalInputAt,
                firstUsefulMs: null,
                fullPageMs: null,
                inputToDispatchMs: null,
                simulatedServiceMs: null,
                simulatedNetworkMs: null,
                observedFetchAndDecodeMs: null,
                requestsTotal: snap.fetches.filter((f) => f.endpoint === '/search').length,
                totalSimulatedServiceWorkMs: 0,
                cancellations: 0,
                maxInFlightOverlap: snap.maxConcurrentInFlight,
                hadInFlightOverlap: snap.maxConcurrentInFlight > 1,
                obsoleteResponses: 0,
                staleViolations: 1,
              };
            }
          }

          const titleNodes = [...root.querySelectorAll('.rowhead .title')];
          const hasVisibleTarget = titleNodes.some(
            (n) => (n.textContent ?? '').trim().toLowerCase() === targetLower && isVisible(n),
          );
          if (!hasVisibleTarget) continue;

          if (firstAt === null) firstAt = at;

          const shownLower = titleNodes.map((n) => (n.textContent ?? '').trim().toLowerCase());
          if (root.querySelector('.working.idle') && badgesMatch() && groupsMatch(shownLower)) {
            fullAt = at;
            break;
          }
        }

        // Observe 2 additional animation frames to ensure no late stale replacement flashes
        if (fullAt !== null) {
          window.__cetpLab.startWatch({
            mode: 'settled',
            expectedQuery: scenarioArg.query,
            forbiddenTitles: [],
            requiredTitles: [scenarioArg.expectedLabel],
            expectedBadges: refArg.expectedBadges,
          });
          await frame();
          await frame();
          window.__cetpLab.stopWatch();
        }

        const finalSnap = window.__cetpLab.snapshot();
        const searchFetches = finalSnap.fetches.filter((f) => f.endpoint === '/search');
        const finalFetch = [...searchFetches]
          .reverse()
          .find((f) => f.query === scenarioArg.query && f.offset === 0 && f.decodedMs !== null && !f.aborted);

        const cancellations = searchFetches.filter((f) => f.aborted).length;
        const obsoleteResponses = searchFetches.filter(
          (f) => f !== finalFetch && (f.decodedMs !== null || f.aborted),
        ).length;
        const totalSimulatedServiceWorkMs = searchFetches.reduce((acc, f) => acc + (f.simServiceMs ?? 0), 0);
        const maxInFlightOverlap = searchFetches.reduce((acc, f) => Math.max(acc, f.maxOverlap), 0);

        if (firstAt === null || fullAt === null || !finalFetch || finalFetch.decodedMs === null) {
          return {
            status: 'timeout' as const,
            error: `Timed out waiting for settled page on "${scenarioArg.query}"`,
            sequenceStartEpochMs,
            finalInputAt,
            firstUsefulMs: firstAt !== null ? firstAt - finalInputAt : null,
            fullPageMs: fullAt !== null ? fullAt - finalInputAt : null,
            inputToDispatchMs: finalFetch ? finalFetch.startMs - finalInputAt : null,
            simulatedServiceMs: finalFetch?.simServiceMs ?? null,
            simulatedNetworkMs: finalFetch?.simNetworkMs ?? null,
            observedFetchAndDecodeMs:
              finalFetch && finalFetch.decodedMs !== null ? finalFetch.decodedMs - finalFetch.startMs : null,
            requestsTotal: searchFetches.length,
            totalSimulatedServiceWorkMs,
            cancellations,
            maxInFlightOverlap,
            hadInFlightOverlap: maxInFlightOverlap > 1,
            obsoleteResponses,
            staleViolations: finalSnap.violations.length,
          };
        }

        return {
          status: finalSnap.violations.length > 0 ? ('failed' as const) : ('ok' as const),
          ...(finalSnap.violations.length > 0 ? { error: finalSnap.violations[0]!.detail } : {}),
          sequenceStartEpochMs,
          finalInputAt,
          firstUsefulMs: firstAt - finalInputAt,
          fullPageMs: fullAt - finalInputAt,
          inputToDispatchMs: finalFetch.startMs - finalInputAt,
          simulatedServiceMs: finalFetch.simServiceMs,
          simulatedNetworkMs: finalFetch.simNetworkMs,
          observedFetchAndDecodeMs: finalFetch.decodedMs - finalFetch.startMs,
          requestsTotal: searchFetches.length,
          totalSimulatedServiceWorkMs,
          cancellations,
          maxInFlightOverlap,
          hadInFlightOverlap: maxInFlightOverlap > 1,
          obsoleteResponses,
          staleViolations: finalSnap.violations.length,
        };
      },
      { scenarioArg: scenario, refArg: ref },
    ) as InPageTrialOutcome;

    if (router.blockedExternalUrls.length > 0) {
      throw new Error(`Blocked external URLs attempted: ${router.blockedExternalUrls.join(', ')}`);
    }

    // Account for router-recorded simulated service work and server-side overlap across aborted calls too
    // (because an aborted browser fetch does not instantly cancel in-progress SQLite work on a real server).
    const routerSearchCalls = router.requests.filter(
      (r) => r.endpoint === '/search' && r.startedAt >= outcome.sequenceStartEpochMs - 5,
    );
    const routerServiceWorkMs = routerSearchCalls.reduce((acc, r) => acc + r.simulatedServiceMs, 0);
    const totalServiceWorkMs = round1(Math.max(outcome.totalSimulatedServiceWorkMs, routerServiceWorkMs));
    let maxServerInFlightOverlap = routerSearchCalls.length > 0 ? 1 : 0;
    for (const call of routerSearchCalls) {
      const start = call.startedAt;
      let active = 0;
      for (const other of routerSearchCalls) {
        const end = other.startedAt + Math.max(1, other.simulatedServiceMs);
        if (other.startedAt <= start && start < end) active++;
      }
      if (active > maxServerInFlightOverlap) maxServerInFlightOverlap = active;
    }

    const editsCount = scenario.steps.length;
    const simSvc = outcome.simulatedServiceMs;
    const simNet = outcome.simulatedNetworkMs;
    const disp = outcome.inputToDispatchMs;
    const obsFetch = outcome.observedFetchAndDecodeMs;
    const first = outcome.firstUsefulMs;
    const full = outcome.fullPageMs;

    const simTotal = simSvc !== null && simNet !== null ? simSvc + simNet : null;
    const browserOverheadFirstMs = first !== null && simTotal !== null ? round1(first - simTotal) : null;
    const browserOverheadFullMs = full !== null && simTotal !== null ? round1(full - simTotal) : null;
    const browserOverheadExDebounceFirstMs =
      browserOverheadFirstMs !== null && disp !== null ? round1(browserOverheadFirstMs - disp) : null;
    const clientFetchOverheadMs = obsFetch !== null && simTotal !== null ? round1(obsFetch - simTotal) : null;
    const renderToFirstMs =
      first !== null && disp !== null && obsFetch !== null ? round1(first - disp - obsFetch) : null;
    const renderToFullMs =
      full !== null && disp !== null && obsFetch !== null ? round1(full - disp - obsFetch) : null;

    return {
      trialId,
      cycle,
      engine,
      variant,
      delayProfile,
      scenarioId: scenario.id,
      query: scenario.query,
      scope: scenario.scope,
      kind: scenario.kind,
      status: outcome.status,
      ...(outcome.error ? { error: outcome.error } : {}),
      editsCount,
      requestsTotal: outcome.requestsTotal,
      requestsPerEdit: round3(outcome.requestsTotal / editsCount),
      requestsPerFinishedQuery: outcome.requestsTotal,
      cancellations: outcome.cancellations,
      maxInFlightOverlap: outcome.maxInFlightOverlap,
      hadInFlightOverlap: outcome.hadInFlightOverlap,
      maxServerInFlightOverlap,
      hadServerInFlightOverlap: maxServerInFlightOverlap > 1,
      obsoleteResponses: outcome.obsoleteResponses,
      staleViolations: outcome.staleViolations,
      inputToDispatchMs: disp !== null ? round1(disp) : null,
      simulatedServiceMs: simSvc !== null ? round1(simSvc) : null,
      simulatedNetworkMs: simNet !== null ? round1(simNet) : null,
      observedFetchAndDecodeMs: obsFetch !== null ? round1(obsFetch) : null,
      firstUsefulMs: first !== null ? round1(first) : null,
      fullPageMs: full !== null ? round1(full) : null,
      browserOverheadFirstMs,
      browserOverheadFullMs,
      browserOverheadExDebounceFirstMs,
      clientFetchOverheadMs,
      renderToFirstMs,
      renderToFullMs,
      totalSimulatedServiceWorkMs: totalServiceWorkMs,
    };
  } catch (err) {
    return {
      trialId,
      cycle,
      engine,
      variant,
      delayProfile,
      scenarioId: scenario.id,
      query: scenario.query,
      scope: scenario.scope,
      kind: scenario.kind,
      status: 'failed',
      error: err instanceof Error ? err.message : String(err),
      editsCount: scenario.steps.length,
      requestsTotal: 0,
      requestsPerEdit: 0,
      requestsPerFinishedQuery: 0,
      cancellations: 0,
      maxInFlightOverlap: 0,
      hadInFlightOverlap: false,
      maxServerInFlightOverlap: 0,
      hadServerInFlightOverlap: false,
      obsoleteResponses: 0,
      staleViolations: 0,
      inputToDispatchMs: null,
      simulatedServiceMs: null,
      simulatedNetworkMs: null,
      observedFetchAndDecodeMs: null,
      firstUsefulMs: null,
      fullPageMs: null,
      browserOverheadFirstMs: null,
      browserOverheadFullMs: null,
      browserOverheadExDebounceFirstMs: null,
      clientFetchOverheadMs: null,
      renderToFirstMs: null,
      renderToFullMs: null,
      totalSimulatedServiceWorkMs: 0,
    };
  } finally {
    await context.close();
  }
}

function parseCliArgs(argv: readonly string[]): {
  readonly seed: string;
  readonly cycles: number;
  readonly engines: BrowserEngine[];
  readonly variants: VariantId[];
  readonly profiles: DelayProfileId[];
} {
  let seed = process.env['TYPING_LAB_SEED'] ?? '20261213';
  let cycles = Number(process.env['TYPING_LAB_CYCLES'] ?? '3');
  let engines: BrowserEngine[] = [...ALL_ENGINES];
  let variants: VariantId[] = [...BENCH_VARIANTS];
  let profiles: DelayProfileId[] = [...BENCH_PROFILES];

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    const next = argv[i + 1];
    if (arg === '--seed' && next) {
      seed = next;
      i++;
    } else if (arg === '--cycles' && next) {
      cycles = Number(next);
      i++;
    } else if (arg === '--engines' && next) {
      engines = next.split(',').map((s) => s.trim()) as BrowserEngine[];
      i++;
    } else if (arg === '--variants' && next) {
      variants = next.split(',').map((s) => s.trim()) as VariantId[];
      i++;
    } else if (arg === '--profiles' && next) {
      profiles = next.split(',').map((s) => s.trim()) as DelayProfileId[];
      i++;
    } else {
      throw new Error('Unknown or incomplete argument ' + arg);
    }
  }
  for (const [items, allowed] of [
    [engines, ALL_ENGINES],
    [profiles, ['fast-local', 'realistic-corpus']],
    [variants, ['baseline-250ms', 'debounce-75ms', 'debounce-150ms', 'adaptive']],
  ] as const) {
    if (new Set(items).size !== items.length || items.some(item => !(allowed as readonly string[]).includes(item))) {
      throw new Error('Invalid or repeated benchmark selection ' + items.join(','));
    }
  }

  if (!Number.isInteger(cycles) || cycles < 1 || cycles > 20) {
    throw new Error(`Invalid --cycles value: ${cycles} (expected integer 1..20)`);
  }
  return { seed, cycles, engines, variants, profiles };
}

export async function runBenchmark(argv: readonly string[] = process.argv.slice(2)): Promise<void> {
  ensureLabDirs();
  setupLocalLinks();
  const cfg = parseCliArgs(argv);

  const manifestPath = join(VARIANTS_DIR, 'manifest.json');
  if (!existsSync(manifestPath)) {
    throw new Error(`Missing ${manifestPath}. Run build:variants first.`);
  }
  const manifest = JSON.parse(readFileSync(manifestPath, 'utf8')) as BuildManifest;

  verifyAssets(manifest, cfg.variants, VARIANTS_DIR);
  const req = createRequire(join(LAB_ROOT, 'package.json'));
  const pw = req('playwright') as Record<BrowserEngine, { launch(opts?: object): Promise<Browser> }>;

  // Start isolated ephemeral loopback static servers for each tested variant
  const servers = new Map<VariantId, StaticVariantServer>();
  for (const variant of cfg.variants) {
    servers.set(variant, await startVariantStaticServer(join(VARIANTS_DIR, variant, 'browser')));
  }

  const startedAt = new Date().toISOString();
  const rng = createRng(cfg.seed);
  const engineVersions: Record<string, string> = {};
  const trials: TrialRecord[] = [];
  let trialId = 0;

  try {
    for (const engine of cfg.engines) {
      const launchOpts = engine === 'firefox' ? firefoxLaunchOptions() : {};
      const browser = await pw[engine].launch(launchOpts);
      engineVersions[engine] = browser.version();
      process.stderr.write(`[bench] Engine ${engine} (${browser.version()}) started\n`);

      try {
        // Explicit warmup: 1 warmup trial per variant on fast-local (excluded from measured stats)
        for (const variant of cfg.variants) {
          const warmup = await runSingleTrial(
            browser,
            servers.get(variant)!,
            engine,
            variant,
            'fast-local',
            BENCHMARK_SCENARIOS[0]!,
            0,
            -1,
            createRng(`${cfg.seed}:warmup:${engine}:${variant}`),
          );
          if (warmup.status !== 'ok') throw new Error('Failed warmup ' + variant + ' ' + warmup.error);
        }

        // Balanced rotated & seeded randomized schedule across profiles, cycles, scenarios, variants
        for (const profile of cfg.profiles) {
          for (let cycle = 0; cycle < cfg.cycles; cycle++) {
            const scenarioOrder = rotatedOrder(BENCHMARK_SCENARIOS, cycle, rng);
            for (let sIdx = 0; sIdx < scenarioOrder.length; sIdx++) {
              const scenario = scenarioOrder[sIdx]!;
              // Rotate variant order per scenario+cycle so no variant systematically runs first or last
              const variantOrder = rotatedOrder(cfg.variants, cycle + sIdx, rng);
              for (const variant of variantOrder) {
                trialId++;
                const trialRng = createRng(`${cfg.seed}:${engine}:${profile}:${cycle}:${scenario.id}`);
                const rec = await runSingleTrial(
                  browser,
                  servers.get(variant)!,
                  engine,
                  variant,
                  profile,
                  scenario,
                  trialId,
                  cycle,
                  trialRng,
                );
                trials.push(rec);
              }
            }
            process.stderr.write(
              `[bench] ${engine} | ${profile} | cycle ${cycle + 1}/${cfg.cycles} complete (${trials.length} trials total)\n`,
            );
          }
        }
      } finally {
        await browser.close();
      }
    }
  } finally {
    for (const srv of servers.values()) {
      await srv.close();
    }
  }

  // Build hierarchical aggregates:
  // 1. profile -> variant -> overall
  // 2. profile -> engine -> variant
  // 3. profile -> category -> variant
  // 4. profile -> scenario -> variant
  const byProfileVariant: Record<string, Record<string, GroupSummary>> = {};
  const byProfileEngineVariant: Record<string, Record<string, Record<string, GroupSummary>>> = {};
  const byProfileCategoryVariant: Record<string, Record<string, Record<string, GroupSummary>>> = {};
  const byProfileScenarioVariant: Record<string, Record<string, Record<string, GroupSummary>>> = {};

  const categories = [...new Set(BENCHMARK_SCENARIOS.map((s) => s.category))];
  const scenarioCategory = new Map(BENCHMARK_SCENARIOS.map((s) => [s.id, s.category]));

  for (const profile of cfg.profiles) {
    byProfileVariant[profile] = {};
    byProfileEngineVariant[profile] = {};
    byProfileCategoryVariant[profile] = {};
    byProfileScenarioVariant[profile] = {};

    for (const variant of cfg.variants) {
      byProfileVariant[profile]![variant] = summarizeTrials(
        trials.filter((t) => t.delayProfile === profile && t.variant === variant),
      );
    }

    for (const engine of cfg.engines) {
      byProfileEngineVariant[profile]![engine] = {};
      for (const variant of cfg.variants) {
        byProfileEngineVariant[profile]![engine]![variant] = summarizeTrials(
          trials.filter((t) => t.delayProfile === profile && t.engine === engine && t.variant === variant),
        );
      }
    }

    for (const cat of categories) {
      byProfileCategoryVariant[profile]![cat] = {};
      for (const variant of cfg.variants) {
        byProfileCategoryVariant[profile]![cat]![variant] = summarizeTrials(
          trials.filter(
            (t) =>
              t.delayProfile === profile &&
              scenarioCategory.get(t.scenarioId) === cat &&
              t.variant === variant,
          ),
        );
      }
    }

    for (const scenario of BENCHMARK_SCENARIOS) {
      byProfileScenarioVariant[profile]![scenario.id] = {};
      for (const variant of cfg.variants) {
        byProfileScenarioVariant[profile]![scenario.id]![variant] = summarizeTrials(
          trials.filter(
            (t) => t.delayProfile === profile && t.scenarioId === scenario.id && t.variant === variant,
          ),
        );
      }
    }
  }

  // Relative comparison vs baseline-250ms control
  const vsBaseline: Record<
    string,
    Record<
      string,
      {
        readonly firstP50DeltaMs: number | null;
        readonly firstP95DeltaMs: number | null;
        readonly fullP50DeltaMs: number | null;
        readonly fullP95DeltaMs: number | null;
        readonly within250msFirstDeltaPp: number | null;
        readonly within500msFullDeltaPp: number | null;
        readonly requestAmplificationRatio: number | null;
        readonly serviceWorkAmplificationRatio: number | null;
      }
    >
  > = {};

  for (const profile of cfg.profiles) {
    vsBaseline[profile] = {};
    const base = byProfileVariant[profile]?.['baseline-250ms'];
    if (!base) continue;
    for (const variant of cfg.variants) {
      const cand = byProfileVariant[profile]![variant]!;
      vsBaseline[profile]![variant] = {
        firstP50DeltaMs:
          cand.firstUsefulMs.p50 !== null && base.firstUsefulMs.p50 !== null
            ? round1(cand.firstUsefulMs.p50 - base.firstUsefulMs.p50)
            : null,
        firstP95DeltaMs:
          cand.firstUsefulMs.p95 !== null && base.firstUsefulMs.p95 !== null
            ? round1(cand.firstUsefulMs.p95 - base.firstUsefulMs.p95)
            : null,
        fullP50DeltaMs:
          cand.fullPageMs.p50 !== null && base.fullPageMs.p50 !== null
            ? round1(cand.fullPageMs.p50 - base.fullPageMs.p50)
            : null,
        fullP95DeltaMs:
          cand.fullPageMs.p95 !== null && base.fullPageMs.p95 !== null
            ? round1(cand.fullPageMs.p95 - base.fullPageMs.p95)
            : null,
        within250msFirstDeltaPp: round1((cand.within250msFirstRate - base.within250msFirstRate) * 100),
        within500msFullDeltaPp: round1((cand.within500msFullRate - base.within500msFullRate) * 100),
        requestAmplificationRatio:
          cand.requestsPerFinishedQueryMean !== null &&
          base.requestsPerFinishedQueryMean !== null &&
          base.requestsPerFinishedQueryMean > 0
            ? round3(cand.requestsPerFinishedQueryMean / base.requestsPerFinishedQueryMean)
            : null,
        serviceWorkAmplificationRatio:
          cand.totalSimulatedServiceWorkMsMean !== null &&
          base.totalSimulatedServiceWorkMsMean !== null &&
          base.totalSimulatedServiceWorkMsMean > 0
            ? round3(cand.totalSimulatedServiceWorkMsMean / base.totalSimulatedServiceWorkMsMean)
            : null,
      };
    }
  }

  const buildIdentities = Object.fromEntries(
    cfg.variants.map((v) => {
      const rec = manifest.variants[v];
      return [
        v,
        rec
          ? {
              role: rec.role,
              debouncePolicy: rec.debouncePolicy,
              mainJsSha256: rec.mainJsSha256,
              mainJsBytes: rec.mainJsBytes,
              sourceFingerprintSha256: rec.sourceFingerprintSha256,
              diffSha256: rec.diffSha256,
              matchesCheckoutDistMainJs: rec.matchesCheckoutDistMainJs,
            }
          : null,
      ];
    }),
  );

  const summaryDoc = {
    schemaVersion: 1,
    note: 'Exploratory offline synthetic timings. These measurements use simulated service and network delays.',
    startedAt,
    completedAt: new Date().toISOString(),
    config: {
      seed: cfg.seed,
      seedHash: rng.seed,
      cycles: cfg.cycles,
      warmupTrialsPerEngineVariant: 1,
      engines: cfg.engines,
      variants: cfg.variants,
      profiles: cfg.profiles,
      scenarioCount: BENCHMARK_SCENARIOS.length,
      totalMeasuredTrials: trials.length,
      thresholdsMs: { firstUseful: 250, fullPage: 500 },
    },
    environment: {
      nodeVersion: process.version,
      platform: process.platform,
      arch: process.arch,
      cetpGitCommit: manifest.cetpGitCommit,
      cetpPackageVersion: manifest.cetpPackageVersion,
      terminologyServerGitCommit: manifest.terminologyServerGitCommit,
      engineVersions,
    },
    buildIdentities,
    vsBaseline,
    byProfileVariant,
    byProfileEngineVariant,
    byProfileCategoryVariant,
    byProfileScenarioVariant,
  };

  const fullDoc = {
    ...summaryDoc,
    trials,
  };

  writeFileSync(join(RESULTS_DIR, 'benchmark-summary.json'), JSON.stringify(summaryDoc, null, 2) + '\n');
  writeFileSync(join(RESULTS_DIR, 'benchmark-results.json'), JSON.stringify(fullDoc, null, 2) + '\n');

  process.stderr.write(
    `[bench] Wrote ${trials.length} measured trials to results/benchmark-results.json and results/benchmark-summary.json\n`,
  );
  const invalid = trials.filter(t => t.status !== 'ok' || t.staleViolations);
  if (invalid.length || trials.length === 0) {
    throw new Error(invalid.length + ' invalid trials. Inspect results/benchmark-results.json');
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  runBenchmark().catch((err) => {
    console.error(err);
    process.exit(1);
  });
}
