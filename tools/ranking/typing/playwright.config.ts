import { defineConfig } from '@playwright/test';
import { join } from 'node:path';
import {
  ALL_ENGINES,
  type BrowserEngine,
  LAB_ROOT,
  RESULTS_DIR,
  ensureLabDirs,
  firefoxLaunchOptions,
} from './src/config.ts';

ensureLabDirs();

const requestedEngines = process.env['TYPING_LAB_ENGINES']
  ? (process.env['TYPING_LAB_ENGINES'].split(',').map((s) => s.trim()).filter(Boolean) as BrowserEngine[])
  : [...ALL_ENGINES];

const workers = Number(process.env['TYPING_LAB_WORKERS'] ?? '2');

export default defineConfig({
  testDir: './tests/browser',
  fullyParallel: false,
  workers: Number.isInteger(workers) && workers > 0 ? workers : 2,
  retries: 0,
  timeout: 45_000,
  expect: { timeout: 10_000 },
  outputDir: join(LAB_ROOT, '.playwright-artifacts'),
  reporter: [
    ['list'],
    ['json', { outputFile: join(RESULTS_DIR, 'playwright-gate-raw.json') }],
  ],
  use: {
    viewport: { width: 1280, height: 800 },
    locale: 'en-US',
    screenshot: 'off',
    trace: 'off',
    video: 'off',
  },
  projects: requestedEngines.map((browserName) => ({
    name: browserName,
    use: {
      browserName,
      ...(browserName === 'firefox' ? { launchOptions: firefoxLaunchOptions() } : {}),
    },
  })),
});
