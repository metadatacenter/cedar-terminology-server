/**
 * Browser-side instrumentation injected via page.addInitScript / page.evaluate without touching term-picker source.
 *
 * Captures:
 * 1. Exact in-page monotonic timestamps (performance.now()) for fetch dispatch, decode, cancellations,
 *    in-flight overlap, obsolete responses, and simulated server/network headers.
 * 2. Continuous Shadow-DOM MutationObserver + requestAnimationFrame sampling to detect even single-frame
 *    transient stale results, wrong badges/counts, wrong sources/releases, and stale selectability.
 * 3. Explicit separation of intended retention of prior settled rows (non-selectable during refresh)
 *    from erroneous late replacements.
 */

export interface FetchCallRecord {
  readonly id: number;
  readonly endpoint: string;
  readonly method: string;
  readonly query: string | null;
  readonly offset: number;
  readonly types: readonly string[] | null;
  readonly sources: readonly { readonly sourceAcronym?: string; readonly version?: { readonly id?: string } | string }[] | null;
  readonly startMs: number;
  readonly responseMs: number | null;
  readonly decodedMs: number | null;
  readonly status: number | null;
  readonly ok: boolean | null;
  readonly aborted: boolean;
  readonly signalAbortedAtDecode: boolean;
  readonly bufferedStaleTransport: boolean;
  readonly error: string | null;
  readonly inFlightAtStart: number;
  readonly maxOverlap: number;
  readonly simServiceMs: number | null;
  readonly simNetworkMs: number | null;
  readonly responseQuery: string | null;
  readonly responseTerms: readonly {kind: string; source: string; system: string; iri: string; label: string}[];
  readonly responseSourceVersions: readonly { readonly system: string; readonly acronym: string; readonly versionId: string | null; readonly served: string }[];
}

export interface DomObservation {
  readonly atMs: number;
  readonly trigger: 'mutation' | 'raf' | 'manual';
  readonly inputValue: string;
  readonly activeTab: string | null;
  readonly working: boolean;
  readonly visibleTitles: readonly string[];
  readonly allTitles: readonly string[];
  readonly badges: Readonly<Record<string, string>>;
  readonly notices: readonly string[];
  readonly childSources: readonly { readonly acronym: string; readonly version: string; readonly pinned: boolean }[];
  readonly selectButtonDisabled: boolean | null;
  readonly selectedSummaryTitle: string | null;
}

export interface StaleViolation {
  readonly atMs: number;
  readonly code:
    | 'LATE_STALE_REPLACEMENT'
    | 'STALE_AFTER_CLEAR'
    | 'WRONG_BADGE_COUNT'
    | 'WRONG_SOURCE_OR_RELEASE'
    | 'STALE_SELECTABLE'
    | 'UNEXPECTED_EMPTY_FLICKER';
  readonly detail: string;
  readonly snapshot: DomObservation;
}

export interface EmittedEventRecord {
  readonly atMs: number;
  readonly name: 'selected' | 'constraintsSelected' | 'constraintsChanged' | 'cancelled' | 'diagnostic';
  readonly detail: unknown;
}

export interface ProbeSnapshot {
  readonly fetches: readonly FetchCallRecord[];
  readonly events: readonly EmittedEventRecord[];
  readonly violations: readonly StaleViolation[];
  readonly observationsCount: number;
  readonly lastObservation: DomObservation | null;
  readonly maxConcurrentInFlight: number;
}

export interface StaleWatchSpec {
  readonly mode: 'settled' | 'cleared';
  readonly expectedQuery: string;
  readonly forbiddenTitles: readonly string[];
  readonly requiredTitles?: readonly string[];
  readonly expectedBadges?: Readonly<Record<string, string>>;
  readonly forbiddenAcronyms?: readonly string[];
  readonly expectedVersionLabel?: string;
}

/**
 * Self-contained browser init script string. Must be plain ES2022 JS so it runs cleanly
 * inside Chromium, Firefox, and WebKit without external imports.
 */
export const IN_PAGE_PROBE_INIT_SCRIPT = `
(() => {
  if (window.__cetpLab) return;

  const fetches = [];
  const events = [];
  const violations = [];
  let observationsCount = 0;
  let lastObservation = null;
  let nextFetchId = 1;
  let activeInFlight = 0;
  let maxConcurrentInFlight = 0;
  let activeWatch = null;
  let observer = null;
  let rafRunning = false;
  let bufferedHoldConfig = null;
  const heldResolvers = [];

  const origFetch = window.fetch.bind(window);

  function safeParseJson(text) {
    if (typeof text !== 'string') return null;
    try { return JSON.parse(text); } catch { return null; }
  }

  function isVisibleInResults(node, root) {
    if (!node || !node.isConnected) return false;
    const style = window.getComputedStyle(node);
    if (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0) return false;
    const box = node.getBoundingClientRect();
    if (box.height <= 0 || box.width <= 0) return false;
    const clip = node.closest('#cetp-results')?.getBoundingClientRect();
    if (clip) {
      return box.bottom > clip.top && box.top < clip.bottom;
    }
    return box.bottom > 0 && box.top < window.innerHeight;
  }

  function captureDom(trigger) {
    const host = document.querySelector('cedar-embeddable-term-picker');
    const root = host?.shadowRoot;
    if (!root) return null;
    const input = root.querySelector('input[type=search]');
    const activeTabBtn = root.querySelector('[role="tab"][aria-selected="true"]');
    const activeTab = activeTabBtn ? activeTabBtn.id.replace('cetp-tab-', '') : null;
    const workingEl = root.querySelector('.working');
    const working = workingEl ? !workingEl.classList.contains('idle') : false;

    const titleNodes = [...root.querySelectorAll('.rowhead .title')];
    const allTitles = titleNodes.map((n) => (n.textContent ?? '').trim());
    const visibleTitles = titleNodes
      .filter((n) => isVisibleInResults(n, root))
      .map((n) => (n.textContent ?? '').trim());

    const badges = {};
    for (const tabBtn of root.querySelectorAll('[role="tab"]')) {
      const kind = tabBtn.id.replace('cetp-tab-', '');
      const badge = tabBtn.querySelector('.badge');
      if (badge) badges[kind] = (badge.textContent ?? '').trim();
    }

    const notices = [...root.querySelectorAll('.notice')].map((n) => (n.textContent ?? '').trim()).filter(Boolean);
    const childSources = [...root.querySelectorAll('.child')].map((child) => {
      const who = (child.querySelector('.who')?.textContent ?? '').trim();
      const verEl = child.querySelector('.version');
      const version = (verEl?.textContent ?? '').trim();
      const pinned = Boolean(verEl?.classList.contains('pinned'));
      return { acronym: who, version, pinned };
    });

    const useBtn = root.querySelector('.selection-detail button.use');
    const selectButtonDisabled = useBtn ? Boolean(useBtn.disabled) : null;
    const selectedSummaryTitle = root.querySelector('.chosen .phrase strong')?.textContent?.trim() ?? null;

    const snap = {
      atMs: performance.now(),
      trigger,
      inputValue: input ? input.value : '',
      activeTab,
      working,
      visibleTitles,
      allTitles,
      badges,
      notices,
      childSources,
      selectButtonDisabled,
      selectedSummaryTitle,
    };
    observationsCount++;
    lastObservation = snap;
    checkWatch(snap);
    return snap;
  }

  function recordViolation(code, detail, snapshot) {
    const prev = violations[violations.length - 1];
    if (prev && prev.code === code && prev.detail === detail) return;
    violations.push({ atMs: snapshot.atMs, code, detail, snapshot });
  }

  function checkWatch(snap) {
    if (!activeWatch) return;
    const w = activeWatch;
    const lowerAll = snap.allTitles.map((t) => t.toLowerCase());

    if (w.mode === 'cleared') {
      if (snap.allTitles.length > 0 || Object.keys(snap.badges).length > 0) {
        recordViolation(
          'STALE_AFTER_CLEAR',
          'Results or badges reappeared after clear: titles=' + JSON.stringify(snap.allTitles) + ' badges=' + JSON.stringify(snap.badges),
          snap,
        );
      }
      return;
    }

    for (const forbidden of w.forbiddenTitles || []) {
      const fl = forbidden.toLowerCase();
      if (lowerAll.includes(fl)) {
        recordViolation(
          'LATE_STALE_REPLACEMENT',
          'Forbidden stale title "' + forbidden + '" appeared while settled on "' + w.expectedQuery + '"',
          snap,
        );
      }
    }

    if (w.requiredTitles && w.requiredTitles.length > 0) {
      for (const req of w.requiredTitles) {
        if (!lowerAll.includes(req.toLowerCase())) {
          recordViolation(
            'LATE_STALE_REPLACEMENT',
            'Required current title "' + req + '" disappeared (got ' + JSON.stringify(snap.allTitles) + ')',
            snap,
          );
        }
      }
    }

    if (w.expectedBadges) {
      for (const [tab, expectedText] of Object.entries(w.expectedBadges)) {
        if (snap.badges[tab] !== expectedText) {
          recordViolation(
            'WRONG_BADGE_COUNT',
            'Badge mismatch on ' + tab + ': expected "' + expectedText + '", saw "' + (snap.badges[tab] ?? '<absent>') + '"',
            snap,
          );
        }
      }
    }

    if (w.forbiddenAcronyms && w.forbiddenAcronyms.length > 0) {
      for (const child of snap.childSources) {
        if (w.forbiddenAcronyms.includes(child.acronym)) {
          recordViolation(
            'WRONG_SOURCE_OR_RELEASE',
            'Forbidden source acronym "' + child.acronym + '" became visible in child rows',
            snap,
          );
        }
      }
    }
  }

  window.fetch = async (input, init) => {
    const urlStr = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
    let endpoint = urlStr;
    try { endpoint = new URL(urlStr, window.location.origin).pathname; } catch {}
    const method = (init?.method ?? 'GET').toUpperCase();
    const parsedBody = safeParseJson(init?.body);
    const query = typeof parsedBody?.query === 'string'
      ? parsedBody.query
      : typeof parsedBody?.inputText === 'string'
        ? parsedBody.inputText
        : null;

    const shouldBufferStale = Boolean(
      bufferedHoldConfig &&
      endpoint === bufferedHoldConfig.endpoint &&
      query === bufferedHoldConfig.matchQuery &&
      !bufferedHoldConfig.used,
    );
    if (shouldBufferStale) bufferedHoldConfig.used = true;

    activeInFlight++;
    if (activeInFlight > maxConcurrentInFlight) maxConcurrentInFlight = activeInFlight;

    const call = {
      id: nextFetchId++,
      endpoint,
      method,
      query,
      offset: typeof parsedBody?.offset === 'number' ? parsedBody.offset : 0,
      types: Array.isArray(parsedBody?.types) ? parsedBody.types : null,
      sources: Array.isArray(parsedBody?.sources) ? parsedBody.sources : null,
      startMs: performance.now(),
      responseMs: null,
      decodedMs: null,
      status: null,
      ok: null,
      aborted: false,
      signalAbortedAtDecode: false,
      bufferedStaleTransport: shouldBufferStale,
      error: null,
      inFlightAtStart: activeInFlight,
      maxOverlap: activeInFlight,
      simServiceMs: null,
      simNetworkMs: null,
      responseQuery: null,
      responseSourceVersions: [],
      responseTerms: [],
    };
    fetches.push(call);

    // Update maxOverlap for all currently active calls
    for (const other of fetches) {
      if (other.decodedMs === null && !other.aborted && other.error === null && activeInFlight > other.maxOverlap) {
        other.maxOverlap = activeInFlight;
      }
    }

    const origSignal = init?.signal;
    const effectiveInit = shouldBufferStale ? { ...init, signal: undefined } : init;

    try {
      const response = await origFetch(input, effectiveInit);
      call.responseMs = performance.now();
      call.status = response.status;
      call.ok = response.ok;
      const simSrv = response.headers.get('X-Sim-Service-Ms');
      const simNet = response.headers.get('X-Sim-Network-Ms');
      if (simSrv !== null) call.simServiceMs = Number(simSrv);
      if (simNet !== null) call.simNetworkMs = Number(simNet);

      const origJson = response.json.bind(response);
      response.json = async () => {
        const data = await origJson();
        if (shouldBufferStale) {
          await new Promise((resolveHold) => {
            heldResolvers.push(resolveHold);
          });
        }
        call.decodedMs = performance.now();
        call.signalAbortedAtDecode = Boolean(origSignal?.aborted);
        if (data && typeof data === 'object') {
          if (typeof data.query === 'string') call.responseQuery = data.query;
          for (const kind of ['class', 'branch']) {
            for (const hit of data.results?.[kind]?.collection ?? []) {
              call.responseTerms.push({
                kind, system: hit.sourceSystem, source: hit.sourceAcronym,
                iri: kind === 'branch' ? hit.termBaseIri : hit.termIri,
                label: kind === 'branch' ? hit.termBaseLabel : hit.termLabel,
              });
            }
          }
          if (Array.isArray(data.sources)) {
            call.responseSourceVersions = data.sources.map((s) => ({
              system: String(s.sourceSystem),
              acronym: String(s.sourceAcronym ?? ''),
              versionId: s.version?.id ? String(s.version.id) : null,
              served: String(s.served ?? ''),
            }));
          }
        }
        return data;
      };
      return response;
    } catch (err) {
      call.aborted = Boolean(origSignal?.aborted || (err && err.name === 'AbortError'));
      call.error = err ? String(err.message ?? err) : 'fetch error';
      throw err;
    } finally {
      activeInFlight = Math.max(0, activeInFlight - 1);
    }
  };

  function startRafLoop() {
    if (rafRunning) return;
    rafRunning = true;
    const step = () => {
      if (!rafRunning) return;
      if (activeWatch) captureDom('raf');
      requestAnimationFrame(step);
    };
    requestAnimationFrame(step);
  }

  function attachToPicker() {
    const host = document.querySelector('cedar-embeddable-term-picker');
    if (!host || !host.shadowRoot) return false;
    if (!host.__cetpLabAttached) {
      host.__cetpLabAttached = true;
      for (const eventName of ['selected', 'constraintsSelected', 'constraintsChanged', 'cancelled', 'diagnostic']) {
        host.addEventListener(eventName, (ev) => {
          events.push({
            atMs: performance.now(),
            name: eventName,
            detail: ev instanceof CustomEvent ? ev.detail : null,
          });
        });
      }
      observer = new MutationObserver(() => {
        captureDom('mutation');
      });
      observer.observe(host.shadowRoot, {
        childList: true,
        subtree: true,
        characterData: true,
        attributes: true,
      });
      startRafLoop();
    }
    return true;
  }

  window.__cetpLab = {
    attach: attachToPicker,
    capture: () => captureDom('manual'),
    startWatch: (spec) => {
      activeWatch = spec;
      captureDom('manual');
    },
    stopWatch: () => {
      activeWatch = null;
    },
    armBufferedStaleTransport: (endpoint, matchQuery) => {
      bufferedHoldConfig = { endpoint, matchQuery, used: false };
    },
    releaseBufferedStaleTransports: () => {
      const count = heldResolvers.length;
      while (heldResolvers.length > 0) {
        const fn = heldResolvers.shift();
        fn();
      }
      bufferedHoldConfig = null;
      return count;
    },
    bufferedCount: () => heldResolvers.length,
    recordStaleSelectableViolation: (detail) => {
      const snap = captureDom('manual');
      if (snap) recordViolation('STALE_SELECTABLE', detail, snap);
    },
    resetLogs: () => {
      fetches.length = 0;
      events.length = 0;
      violations.length = 0;
      observationsCount = 0;
      maxConcurrentInFlight = activeInFlight;
      activeWatch = null;
    },
    snapshot: () => ({
      fetches: fetches.map((f) => ({ ...f })),
      events: events.map((e) => ({ ...e })),
      violations: violations.map((v) => ({ ...v })),
      observationsCount,
      lastObservation,
      maxConcurrentInFlight,
    }),
    now: () => performance.now(),
    nextFrames: async (count = 1) => {
      let last = performance.now();
      for (let i = 0; i < count; i++) {
        last = await new Promise((r) => requestAnimationFrame(() => r(performance.now())));
      }
      return last;
    },
  };
})();
`;
