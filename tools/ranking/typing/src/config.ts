import { existsSync, mkdirSync } from 'node:fs';
import { homedir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export const LAB_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const VARIANTS_DIR = join(LAB_ROOT, 'variants');
export const RESULTS_DIR = join(LAB_ROOT, 'results');
export const FIREFOX_HOME = join(LAB_ROOT, '.firefox-home');

/**
 * Resolves the read-only CEVCD/CETP checkout path without baking machine-specific paths into source.
 * Precedence: CEVCD_CHECKOUT / CETP_CHECKOUT env -> $CEDAR_HOME/cedar-embeddable-value-constraint-designer
 * -> ~/CEDAR/cedar-embeddable-value-constraint-designer.
 */
export function resolveCetpCheckout(): string {
  const candidates: string[] = [];
  const explicit = process.env['CEVCD_CHECKOUT'] || process.env['CETP_CHECKOUT'];
  if (explicit) {
    const dir = resolve(explicit);
    if (!existsSync(join(dir, 'src/app/cedar-embeddable-term-picker.ts'))) {
      throw new Error('Invalid CEVCD_CHECKOUT/CETP_CHECKOUT');
    }
    return dir;
  }
  if (process.env['CEDAR_HOME']) {
    candidates.push(join(resolve(process.env['CEDAR_HOME']), 'cedar-embeddable-value-constraint-designer'));
  }
  candidates.push(join(homedir(), 'CEDAR', 'cedar-embeddable-value-constraint-designer'));

  for (const candidate of candidates) {
    if (existsSync(join(candidate, 'src', 'app', 'cedar-embeddable-term-picker.ts'))) {
      return candidate;
    }
  }
  throw new Error(
    `Could not locate read-only cedar-embeddable-value-constraint-designer checkout. Set CEVCD_CHECKOUT or CEDAR_HOME. Tried: ${candidates.join(', ')}`,
  );
}

/**
 * Resolves the read-only cedar-terminology-server checkout (used only for metadata/provenance).
 */
export function resolveTerminologyServerCheckout(): string | null {
  const candidates: string[] = [];
  if (process.env['CEDAR_TERMINOLOGY_SERVER']) {
    candidates.push(resolve(process.env['CEDAR_TERMINOLOGY_SERVER']));
  }
  if (process.env['CEDAR_HOME']) {
    candidates.push(join(resolve(process.env['CEDAR_HOME']), 'cedar-terminology-server'));
  }
  candidates.push(join(homedir(), 'CEDAR', 'cedar-terminology-server'));
  for (const candidate of candidates) {
    if (existsSync(join(candidate, 'tools', 'ranking', 'picker-latency.mjs'))) {
      return candidate;
    }
  }
  return null;
}

/**
 * Resolves the Node 24 binary matching CETP's .nvmrc when available, falling back to process.execPath.
 */
export function resolveNodeBin(): string {
  if (process.env['CETP_NODE_BIN'] && existsSync(process.env['CETP_NODE_BIN'])) {
    return process.env['CETP_NODE_BIN'];
  }
  const brewNode24 = '/opt/homebrew/opt/node@24/bin/node';
  if (existsSync(brewNode24)) {
    return brewNode24;
  }
  return process.execPath;
}

export function ensureLabDirs(): void {
  mkdirSync(VARIANTS_DIR, { recursive: true });
  mkdirSync(RESULTS_DIR, { recursive: true });
  mkdirSync(FIREFOX_HOME, { recursive: true });
}

export type BrowserEngine = 'chromium' | 'firefox' | 'webkit';
export const ALL_ENGINES: readonly BrowserEngine[] = ['chromium', 'firefox', 'webkit'];

export function firefoxLaunchOptions(): { env?: Record<string, string> } {
  ensureLabDirs();
  if (process.platform === 'darwin') {
    const env: Record<string, string> = {};
    for (const [k, v] of Object.entries(process.env)) {
      if (v !== undefined) env[k] = v;
    }
    env['CFFIXED_USER_HOME'] = FIREFOX_HOME;
    return { env };
  }
  return {};
}
