import { spawnSync } from 'node:child_process';
import { readFileSync, rmSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { LAB_ROOT, RESULTS_DIR, VARIANTS_DIR, ensureLabDirs, resolveNodeBin } from './config.ts';
import { verifyAssets } from './verify-assets.ts';
import { VARIANT_SPECS } from './variants.ts';
import type { JSONReport, JSONReportSuite } from '@playwright/test/reporter';
import { setupLocalLinks } from './setup-links.ts';

export function collectCases(suites: JSONReportSuite[]) {
  const cases = [];
  const stack = [...suites];
  while (stack.length) {
    const suite = stack.pop()!;
    stack.push(...(suite.suites ?? []));
    for (const spec of suite.specs ?? []) {
      for (const test of spec.tests) {
        const result = test.results.at(-1);
        cases.push({
          engine: test.projectName,
          title: spec.title,
          status: result?.status ?? 'missing',
          durationMs: result?.duration ?? 0,
          error: result?.error?.message,
        });
      }
    }
  }
  return cases;
}

export function runCorrectnessGate(): {
  readonly ok: boolean;
  readonly exitCode: number;
  readonly summaryPath: string;
} {
  ensureLabDirs();
  setupLocalLinks();

  verifyAssets(JSON.parse(readFileSync(join(VARIANTS_DIR, 'manifest.json'), 'utf8')), VARIANT_SPECS.map(v => v.id), VARIANTS_DIR);
  const nodeBin = resolveNodeBin();
  const pwCli = join(LAB_ROOT, 'node_modules', '@playwright', 'test', 'cli.js');
  const startedAt = new Date().toISOString();

  const rawPath = join(RESULTS_DIR, 'playwright-gate-raw.json');
  const summaryPath = join(RESULTS_DIR, 'correctness-gate.json');
  rmSync(rawPath, {force: true});
  rmSync(summaryPath, {force: true});
  const res = spawnSync(nodeBin, [pwCli, 'test', '--config', join(LAB_ROOT, 'playwright.config.ts')], {
    cwd: LAB_ROOT,
    stdio: 'inherit',
    env: process.env,
  });

  if (res.error) throw res.error;
  const raw = JSON.parse(readFileSync(rawPath, 'utf8')) as JSONReport;
  const cases = collectCases(raw.suites);
  const perEngine = Object.groupBy(cases, c => c.engine);
  const requested = (process.env.TYPING_LAB_ENGINES ?? 'chromium,firefox,webkit').split(',').map(s => s.trim());
  const complete = requested.every(engine => perEngine[engine]?.length) &&
    raw.stats.expected === cases.length && !raw.stats.skipped && !raw.stats.unexpected && !raw.stats.flaky;

  const totalPassed = cases.filter((c) => c.status === 'passed').length;
  const totalFailed = cases.filter((c) => c.status !== 'passed' && c.status !== 'skipped').length;
  const totalSkipped = cases.filter((c) => c.status === 'skipped').length;

  const summary = {
    schemaVersion: 1,
    startedAt,
    completedAt: new Date().toISOString(),
    exitCode: res.status ?? 1,
    passed: complete && res.status === 0 && totalFailed === 0 && totalSkipped === 0 && totalPassed > 0,
    totals: {
      total: cases.length,
      passed: totalPassed,
      failed: totalFailed,
      skipped: totalSkipped,
    },
    byEngine: Object.fromEntries(Object.entries(perEngine).map(([engine, rows]) => [engine, rows?.length])),
    cases,
  };

  writeFileSync(summaryPath, JSON.stringify(summary, null, 2) + '\n');
  return { ok: summary.passed, exitCode: summary.exitCode, summaryPath };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const result = runCorrectnessGate();
  if (!result.ok) {
    process.exit(result.exitCode || 1);
  }
}
