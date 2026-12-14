/**
 * Statistical summaries for typing latency and request amplification trials.
 * Failures and timeouts are ALWAYS retained in denominators of attainment rates.
 */

export interface PercentileStats {
  readonly count: number;
  readonly min: number | null;
  readonly p50: number | null;
  readonly p95: number | null;
  readonly max: number | null;
  readonly mean: number | null;
}

export function round1(value: number): number {
  return Math.round(value * 10) / 10;
}

export function round3(value: number): number {
  return Math.round(value * 1000) / 1000;
}

/**
 * Nearest-rank percentile on a finite sample (matching tools/ranking/picker-latency.mjs).
 */
export function percentile(values: readonly number[], p: number): number | null {
  if (values.length === 0) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const idx = Math.max(0, Math.min(sorted.length - 1, Math.ceil(sorted.length * p) - 1));
  return round1(sorted[idx]!);
}

export function summarizeMetric(values: readonly number[]): PercentileStats {
  const finite = values.filter((v) => Number.isFinite(v));
  if (finite.length === 0) {
    return { count: 0, min: null, p50: null, p95: null, max: null, mean: null };
  }
  const sorted = [...finite].sort((a, b) => a - b);
  const sum = sorted.reduce((acc, v) => acc + v, 0);
  return {
    count: sorted.length,
    min: round1(sorted[0]!),
    p50: percentile(sorted, 0.5),
    p95: percentile(sorted, 0.95),
    max: round1(sorted[sorted.length - 1]!),
    mean: round1(sum / sorted.length),
  };
}

export interface TrialRecord {
  readonly trialId: number;
  readonly cycle: number;
  readonly engine: string;
  readonly variant: string;
  readonly delayProfile: string;
  readonly scenarioId: string;
  readonly query: string;
  readonly scope: 'all' | 'source' | 'pinned';
  readonly kind: 'class' | 'branch';
  readonly status: 'ok' | 'failed' | 'timeout';
  readonly error?: string;
  readonly editsCount: number;
  readonly requestsTotal: number;
  readonly requestsPerEdit: number;
  readonly requestsPerFinishedQuery: number;
  readonly cancellations: number;
  readonly maxInFlightOverlap: number;
  readonly hadInFlightOverlap: boolean;
  readonly maxServerInFlightOverlap: number;
  readonly hadServerInFlightOverlap: boolean;
  readonly obsoleteResponses: number;
  readonly staleViolations: number;
  readonly inputToDispatchMs: number | null;
  readonly simulatedServiceMs: number | null;
  readonly simulatedNetworkMs: number | null;
  readonly observedFetchAndDecodeMs: number | null;
  readonly firstUsefulMs: number | null;
  readonly fullPageMs: number | null;
  readonly browserOverheadFirstMs: number | null;
  readonly browserOverheadFullMs: number | null;
  readonly browserOverheadExDebounceFirstMs: number | null;
  readonly clientFetchOverheadMs: number | null;
  readonly renderToFirstMs: number | null;
  readonly renderToFullMs: number | null;
  readonly totalSimulatedServiceWorkMs: number;
}

export interface GroupSummary {
  readonly sampleSize: number;
  readonly okCount: number;
  readonly failedCount: number;
  readonly timeoutCount: number;
  readonly staleViolationTrials: number;
  readonly within250msFirstCount: number;
  readonly within250msFirstRate: number;
  readonly within500msFullCount: number;
  readonly within500msFullRate: number;
  readonly inputToDispatchMs: PercentileStats;
  readonly simulatedServiceMs: PercentileStats;
  readonly simulatedNetworkMs: PercentileStats;
  readonly observedFetchAndDecodeMs: PercentileStats;
  readonly firstUsefulMs: PercentileStats;
  readonly fullPageMs: PercentileStats;
  readonly browserOverheadFirstMs: PercentileStats;
  readonly browserOverheadFullMs: PercentileStats;
  readonly browserOverheadExDebounceFirstMs: PercentileStats;
  readonly clientFetchOverheadMs: PercentileStats;
  readonly renderToFirstMs: PercentileStats;
  readonly renderToFullMs: PercentileStats;
  readonly requestsPerFinishedQueryMean: number | null;
  readonly requestsPerFinishedQueryP95: number | null;
  readonly requestsPerEditMean: number | null;
  readonly totalSimulatedServiceWorkMsMean: number | null;
  readonly cancellationsMean: number | null;
  readonly obsoleteResponsesMean: number | null;
  readonly inFlightOverlapRate: number;
  readonly maxInFlightOverlapMax: number;
  readonly serverInFlightOverlapRate: number;
  readonly maxServerInFlightOverlapMax: number;
}

export function summarizeTrials(trials: readonly TrialRecord[]): GroupSummary {
  const n = trials.length;
  const ok = trials.filter((t) => t.status === 'ok' && t.staleViolations === 0);
  const failedCount = trials.filter((t) => t.status === 'failed' || t.staleViolations > 0).length;
  const timeoutCount = trials.filter((t) => t.status === 'timeout').length;
  const staleViolationTrials = trials.filter((t) => t.staleViolations > 0).length;

  const within250msFirstCount = ok.filter((t) => t.firstUsefulMs !== null && t.firstUsefulMs <= 250).length;
  const within500msFullCount = ok.filter((t) => t.fullPageMs !== null && t.fullPageMs <= 500).length;

  const pickOk = (getter: (t: TrialRecord) => number | null): number[] =>
    ok.map(getter).filter((v): v is number => v !== null && Number.isFinite(v));

  const reqPerQuery = ok.map((t) => t.requestsPerFinishedQuery);
  const reqPerEdit = ok.map((t) => t.requestsPerEdit);
  const serviceWork = ok.map((t) => t.totalSimulatedServiceWorkMs);
  const cancels = ok.map((t) => t.cancellations);
  const obsoletes = ok.map((t) => t.obsoleteResponses);

  return {
    sampleSize: n,
    okCount: ok.length,
    failedCount,
    timeoutCount,
    staleViolationTrials,
    within250msFirstCount,
    within250msFirstRate: n === 0 ? 0 : round3(within250msFirstCount / n),
    within500msFullCount,
    within500msFullRate: n === 0 ? 0 : round3(within500msFullCount / n),
    inputToDispatchMs: summarizeMetric(pickOk((t) => t.inputToDispatchMs)),
    simulatedServiceMs: summarizeMetric(pickOk((t) => t.simulatedServiceMs)),
    simulatedNetworkMs: summarizeMetric(pickOk((t) => t.simulatedNetworkMs)),
    observedFetchAndDecodeMs: summarizeMetric(pickOk((t) => t.observedFetchAndDecodeMs)),
    firstUsefulMs: summarizeMetric(pickOk((t) => t.firstUsefulMs)),
    fullPageMs: summarizeMetric(pickOk((t) => t.fullPageMs)),
    browserOverheadFirstMs: summarizeMetric(pickOk((t) => t.browserOverheadFirstMs)),
    browserOverheadFullMs: summarizeMetric(pickOk((t) => t.browserOverheadFullMs)),
    browserOverheadExDebounceFirstMs: summarizeMetric(pickOk((t) => t.browserOverheadExDebounceFirstMs)),
    clientFetchOverheadMs: summarizeMetric(pickOk((t) => t.clientFetchOverheadMs)),
    renderToFirstMs: summarizeMetric(pickOk((t) => t.renderToFirstMs)),
    renderToFullMs: summarizeMetric(pickOk((t) => t.renderToFullMs)),
    requestsPerFinishedQueryMean:
      reqPerQuery.length === 0 ? null : round3(reqPerQuery.reduce((a, b) => a + b, 0) / reqPerQuery.length),
    requestsPerFinishedQueryP95: percentile(reqPerQuery, 0.95),
    requestsPerEditMean:
      reqPerEdit.length === 0 ? null : round3(reqPerEdit.reduce((a, b) => a + b, 0) / reqPerEdit.length),
    totalSimulatedServiceWorkMsMean:
      serviceWork.length === 0 ? null : round1(serviceWork.reduce((a, b) => a + b, 0) / serviceWork.length),
    cancellationsMean: cancels.length === 0 ? null : round3(cancels.reduce((a, b) => a + b, 0) / cancels.length),
    obsoleteResponsesMean:
      obsoletes.length === 0 ? null : round3(obsoletes.reduce((a, b) => a + b, 0) / obsoletes.length),
    inFlightOverlapRate: n === 0 ? 0 : round3(trials.filter((t) => t.hadInFlightOverlap).length / n),
    maxInFlightOverlapMax: trials.reduce((acc, t) => Math.max(acc, t.maxInFlightOverlap), 0),
    serverInFlightOverlapRate: n === 0 ? 0 : round3(trials.filter((t) => t.hadServerInFlightOverlap).length / n),
    maxServerInFlightOverlapMax: trials.reduce((acc, t) => Math.max(acc, t.maxServerInFlightOverlap), 0),
  };
}
