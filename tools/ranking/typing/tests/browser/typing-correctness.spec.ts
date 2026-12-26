import { expect, test, type Page } from '@playwright/test';
import { join } from 'node:path';
import { BENCHMARK_SCENARIOS, runSingleTrial } from '../../src/benchmark-runner.ts';
import { createRng } from '../../src/prng.ts';
import { VARIANTS_DIR } from '../../src/config.ts';
import {
  IN_PAGE_PROBE_INIT_SCRIPT,
  type ProbeSnapshot,
  type StaleWatchSpec,
} from '../../src/page-probe.ts';
import {
  CL_LATEST_VERSION,
  CL_PINNED_VERSION,
  OBO_BASE,
  type SearchRequestBody,
} from '../../src/synthetic-corpus.ts';
import {
  attachSyntheticRouter,
  startVariantStaticServer,
  type AttachedSyntheticRouter,
  type RouteOverride,
  type StaticVariantServer,
} from '../../src/synthetic-router.ts';
import type { VariantId } from '../../src/variants.ts';

declare global {
  interface Window {
    __cetpLab: {
      attach(): boolean;
      capture(): unknown;
      startWatch(spec: StaleWatchSpec): void;
      stopWatch(): void;
      armBufferedStaleTransport(endpoint: string, matchQuery: string): void;
      releaseBufferedStaleTransports(): number;
      bufferedCount(): number;
      recordStaleSelectableViolation(detail: string): void;
      resetLogs(): void;
      snapshot(): ProbeSnapshot;
      now(): number;
      nextFrames(count?: number): Promise<number>;
    };
  }
}

interface Deferred<T = void> {
  readonly promise: Promise<T>;
  resolve(value: T): void;
}

function deferred<T = void>(): Deferred<T> {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((r) => {
    resolve = r;
  });
  return { promise, resolve };
}

const servers = new Map<VariantId, StaticVariantServer>();

async function serverFor(variant: VariantId): Promise<StaticVariantServer> {
  let srv = servers.get(variant);
  if (!srv) {
    srv = await startVariantStaticServer(join(VARIANTS_DIR, variant, 'browser'));
    servers.set(variant, srv);
  }
  return srv;
}

test.afterAll(async () => {
  for (const srv of servers.values()) {
    await srv.close();
  }
  servers.clear();
});

async function mountPicker(
  page: Page,
  options: {
    readonly variant?: VariantId;
    readonly mode?: 'constraint' | 'constraints' | 'term';
    readonly override?: RouteOverride | null;
    readonly sources?: readonly {
      readonly sourceSystem?: string;
      readonly sourceAcronym: string;
      readonly version?: { readonly id: string } | 'latest';
    }[];
    readonly disableTelemetry?: boolean;
  } = {},
): Promise<{ readonly router: AttachedSyntheticRouter; readonly origin: string }> {
  const variant = options.variant ?? 'baseline-250ms';
  const mode = options.mode ?? 'constraint';
  const srv = await serverFor(variant);

  await page.addInitScript(IN_PAGE_PROBE_INIT_SCRIPT);
  const router = await attachSyntheticRouter(page, srv.origin, {
    delayProfile: 'zero',
    override: options.override ?? null,
  });

  await page.goto(`${srv.origin}/index.html?mode=${mode}`);
  const picker = page.locator('cedar-embeddable-term-picker');
  await picker.locator('input[type=search]').waitFor({ state: 'visible' });

  await page.evaluate(
    ({ sources, disableTelemetry }) => {
      const host = document.querySelector('cedar-embeddable-term-picker') as HTMLElement & {
        sources: unknown;
        disableSelectionTelemetry: boolean;
      };
      host.disableSelectionTelemetry = disableTelemetry;
      if (sources) host.sources = sources;
      window.__cetpLab.attach();
    },
    { sources: options.sources ?? null, disableTelemetry: options.disableTelemetry ?? true },
  );

  return { router, origin: srv.origin };
}

async function waitForSettledTitles(page: Page, expectedTitle: string): Promise<void> {
  const picker = page.locator('cedar-embeddable-term-picker');
  await expect(picker.locator('.working')).toHaveClass(/\bidle\b/);
  await expect(picker.locator('.rowhead .title', { hasText: new RegExp(`^${escapeRegExp(expectedTitle)}$`, 'i') }).first()).toBeVisible();
}

function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function rowheadFor(picker: ReturnType<Page['locator']>, title: string) {
  return picker
    .locator('button.rowhead', {
      has: picker.page().locator('span.title', { hasText: new RegExp(`^${escapeRegExp(title)}$`, 'i') }),
    })
    .first();
}

async function getProbe(page: Page): Promise<ProbeSnapshot> {
  return page.evaluate(() => window.__cetpLab.snapshot());
}

/**
 * Reusable slow-first / fast-second race driver (used for baseline, timing variants, and failing control).
 */
async function runSlowFirstFastSecondRace(
  page: Page,
  variant: VariantId,
  bufferedTransport: boolean,
): Promise<{ readonly probe: ProbeSnapshot; readonly router: AttachedSyntheticRouter }> {
  const slowStarted = deferred();
  const releaseSlow = deferred();

  const { router } = await mountPicker(page, {
    variant,
    mode: 'constraint',
    sources: [{ sourceSystem: 'bioportal', sourceAcronym: 'CL' }],
    override: async (ctx) => {
      if (ctx.endpoint === '/search') {
        const q = ((ctx.body as SearchRequestBody | null)?.query ?? '').trim();
        if (q === 'neuron') {
          slowStarted.resolve();
          await releaseSlow.promise;
        }
      }
      return null;
    },
  });

  if (bufferedTransport) {
    await page.evaluate(() => window.__cetpLab.armBufferedStaleTransport('/search', 'neuron'));
  }

  const input = page.locator('cedar-embeddable-term-picker input[type=search]');
  await input.fill('neuron');
  await slowStarted.promise;

  // For buffered transport, let the HTTP response reach fetch() and wait inside response.json()
  if (bufferedTransport) {
    releaseSlow.resolve();
    await expect.poll(() => page.evaluate(() => window.__cetpLab.bufferedCount())).toBe(1);
  }

  // Fast second query overtakes the slow first one
  await input.fill('CL:0000066');
  await waitForSettledTitles(page, 'epithelial cell');

  // Arm continuous MutationObserver + rAF stale-response watch BEFORE releasing stale response
  await page.evaluate(() => {
    window.__cetpLab.startWatch({
      mode: 'settled',
      expectedQuery: 'CL:0000066',
      forbiddenTitles: ['neuron'],
      requiredTitles: ['epithelial cell'],
      expectedBadges: { class: '1', branch: '1' },
    });
  });

  // Release the delayed older response
  if (bufferedTransport) {
    await page.evaluate(() => window.__cetpLab.releaseBufferedStaleTransports());
  } else {
    releaseSlow.resolve();
  }

  // Observe across multiple animation frames to catch even single-frame transient flashes
  await page.evaluate(() => window.__cetpLab.nextFrames(10));
  await page.waitForTimeout(80);
  await page.evaluate(() => window.__cetpLab.nextFrames(4));

  const probe = await getProbe(page);
  return { probe, router };
}

test.describe('Deterministic term-picker typing correctness gate', () => {
  test('T01: slow-first / fast-second race (abortable and buffered transport) never flashes stale results', async ({
    page,
  }) => {
    for (const buffered of [false, true]) {
      const { probe, router } = await runSlowFirstFastSecondRace(page, 'baseline-250ms', buffered);
      expect(router.blockedExternalUrls).toEqual([]);
      expect(probe.violations).toEqual([]);

      const picker = page.locator('cedar-embeddable-term-picker');
      await expect(picker.locator('.rowhead .title')).toHaveText(['epithelial cell']);
      await expect(picker.locator('#cetp-tab-class .badge')).toHaveText('1');
      await expect(picker.locator('#cetp-tab-branch .badge')).toHaveText('1');
      // Verify the settled current result is genuinely selectable
      await picker.locator('.rowhead').first().click();
      await picker.locator('.child').first().click();
      await picker.locator('.selection-detail button.use').click();
      const post = await getProbe(page);
      const selected = post.events.filter((e) => e.name === 'selected');
      expect(selected).toHaveLength(1);
      expect((selected[0]!.detail as { termIri: string }).termIri).toBe(`${OBO_BASE}CL_0000066`);
    }
  });

  test('T02: separates intended retention of prior results from erroneous stale selectability or replacement', async ({
    page,
  }) => {
    const celluStarted = deferred();
    const releaseCellu = deferred();

    const { router } = await mountPicker(page, {
      mode: 'constraint',
      override: async (ctx) => {
        if (ctx.endpoint === '/search' && (ctx.body as SearchRequestBody)?.query === 'cellu') {
          celluStarted.resolve();
          await releaseCellu.promise;
        }
        return null;
      },
    });

    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');

    await input.fill('cell');
    await waitForSettledTitles(page, 'cell');
    await rowheadFor(picker, 'cell').click();
    await picker.locator('.child').first().click();
    await expect(picker.locator('.selection-detail button.use')).toBeEnabled();

    // Type next character -> intended retention keeps prior rows on screen, NOT empty flicker,
    // while staleAnswer() MUST block selection until the new answer settles.
    await input.fill('cellu');
    await celluStarted.promise;

    await expect(picker.locator('.working')).not.toHaveClass(/\bidle\b/);
    await expect(picker.locator('.rowhead .title').first()).toBeVisible();
    await expect(picker.locator('.selection-detail button.use')).toBeDisabled();

    // Attempt double-click on retained row while refresh is in flight -> must NOT emit selected
    await picker.locator('.child').first().dblclick({ force: true });
    await page.evaluate(() => window.__cetpLab.nextFrames(3));
    const duringRefresh = await getProbe(page);
    expect(duringRefresh.events.filter((e) => e.name === 'selected')).toHaveLength(0);

    // Release new response -> replaces retained rows and becomes selectable again
    releaseCellu.resolve();
    await waitForSettledTitles(page, 'cellular process');
    await expect(picker.locator('.rowhead .title').first()).toHaveText('cellular process');
    await picker.locator('.rowhead', { hasText: 'cellular process' }).first().click();
    await picker.locator('.child').first().click();
    await expect(picker.locator('.selection-detail button.use')).toBeEnabled();
    await picker.locator('.selection-detail button.use').click();

    const after = await getProbe(page);
    expect(after.events.filter((e) => e.name === 'selected')).toHaveLength(1);
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T03: older slow response after clear and after below-floor deletion never repopulates results', async ({
    page,
  }) => {
    const { router } = await mountPicker(page, { mode: 'constraint' });
    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');

    // Part A: slow buffered "cell" -> clear to "" -> release late "cell"
    await page.evaluate(() => window.__cetpLab.armBufferedStaleTransport('/search', 'cell'));
    await input.fill('cell');
    await expect.poll(() => page.evaluate(() => window.__cetpLab.bufferedCount())).toBe(1);

    await input.fill('');
    await expect(picker.locator('.working')).toHaveClass(/\bidle\b/);
    await expect(picker.locator('.rowhead')).toHaveCount(0);
    await expect(picker.locator('.tabs .badge')).toHaveCount(0);

    await page.evaluate(() => {
      window.__cetpLab.startWatch({
        mode: 'cleared',
        expectedQuery: '',
        forbiddenTitles: ['cell'],
      });
    });

    await page.evaluate(() => window.__cetpLab.releaseBufferedStaleTransports());
    await page.evaluate(() => window.__cetpLab.nextFrames(10));
    await page.waitForTimeout(80);

    const afterClear = await getProbe(page);
    expect(afterClear.violations).toEqual([]);
    await expect(picker.locator('.rowhead')).toHaveCount(0);

    // Part B: slow buffered "cellular" -> delete down to "ce" (below 3-char corpus floor) -> short query notice
    await page.evaluate(() => {
      window.__cetpLab.stopWatch();
      window.__cetpLab.armBufferedStaleTransport('/search', 'cellular');
    });
    await input.fill('cellular');
    await expect.poll(() => page.evaluate(() => window.__cetpLab.bufferedCount())).toBe(1);

    await input.fill('ce');
    // Wait for SHORT_QUERY_MS (900ms) decline notice
    await expect(picker.locator('.notice')).toBeVisible({ timeout: 3_000 });
    await expect(picker.locator('.rowhead')).toHaveCount(0);

    await page.evaluate(() => {
      window.__cetpLab.startWatch({
        mode: 'cleared',
        expectedQuery: 'ce',
        forbiddenTitles: ['cellular process'],
      });
      window.__cetpLab.releaseBufferedStaleTransports();
    });
    await page.evaluate(() => window.__cetpLab.nextFrames(10));

    const afterShort = await getProbe(page);
    expect(afterShort.violations).toEqual([]);
    // Confirm ZERO network requests were sent for the 2-char corpus-wide query "ce"
    expect(afterShort.fetches.filter((f) => f.endpoint === '/search' && f.query === 'ce')).toHaveLength(0);
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T04: slow-first race across language switch (en <-> hu) keeps active localization and rejects stale rows', async ({
    page,
  }) => {
    const { router } = await mountPicker(page, { mode: 'constraint' });
    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');

    await page.evaluate(() => window.__cetpLab.armBufferedStaleTransport('/search', 'neuron'));
    await input.fill('neuron');
    await expect.poll(() => page.evaluate(() => window.__cetpLab.bufferedCount())).toBe(1);

    // Switch query AND switch language to Hungarian while old request is buffered
    await picker.evaluate((el) => el.setAttribute('language', 'hu'));
    await input.fill('epithelial cell');
    await waitForSettledTitles(page, 'epithelial cell');
    await expect(picker.locator('.search .label')).toHaveText('Fogalmak keresése');

    await page.evaluate(() => {
      window.__cetpLab.startWatch({
        mode: 'settled',
        expectedQuery: 'epithelial cell',
        forbiddenTitles: ['neuron'],
        requiredTitles: ['epithelial cell'],
        expectedBadges: { class: '3', branch: '2' },
      });
      window.__cetpLab.releaseBufferedStaleTransports();
    });
    await page.evaluate(() => window.__cetpLab.nextFrames(10));

    const probe = await getProbe(page);
    expect(probe.violations).toEqual([]);
    await expect(picker.locator('.picker')).toHaveAttribute('lang', 'hu');

    // Switch back to English cleanly
    await picker.evaluate((el) => el.setAttribute('language', 'en'));
    await expect(picker.locator('.search .label')).toHaveText('Find terms');
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T05: slow response after source switch and Ontologies narrowing popover never leaks prior source', async ({
    page,
  }) => {
    const ncitHeld = deferred();
    const releaseNcit = deferred();

    const { router } = await mountPicker(page, {
      mode: 'constraint',
      sources: [{ sourceSystem: 'bioportal', sourceAcronym: 'NCIT' }],
      override: async (ctx) => {
        if (ctx.endpoint === '/search') {
          const body = ctx.body as SearchRequestBody;
          if (body.sources?.some((s) => s.sourceAcronym === 'NCIT')) {
            ncitHeld.resolve();
            await releaseNcit.promise;
          }
        }
        return null;
      },
    });

    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');

    await input.fill('epithelial cell');
    await ncitHeld.promise;

    // Switch source to CL while NCIT search is still in flight
    await picker.evaluate((el) => {
      (el as HTMLElement & { sources: unknown }).sources = [{ sourceSystem: 'bioportal', sourceAcronym: 'CL' }];
    });
    await waitForSettledTitles(page, 'epithelial cell');
    await rowheadFor(picker, 'epithelial cell').click();
    await expect(picker.locator('.child .who')).toHaveText(['CL']);

    await page.evaluate(() => {
      window.__cetpLab.startWatch({
        mode: 'settled',
        expectedQuery: 'epithelial cell',
        forbiddenTitles: [],
        requiredTitles: ['epithelial cell'],
        forbiddenAcronyms: ['NCIT', 'UBERON', 'BTO'],
      });
    });

    releaseNcit.resolve();
    await page.evaluate(() => window.__cetpLab.nextFrames(10));
    await page.waitForTimeout(60);

    const probeA = await getProbe(page);
    expect(probeA.violations).toEqual([]);
    await expect(picker.locator('.child .who')).toHaveText(['CL']);

    // Part B: Unscoped narrowing popover switch (unscoped -> narrow to CL)
    await page.evaluate(() => window.__cetpLab.stopWatch());
    await picker.evaluate((el) => {
      (el as HTMLElement & { sources: unknown }).sources = [];
    });
    await expect
      .poll(() =>
        page.evaluate(() =>
          window.__cetpLab.snapshot().fetches.some((f) => f.endpoint === '/search' && (!f.sources || f.sources.length === 0) && f.decodedMs !== null),
        ),
      )
      .toBe(true);
    await waitForSettledTitles(page, 'epithelial cell');
    await picker.locator('.filter-chip > button').first().click();
    await picker.getByRole('checkbox', { name: /^CL\b/ }).check();
    await picker.getByRole('button', { name: 'Apply', exact: true }).click();
    await expect
      .poll(() =>
        page.evaluate(() =>
          window.__cetpLab.snapshot().fetches.filter((f) => f.endpoint === '/search' && f.sources?.[0]?.sourceAcronym === 'CL' && f.decodedMs !== null).length,
        ),
      )
      .toBeGreaterThanOrEqual(2);
    await waitForSettledTitles(page, 'epithelial cell');
    await rowheadFor(picker, 'epithelial cell').click();
    await expect(picker.locator('.child .who')).toHaveText(['CL']);
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T06: slow response across scope changes (selectionMode, fieldConstraints, multi-source scopeIndex)', async ({
    page,
  }) => {
    const { router } = await mountPicker(page, { mode: 'constraints' });
    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');

    // Buffer a slow /search response in constraints mode
    await page.evaluate(() => window.__cetpLab.armBufferedStaleTransport('/search', 'neuron'));
    await input.fill('neuron');
    await expect.poll(() => page.evaluate(() => window.__cetpLab.bufferedCount())).toBe(1);

    // Switch to term mode + fieldConstraints (uses /bioportal/integrated-search!)
    await picker.evaluate((el) => {
      Object.assign(el, {
        selectionMode: 'term',
        fieldConstraints: {
          constraints: [
            {
              sourceType: 'ontology',
              ontologyId: 'CL',
              ontologyName: 'Cell Ontology',
              uri: 'https://data.bioontology.org/ontologies/CL',
            },
          ],
          actions: [],
        },
      });
    });
    await input.fill('epithelial cell');
    await waitForSettledTitles(page, 'epithelial cell');

    await page.evaluate(() => {
      window.__cetpLab.startWatch({
        mode: 'settled',
        expectedQuery: 'epithelial cell',
        forbiddenTitles: ['neuron'],
        requiredTitles: ['epithelial cell'],
      });
      window.__cetpLab.releaseBufferedStaleTransports();
    });
    await page.evaluate(() => window.__cetpLab.nextFrames(10));

    const probe = await getProbe(page);
    expect(probe.violations).toEqual([]);
    expect(probe.fetches.some((f) => f.endpoint === '/bioportal/integrated-search')).toBe(true);

    // Part B: Multi-source scope selector in term mode (floating CL vs pinned CL)
    await page.evaluate(() => window.__cetpLab.stopWatch());
    await picker.evaluate(
      (el, pin) => {
        Object.assign(el, {
          selectionMode: 'term',
          fieldConstraints: undefined,
          sources: [
            { sourceSystem: 'bioportal', sourceAcronym: 'CL' },
            { sourceSystem: 'bioportal', sourceAcronym: 'CL', version: { id: pin } },
          ],
        });
      },
      CL_PINNED_VERSION,
    );
    await expect(picker.locator('.scope-selector select')).toBeVisible();
    await picker.locator('.scope-selector select').selectOption('1');
    await expect
      .poll(() =>
        page.evaluate((pin) =>
          window.__cetpLab
            .snapshot()
            .fetches.some(
              (f) =>
                f.endpoint === '/search' &&
                f.decodedMs !== null &&
                typeof f.sources?.[0]?.version === 'object' &&
                f.sources[0].version?.id === pin,
            ),
          CL_PINNED_VERSION,
        ),
      )
      .toBe(true);
    await waitForSettledTitles(page, 'epithelial cell');

    const pinnedFetches = (await getProbe(page)).fetches.filter(
      (f) => f.endpoint === '/search' && f.sources?.[0]?.version && typeof f.sources[0].version === 'object',
    );
    expect(pinnedFetches.length).toBeGreaterThanOrEqual(1);
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T07: pin change race (floating vs pinned search & interactive release stepping hierarchy)', async ({
    page,
  }) => {
    const floatingHeld = deferred();
    const releaseFloating = deferred();

    const { router } = await mountPicker(page, {
      mode: 'constraint',
      sources: [{ sourceSystem: 'bioportal', sourceAcronym: 'CL' }],
      override: async (ctx) => {
        if (ctx.endpoint === '/search') {
          const body = ctx.body as SearchRequestBody;
          const isFloating = !body.sources?.[0]?.version;
          if (body.query === 'epithelial cell' && isFloating) {
            floatingHeld.resolve();
            await releaseFloating.promise;
          }
        }
        return null;
      },
    });

    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');
    await input.fill('epithelial cell');
    await floatingHeld.promise;

    // Pin CL to historical release while floating search is still in flight
    await picker.evaluate((el, pin) => {
      (el as HTMLElement & { sources: unknown }).sources = [
        { sourceSystem: 'bioportal', sourceAcronym: 'CL', version: { id: pin } },
      ];
    }, CL_PINNED_VERSION);

    await waitForSettledTitles(page, 'epithelial cell');
    await picker.locator('#cetp-tab-branch').click();
    await rowheadFor(picker, 'epithelial cell').click();
    // Pinned historical CL has 410 descendants (vs 438 in latest!)
    await expect(picker.locator('.child').first()).toContainText('410 descendants');

    await page.evaluate(() => {
      window.__cetpLab.startWatch({
        mode: 'settled',
        expectedQuery: 'epithelial cell',
        forbiddenTitles: [],
        requiredTitles: ['epithelial cell'],
      });
    });
    releaseFloating.resolve();
    await page.evaluate(() => window.__cetpLab.nextFrames(10));
    await expect(picker.locator('.child').first()).toContainText('410 descendants');

    // Selecting must emit the exact pinned version hash
    await picker.locator('.child').first().click();
    await picker.locator('.selection-detail button.use').click();
    const probeA = await getProbe(page);
    expect(probeA.violations).toEqual([]);
    const sel = probeA.events.find((e) => e.name === 'selected')?.detail as { version?: { id?: string } };
    expect(sel?.version?.id).toBe(CL_PINNED_VERSION);

    // Part B: Interactive release history stepping on latest-only term CL_0009999
    router.setOverride(null);
    await page.evaluate(() => window.__cetpLab.stopWatch());
    await picker.evaluate((el) => {
      (el as HTMLElement & { sources: unknown }).sources = [];
    });
    await picker.locator('#cetp-tab-class').click();
    await input.fill('synthetic latest-only cell');
    await waitForSettledTitles(page, 'synthetic latest-only cell');
    await picker.locator('.rowhead').first().click();
    // Open release history for CL and step to 2025-11-15 (where CL_0009999 does not exist -> 404 -> unrecordable)
    await picker.locator('.child button.of').first().click();
    await picker.locator('.history button.release', { hasText: '2025-11-15' }).click();
    await expect(picker.locator('.chosen .blocked')).toBeVisible();
    await expect(picker.locator('.selection-detail button.use')).toBeDisabled();
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T08: late pagination response (page 2 of superseded query) never appends onto newer query', async ({
    page,
  }) => {
    const page2Started = deferred();
    const releasePage2 = deferred();

    const { router } = await mountPicker(page, {
      mode: 'constraint',
      override: async (ctx) => {
        if (ctx.endpoint === '/search') {
          const body = ctx.body as SearchRequestBody;
          if (body.query === 'cellular' && (body.offset ?? 0) > 0) {
            page2Started.resolve();
            await releasePage2.promise;
          }
        }
        return null;
      },
    });

    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');
    await input.fill('cellular');
    await waitForSettledTitles(page, 'cellular process');
    const initialCount = await picker.locator('.rowhead').count();
    expect(initialCount).toBe(25);

    // Scroll results panel to the bottom to trigger loadMore(page 2)
    await picker.locator('#cetp-results').evaluate((el) => {
      el.scrollTop = el.scrollHeight;
      el.dispatchEvent(new Event('scroll'));
    });
    await page2Started.promise;

    // While page 2 of "cellular" is in flight, switch query to "epithelial cell"
    await input.fill('epithelial cell');
    await waitForSettledTitles(page, 'epithelial cell');
    await expect(picker.locator('.rowhead')).toHaveCount(3);

    await page.evaluate(() => {
      window.__cetpLab.startWatch({
        mode: 'settled',
        expectedQuery: 'epithelial cell',
        forbiddenTitles: ['cellular process', 'cellular transport', 'cellular signaling'],
        requiredTitles: ['epithelial cell'],
        expectedBadges: { class: '3', branch: '2' },
      });
    });

    releasePage2.resolve();
    await page.evaluate(() => window.__cetpLab.nextFrames(10));
    await page.waitForTimeout(80);

    const probe = await getProbe(page);
    expect(probe.violations).toEqual([]);
    await expect(picker.locator('.rowhead')).toHaveCount(3);
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T09: cancellation (Escape preserves query cross-browser, rapid typing aborts superseded requests)', async ({
    page,
  }) => {
    const { router } = await mountPicker(page, {
      mode: 'constraint',
      override: async (ctx) => {
        if (ctx.endpoint === '/search' && (ctx.body as SearchRequestBody)?.query === 'cell') {
          return { delayMs: 220 };
        }
        return null;
      },
    });
    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');

    // Type "cell", let request dispatch, then quickly overwrite to "cellular" before "cell" completes
    await input.fill('cell');
    await expect
      .poll(() => page.evaluate(() => window.__cetpLab.snapshot().fetches.some((f) => f.query === 'cell')))
      .toBe(true);
    await input.fill('cellular');
    await waitForSettledTitles(page, 'cellular process');

    // Escape on search input emits cancelled and keeps query text uniformly in Chromium/Firefox/WebKit
    await input.focus();
    await page.keyboard.press('Escape');
    await expect(input).toHaveValue('cellular');

    const probe = await getProbe(page);
    expect(probe.events.filter((e) => e.name === 'cancelled')).toHaveLength(1);
    expect(probe.fetches.some((f) => f.query === 'cell' && f.aborted)).toBe(true);
    expect(probe.violations).toEqual([]);
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T10: exact identifier progression (partial vs complete CL:0000066), class+branch groups, and same-label ambiguity', async ({
    page,
  }) => {
    const { router } = await mountPicker(page, { mode: 'constraint' });
    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');

    // Partial identifier CL:00000 must NOT falsely return CL:0000066
    await input.fill('CL:00000');
    await expect(picker.locator('.working')).toHaveClass(/\bidle\b/);
    await expect(picker.locator('.rowhead')).toHaveCount(0);

    // Complete exact identifier CL:0000066 returns epithelial cell first, with CL native + UBERON imported
    await input.fill('CL:0000066');
    await waitForSettledTitles(page, 'epithelial cell');
    await expect(picker.locator('.rowhead .title')).toHaveText(['epithelial cell']);
    await picker.locator('.rowhead').first().click();
    await expect(picker.locator('.child .who')).toHaveText(['CL', 'UBERON']);
    await expect(picker.locator('.child').nth(1)).toContainText('imported');

    // Branches tab shows branch group with descendants (leaves excluded)
    await picker.locator('#cetp-tab-branch').click();
    await expect(picker.locator('.rowhead .title')).toHaveText(['epithelial cell']);
    await picker.locator('.rowhead').first().click();
    await expect(picker.locator('.child').first()).toContainText('438 descendants');

    // Paste full OBO IRI for T cell
    await picker.locator('#cetp-tab-class').click();
    await input.fill(`${OBO_BASE}CL_0000084`);
    await waitForSettledTitles(page, 'T cell');
    await expect(picker.locator('.rowhead .title')).toHaveText(['T cell']);

    // Same-label ambiguity across ontologies AND within-ontology twins ("cell" has 2 NCIT entries under distinct parents)
    await input.fill('cell');
    await waitForSettledTitles(page, 'cell');
    await expect(picker.locator('#cetp-tab-class .badge')).toHaveText('10,000+');
    await rowheadFor(picker, 'cell').click();
    await expect(picker.locator('.child .who')).toHaveText(['CL', 'GO', 'NCIT', 'NCIT', 'BTO']);
    await expect(picker.locator('.child').nth(2)).toContainText('Anatomic Structure');
    await expect(picker.locator('.child').nth(3)).toContainText('Device Component');
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T11: keyboard navigation & selection, trailing-space dedup, and telemetry opt-out', async ({ page }) => {
    const { router } = await mountPicker(page, { mode: 'constraint', disableTelemetry: true });
    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');

    // Type "epithelial cell" with realistic character typing
    await input.click();
    await input.pressSequentially('epithelial cell', { delay: 18 });
    await waitForSettledTitles(page, 'epithelial cell');

    const beforeSpace = (await getProbe(page)).fetches.filter((f) => f.endpoint === '/search').length;
    // Trailing space must NOT trigger an unexpected duplicate search request
    await input.press('Space');
    await page.waitForTimeout(340);
    const afterSpace = (await getProbe(page)).fetches.filter((f) => f.endpoint === '/search').length;
    expect(afterSpace).toBe(beforeSpace);

    // Keyboard tab navigation to Branches and back to Terms, then keyboard selection
    const classTab = picker.locator('#cetp-tab-class');
    await classTab.focus();
    await page.keyboard.press('ArrowRight');
    await expect(picker.locator('#cetp-tab-branch')).toBeFocused();
    await page.keyboard.press('Enter');
    await expect(picker.locator('#cetp-tab-branch')).toHaveAttribute('aria-selected', 'true');
    await page.keyboard.press('ArrowLeft');
    await page.keyboard.press('Enter');
    await expect(classTab).toHaveAttribute('aria-selected', 'true');

    // Expand group, mark CL child, activate Use this term via keyboard Enter
    const rowhead = rowheadFor(picker, 'epithelial cell');
    await rowhead.focus();
    await page.keyboard.press('Enter');
    const firstChildBtn = picker.locator('.child .opens').first();
    await firstChildBtn.focus();
    await page.keyboard.press('Enter');
    const useBtn = picker.locator('.selection-detail button.use');
    await expect(useBtn).toBeEnabled();
    await useBtn.focus();
    await page.keyboard.press('Enter');

    const probe = await getProbe(page);
    const selected = probe.events.filter((e) => e.name === 'selected');
    expect(selected).toHaveLength(1);
    expect(selected[0]!.detail).toMatchObject({
      type: 'class',
      sourceAcronym: 'CL',
      termIri: `${OBO_BASE}CL_0000066`,
      termLabel: 'epithelial cell',
    });
    expect(router.selectionTelemetryBodies).toEqual([]);
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T12: IME composition events (Escape while composing does not cancel; committed text settles cleanly)', async ({
    page,
  }) => {
    const { router } = await mountPicker(page, { mode: 'constraint' });
    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');
    await input.focus();

    // Simulate IME composition lifecycle inside the shadow input
    await input.evaluate((el) => {
      const target = el as HTMLInputElement;
      target.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true, composed: true, data: '' }));
      target.value = 'epi';
      target.dispatchEvent(new CompositionEvent('compositionupdate', { bubbles: true, composed: true, data: 'epi' }));
      target.dispatchEvent(
        new InputEvent('input', {
          bubbles: true,
          composed: true,
          inputType: 'insertCompositionText',
          data: 'epi',
          isComposing: true,
        }),
      );
      // Pressing Escape while composing should dismiss IME candidates, NOT cancel the picker!
      target.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, composed: true, cancelable: true, isComposing: true }),
      );
    });

    await page.waitForTimeout(60);
    expect((await getProbe(page)).events.filter((e) => e.name === 'cancelled')).toHaveLength(0);

    // Commit final composed string ("hámsejt" -> Hungarian synonym for epithelial cell, or "epithelial cell")
    await input.evaluate((el) => {
      const target = el as HTMLInputElement;
      target.value = 'hámsejt';
      target.dispatchEvent(
        new CompositionEvent('compositionend', { bubbles: true, composed: true, data: 'hámsejt' }),
      );
      target.dispatchEvent(
        new InputEvent('input', {
          bubbles: true,
          composed: true,
          inputType: 'insertCompositionText',
          data: 'hámsejt',
          isComposing: false,
        }),
      );
    });

    await waitForSettledTitles(page, 'epithelial cell');
    await expect(picker.locator('.chip.attached')).toContainText('hámsejt');
    expect((await getProbe(page)).events.filter((e) => e.name === 'cancelled')).toHaveLength(0);
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T13: errors (HTTP 500, HTTP 400 refusal, network failure, unavailable pin) and clean recovery', async ({
    page,
  }) => {
    let faultMode: 'none' | '500' | '400' | 'abort' = '500';
    const { router } = await mountPicker(page, {
      mode: 'constraint',
      override: (ctx) => {
        if (ctx.endpoint !== '/search') return null;
        if (faultMode === '500') return { status: 500, json: { message: 'Synthetic internal error' } };
        if (faultMode === '400') return { status: 400, json: { message: 'Synthetic query refusal' } };
        if (faultMode === 'abort') return { abort: 'failed' };
        return null;
      },
    });

    const picker = page.locator('cedar-embeddable-term-picker');
    const input = picker.locator('input[type=search]');

    // 1. HTTP 500
    await input.fill('cell');
    await expect(picker.locator('.notice')).toContainText('Synthetic internal error');
    await expect(picker.locator('.rowhead')).toHaveCount(0);

    // 2. HTTP 400 refusal
    faultMode = '400';
    await input.fill('cellu');
    await expect(picker.locator('.notice')).toContainText('Synthetic query refusal');

    // 3. Network failure
    faultMode = 'abort';
    await input.fill('cellular');
    await expect(picker.locator('.notice')).toBeVisible();

    // 4. Clean recovery on next edit
    faultMode = 'none';
    await input.fill('epithelial cell');
    await waitForSettledTitles(page, 'epithelial cell');
    await expect(picker.locator('.notice')).toHaveCount(0);

    // 5. Unavailable pinned release must render unavailable notice and never substitute latest
    await picker.evaluate((el) => {
      (el as HTMLElement & { sources: unknown }).sources = [
        { sourceSystem: 'bioportal', sourceAcronym: 'CL', version: { id: 'deadbeef'.repeat(8) } },
      ];
    });
    await expect(picker.locator('.notice')).toContainText('CL');
    await expect(picker.locator('.notice')).toContainText('versionNotHeld');
    await expect(picker.locator('.rowhead')).toHaveCount(0);
    expect(router.blockedExternalUrls).toEqual([]);
  });

  test('T14: all timing variants pass slow-first/fast-second race and failing control proves detector works', async ({
    page,
  }) => {
    // Every controlled experiment variant must preserve zero stale replacements
    for (const variant of ['debounce-150ms', 'debounce-75ms', 'adaptive'] as const) {
      const { probe, router } = await runSlowFirstFastSecondRace(page, variant, true);
      expect(router.blockedExternalUrls, `${variant} blocked external URLs`).toEqual([]);
      expect(probe.violations, `${variant} stale violations`).toEqual([]);
    }

    // Negative control: control-stale-bug MUST trigger our stale-response detector!
    const { probe: controlProbe, router: controlRouter } = await runSlowFirstFastSecondRace(
      page,
      'control-stale-bug',
      false,
    );
    expect(controlRouter.blockedExternalUrls).toEqual([]);
    expect(
      controlProbe.violations.length,
      'Failing stale-response control MUST be caught by the detector!',
    ).toBeGreaterThan(0);
    expect(controlProbe.violations.some((v) => v.code === 'LATE_STALE_REPLACEMENT')).toBe(true);
  });
});


test('a matching visible label cannot stand in for a different target IRI', async ({ browser, browserName }) => {
  const scenario = { ...BENCHMARK_SCENARIOS[0]!, targetIri: OBO_BASE + 'CL_9999999' };
  const trial = await runSingleTrial(browser, await serverFor('baseline-250ms'), browserName,
    'baseline-250ms', 'zero', scenario, 1, 0, createRng(1));
  expect(trial.status).toBe('failed');
  expect(trial.error).toContain(scenario.targetIri);
  expect(trial.firstUsefulMs).toBeNull();
});
