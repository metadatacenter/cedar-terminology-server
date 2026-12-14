import { createServer, type Server } from 'node:http';
import { readFileSync } from 'node:fs';
import { extname, join, normalize, resolve } from 'node:path';
import type { Page, Route } from '@playwright/test';
import {
  type SearchRequestBody,
  exactIris,
  executeSyntheticHierarchy,
  executeSyntheticIntegratedSearch,
  executeSyntheticPropertySearch,
  executeSyntheticSearch,
} from './synthetic-corpus.ts';
import { createRng, type SeededRng } from './prng.ts';

export type DelayProfileId = 'zero' | 'fast-local' | 'realistic-corpus';

export interface DelaySample {
  readonly serviceMs: number;
  readonly networkMs: number;
}

export interface NetworkRequestLog {
  readonly seq: number;
  readonly endpoint: string;
  readonly method: string;
  readonly url: string;
  readonly body: unknown;
  readonly startedAt: number;
  readonly fulfilledAt?: number;
  readonly status?: number;
  readonly simulatedServiceMs: number;
  readonly simulatedNetworkMs: number;
  readonly blockedExternal: boolean;
  readonly abortedByClient?: boolean;
}

export interface RouteOverrideContext {
  readonly seq: number;
  readonly endpoint: string;
  readonly url: URL;
  readonly body: unknown;
  readonly defaultReply: () => { readonly status: number; readonly json: unknown };
}

export type RouteOverride = (
  ctx: RouteOverrideContext,
) => Promise<{ readonly status?: number; readonly json?: unknown; readonly abort?: string; readonly delayMs?: number } | null> | { readonly status?: number; readonly json?: unknown; readonly abort?: string; readonly delayMs?: number } | null;

const MIME_TYPES: Record<string, string> = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.ico': 'image/x-icon',
};

export interface StaticVariantServer {
  readonly origin: string;
  readonly port: number;
  close(): Promise<void>;
}

/**
 * Serves ONLY the 4 compiled static assets from a variant's browser/ directory over 127.0.0.1
 * on an OS-assigned ephemeral port. Strips the development host's default `query="disease"` so
 * tests start with a clean empty search box unless explicitly requested.
 */
export async function startVariantStaticServer(browserDir: string): Promise<StaticVariantServer> {
  const root = resolve(browserDir);
  const cache = new Map<string, { readonly contentType: string; readonly body: Buffer }>();
  for (const name of ['index.html', 'styles.css', 'main.js', 'favicon.ico']) {
    const raw = readFileSync(join(root, name));
    const body =
      name === 'index.html' ? Buffer.from(raw.toString('utf8').replace('query="disease"', 'query=""'), 'utf8') : raw;
    cache.set(`/${name}`, { contentType: MIME_TYPES[extname(name)] ?? 'application/octet-stream', body });
  }

  const server: Server = createServer((req, res) => {
    const pathname = normalize(new URL(req.url ?? '/', 'http://127.0.0.1').pathname);
    const key = pathname === '/' ? '/index.html' : pathname;
    const asset = cache.get(key);
    if (!asset || req.method !== 'GET') {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('not found');
      return;
    }
    res.writeHead(200, {
      'Content-Type': asset.contentType,
      'Cache-Control': 'no-store',
    });
    res.end(asset.body);
  });

  await new Promise<void>((resolveListen, rejectListen) => {
    server.once('error', rejectListen);
    server.listen(0, '127.0.0.1', () => resolveListen());
  });

  const addr = server.address();
  if (!addr || typeof addr === 'string') {
    throw new Error('Failed to bind ephemeral 127.0.0.1 static server');
  }

  return {
    origin: `http://127.0.0.1:${addr.port}`,
    port: addr.port,
    close: () =>
      new Promise<void>((resolveClose, rejectClose) => {
        server.close((err) => (err ? rejectClose(err) : resolveClose()));
      }),
  };
}

/**
 * Deterministic synthetic service + network latency model.
 * Separates simulated backend service execution time from simulated network RTT so benchmark
 * reports can decompose browser overhead, network RTT, and simulated service cost.
 */
export function computeSimulatedDelay(
  profile: DelayProfileId,
  endpoint: string,
  body: unknown,
  rng?: SeededRng,
): DelaySample {
  if (profile === 'zero') {
    return { serviceMs: 0, networkMs: 0 };
  }

  const jitter = (base: number): number => {
    if (!rng || base <= 0) return base;
    const factor = 0.92 + rng.next() * 0.16; // deterministic +-8%
    return Math.round(base * factor * 10) / 10;
  };

  if (endpoint === '/properties/search') {
    return profile === 'fast-local'
      ? { serviceMs: jitter(10), networkMs: jitter(4) }
      : { serviceMs: jitter(20), networkMs: jitter(18) };
  }

  if (endpoint === '/search/hierarchy') {
    return profile === 'fast-local'
      ? { serviceMs: jitter(14), networkMs: jitter(4) }
      : { serviceMs: jitter(28), networkMs: jitter(18) };
  }

  const req = (body ?? {}) as SearchRequestBody;
  const query = (req.query ?? '').trim();
  const sources = req.sources ?? [];
  const scoped = sources.length > 0;
  const pinned = sources.some((s) => typeof s.version === 'object' && typeof s.version?.id === 'string');
  const isExactId = exactIris(query).length > 0;

  if (profile === 'fast-local') {
    const networkMs = jitter(4);
    if (isExactId) return { serviceMs: jitter(scoped ? 18 : 26), networkMs };
    if (pinned) return { serviceMs: jitter(28), networkMs };
    if (scoped) return { serviceMs: jitter(22), networkMs };
    if (query.length <= 3) return { serviceMs: jitter(155), networkMs };
    if (query.length === 4) return { serviceMs: jitter(115), networkMs };
    if (query.length <= 6) return { serviceMs: jitter(62), networkMs };
    return { serviceMs: jitter(45), networkMs };
  }

  // realistic-corpus: calibrated to CEDAR's documented local index timings (see TERMINOLOGY-ROADMAP.md
  // and cedar-embeddable-term-picker.ts comments) with modest simulated LAN/TLS RTT.
  const networkMs = jitter(18);
  if (isExactId) return { serviceMs: jitter(pinned ? 28 : scoped ? 22 : 42), networkMs };
  if (pinned) return { serviceMs: jitter(45), networkMs };
  if (scoped) return { serviceMs: jitter(34), networkMs };
  if (query.length <= 3) return { serviceMs: jitter(420), networkMs };
  if (query.length === 4) return { serviceMs: jitter(280), networkMs };
  if (query.length <= 6) return { serviceMs: jitter(145), networkMs };
  return { serviceMs: jitter(95), networkMs };
}

function sleep(ms: number): Promise<void> {
  if (ms <= 0) return Promise.resolve();
  return new Promise((resolveSleep) => setTimeout(resolveSleep, ms));
}

export interface AttachedSyntheticRouter {
  readonly requests: NetworkRequestLog[];
  readonly blockedExternalUrls: string[];
  readonly selectionTelemetryBodies: unknown[];
  setOverride(override: RouteOverride | null): void;
  setDelayProfile(profile: DelayProfileId): void;
  clearLogs(): void;
}

/**
 * Installs deterministic Playwright routing on `page`:
 * - Permits ONLY `allowedOrigin` loopback traffic; aborts and records ANY other origin.
 * - Lets static GET assets pass through to our isolated loopback server.
 * - Answers all terminology endpoints synthetically with schema-faithful responses and
 *   controlled service/network delays (propagated via X-Sim-Service-Ms / X-Sim-Network-Ms headers).
 */
export async function attachSyntheticRouter(
  page: Page,
  allowedOrigin: string,
  options: {
    readonly delayProfile?: DelayProfileId;
    readonly rng?: SeededRng;
    readonly override?: RouteOverride | null;
  } = {},
): Promise<AttachedSyntheticRouter> {
  const requests: NetworkRequestLog[] = [];
  const blockedExternalUrls: string[] = [];
  const selectionTelemetryBodies: unknown[] = [];
  let delayProfile: DelayProfileId = options.delayProfile ?? 'zero';
  let override: RouteOverride | null = options.override ?? null;
  let seqCounter = 0;

  await page.route('**/*', async (route: Route) => {
    const req = route.request();
    const url = new URL(req.url());

    // Strict network isolation: block anything outside our ephemeral loopback origin
    if (url.origin !== allowedOrigin) {
      blockedExternalUrls.push(req.url());
      requests.push({
        seq: ++seqCounter,
        endpoint: url.pathname,
        method: req.method(),
        url: req.url(),
        body: null,
        startedAt: Date.now(),
        simulatedServiceMs: 0,
        simulatedNetworkMs: 0,
        blockedExternal: true,
      });
      await route.abort('blockedbyclient');
      return;
    }

    // Let static assets hit our local ephemeral loopback server
    if (
      req.method() === 'GET' &&
      (url.pathname === '/' ||
        url.pathname === '/index.html' ||
        url.pathname === '/main.js' ||
        url.pathname === '/styles.css' ||
        url.pathname === '/favicon.ico')
    ) {
      await route.continue();
      return;
    }

    const seq = ++seqCounter;
    const startedAt = Date.now();
    const postBody = req.method() === 'POST' ? safePostJson(req) : null;

    if (url.pathname === '/search/selections' && req.method() === 'POST') {
      selectionTelemetryBodies.push(postBody);
      requests.push({
        seq,
        endpoint: '/search/selections',
        method: 'POST',
        url: req.url(),
        body: postBody,
        startedAt,
        fulfilledAt: Date.now(),
        status: 202,
        simulatedServiceMs: 0,
        simulatedNetworkMs: 0,
        blockedExternal: false,
      });
      await route.fulfill({ status: 202, contentType: 'application/json', body: JSON.stringify({ accepted: true, queued: true }) });
      return;
    }

    const defaultReply = (): { readonly status: number; readonly json: unknown } => {
      if (url.pathname === '/search' && req.method() === 'POST') {
        return executeSyntheticSearch((postBody ?? {}) as SearchRequestBody);
      }
      if (url.pathname === '/search/hierarchy' && req.method() === 'GET') {
        return executeSyntheticHierarchy(url.searchParams);
      }
      if (url.pathname === '/properties/search' && req.method() === 'POST') {
        return executeSyntheticPropertySearch((postBody ?? {}) as { query?: string; limit?: number; offset?: number });
      }
      if (url.pathname === '/properties/versions' && req.method() === 'GET') {
        return { status: 200, json: [] };
      }
      if (url.pathname === '/bioportal/integrated-search' && req.method() === 'POST') {
        return executeSyntheticIntegratedSearch((postBody ?? {}) as Record<string, unknown>);
      }
      return { status: 404, json: { message: `Unhandled synthetic endpoint ${req.method()} ${url.pathname}` } };
    };

    // Matching requests across variants must incur the same synthetic cost even when a
    // faster variant has already dispatched additional intermediate searches.
    const requestRng = options.rng && createRng([options.rng.seed, url.pathname, JSON.stringify(postBody)].join('|'));
    const delay = computeSimulatedDelay(delayProfile, url.pathname, postBody, requestRng);
    let customDelay = delay.serviceMs + delay.networkMs;
    let simServiceMs = delay.serviceMs;
    let simNetworkMs = delay.networkMs;

    const logEntry: {
      seq: number;
      endpoint: string;
      method: string;
      url: string;
      body: unknown;
      startedAt: number;
      fulfilledAt?: number;
      status?: number;
      simulatedServiceMs: number;
      simulatedNetworkMs: number;
      blockedExternal: boolean;
      abortedByClient?: boolean;
    } = {
      seq,
      endpoint: url.pathname,
      method: req.method(),
      url: req.url(),
      body: postBody,
      startedAt,
      simulatedServiceMs: simServiceMs,
      simulatedNetworkMs: simNetworkMs,
      blockedExternal: false,
    };
    requests.push(logEntry);

    try {
      let reply: { readonly status: number; readonly json: unknown } | null = null;
      if (override) {
        const over = await override({ seq, endpoint: url.pathname, url, body: postBody, defaultReply });
        if (over) {
          if (over.abort) {
            logEntry.fulfilledAt = Date.now();
            await route.abort(over.abort as Parameters<Route['abort']>[0]);
            return;
          }
          if (typeof over.delayMs === 'number') {
            customDelay = over.delayMs;
            simServiceMs = over.delayMs;
            simNetworkMs = 0;
            logEntry.simulatedServiceMs = simServiceMs;
            logEntry.simulatedNetworkMs = simNetworkMs;
          }
          const base = defaultReply();
          reply = {
            status: over.status ?? base.status,
            json: over.json !== undefined ? over.json : base.json,
          };
        }
      }

      if (customDelay > 0) {
        await sleep(customDelay);
      }

      const finalReply = reply ?? defaultReply();
      logEntry.status = finalReply.status;
      logEntry.fulfilledAt = Date.now();

      await route.fulfill({
        status: finalReply.status,
        contentType: 'application/json; charset=utf-8',
        headers: {
          'Cache-Control': 'no-store',
          'X-Sim-Service-Ms': String(simServiceMs),
          'X-Sim-Network-Ms': String(simNetworkMs),
        },
        body: JSON.stringify(finalReply.json),
      });
    } catch {
      // Request may have been aborted by client/page close while delayed
      logEntry.abortedByClient = true;
      logEntry.fulfilledAt = Date.now();
    }
  });

  return {
    requests,
    blockedExternalUrls,
    selectionTelemetryBodies,
    setOverride(next) {
      override = next;
    },
    setDelayProfile(next) {
      delayProfile = next;
    },
    clearLogs() {
      requests.length = 0;
      blockedExternalUrls.length = 0;
      selectionTelemetryBodies.length = 0;
    },
  };
}

function safePostJson(req: ReturnType<Route['request']>): unknown {
  try {
    return req.postDataJSON();
  } catch {
    return req.postData();
  }
}
