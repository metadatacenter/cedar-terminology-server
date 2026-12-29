/**
 * Controlled term-picker build variants for isolated scratch compilation and strict diff validation.
 * No production checkout is ever modified.
 */

export type VariantId =
  | 'baseline-250ms'
  | 'debounce-150ms'
  | 'debounce-75ms'
  | 'adaptive'
  | 'control-stale-bug';

export interface VariantSpec {
  readonly id: VariantId;
  readonly role: 'control' | 'experiment' | 'negative-control';
  readonly description: string;
  readonly debouncePolicy: string;
  readonly targetRelPath: string;
  readonly expectedChangedFiles: readonly string[];
  readonly maxAddedLines: number;
  readonly maxRemovedLines: number;
  apply(originalContent: string): string;
  validateDiff(diffLines: readonly DiffLine[]): void;
}

export interface DiffLine {
  readonly kind: 'add' | 'remove';
  readonly lineNumber: number;
  readonly text: string;
}

export const CETP_COMPONENT_REL_PATH = 'src/app/cedar-embeddable-term-picker.ts';

function replaceExactOnce(source: string, target: string, replacement: string, label: string): string {
  const first = source.indexOf(target);
  if (first < 0) {
    throw new Error(`Variant transform failed (${label}): exact target not found`);
  }
  const second = source.indexOf(target, first + target.length);
  if (second >= 0) {
    throw new Error(`Variant transform failed (${label}): target matched multiple times`);
  }
  return source.slice(0, first) + replacement + source.slice(first + target.length);
}

function constantDebounceVariant(id: 'debounce-150ms' | 'debounce-75ms', ms: number): VariantSpec {
  return {
    id,
    role: 'experiment',
    description: `Controlled constant DEBOUNCE_MS=${ms}ms (baseline is 250ms)`,
    debouncePolicy: `fixed:${ms}ms`,
    targetRelPath: CETP_COMPONENT_REL_PATH,
    expectedChangedFiles: [CETP_COMPONENT_REL_PATH],
    maxAddedLines: 1,
    maxRemovedLines: 1,
    apply(originalContent: string): string {
      return replaceExactOnce(
        originalContent,
        'const DEBOUNCE_MS = 250;',
        `const DEBOUNCE_MS = ${ms};`,
        `${id}:DEBOUNCE_MS`,
      );
    },
    validateDiff(diffLines: readonly DiffLine[]): void {
      const removed = diffLines.filter((d) => d.kind === 'remove');
      const added = diffLines.filter((d) => d.kind === 'add');
      if (removed.length !== 1 || added.length !== 1) {
        throw new Error(
          `${id} diff invariant violated: expected 1 removed and 1 added line, got -${removed.length}/+${added.length}`,
        );
      }
      if (removed[0]!.text !== 'const DEBOUNCE_MS = 250;' || added[0]!.text !== `const DEBOUNCE_MS = ${ms};`) {
        throw new Error(
          `${id} diff content mismatch: removed=${JSON.stringify(removed[0]!.text)}, added=${JSON.stringify(added[0]!.text)}`,
        );
      }
    },
  };
}

const ADAPTIVE_HELPER = `  private debounce?: ReturnType<typeof setTimeout>;
  private adaptivePaste = false;
  private adaptiveLastEditAt = 0;
  private adaptiveLastQuery = '';
  private adaptiveDebounceMs(query: string, scoped: boolean): number {
    const now = typeof performance !== 'undefined' ? performance.now() : Date.now();
    const pasted = this.adaptivePaste;
    this.adaptivePaste = false;
    const prevQuery = this.adaptiveLastQuery;
    const gap = this.adaptiveLastEditAt > 0 ? now - this.adaptiveLastEditAt : Number.POSITIVE_INFINITY;
    this.adaptiveLastEditAt = now;
    this.adaptiveLastQuery = query;
    if (query.length === 0) return Math.min(DEBOUNCE_MS, 75);
    if (query === prevQuery) return Math.min(DEBOUNCE_MS, scoped ? 85 : 120);
    const exactId = /^(?:[A-Za-z][A-Za-z0-9]*[:_][0-9]+|[A-Za-z][A-Za-z0-9+.\\-]*:\\/\\/\\S+)$/.test(query);
    if (exactId) return Math.min(DEBOUNCE_MS, 50);
    if (pasted) return Math.min(DEBOUNCE_MS, 60);
    if (scoped) return Math.min(DEBOUNCE_MS, gap < 110 ? 140 : 85);
    if (query.length <= 4) return Math.min(DEBOUNCE_MS, 240);
    if (gap < 105) return Math.min(DEBOUNCE_MS, 190);
    return Math.min(DEBOUNCE_MS, 120);
  }`;

const ADAPTIVE_CALL_TARGET = `      this.debounce = setTimeout(
        () => (belowFloor ? this.declineCorpusWide() : void this.run(query)),
        belowFloor ? SHORT_QUERY_MS : DEBOUNCE_MS,
      );`;

const ADAPTIVE_CALL_REPLACEMENT = `      const adaptiveDelay = this.adaptiveDebounceMs(query, sources.length > 0 || this.narrowedTo().length > 0);
      this.debounce = setTimeout(
        () => (belowFloor ? this.declineCorpusWide() : void this.run(query)),
        belowFloor ? SHORT_QUERY_MS : adaptiveDelay,
      );`;

export const VARIANT_SPECS: readonly VariantSpec[] = [
  {
    id: 'baseline-250ms',
    role: 'control',
    description: 'Unmodified term-picker source compiled in isolated scratch copy (DEBOUNCE_MS=250ms)',
    debouncePolicy: 'fixed:250ms',
    targetRelPath: CETP_COMPONENT_REL_PATH,
    expectedChangedFiles: [],
    maxAddedLines: 0,
    maxRemovedLines: 0,
    apply(originalContent: string): string {
      if (!originalContent.includes('const DEBOUNCE_MS = 250;')) {
        throw new Error('Expected actual constant `const DEBOUNCE_MS = 250;` in term-picker source');
      }
      return originalContent;
    },
    validateDiff(diffLines: readonly DiffLine[]): void {
      if (diffLines.length !== 0) {
        throw new Error(`baseline-250ms must have 0 diff lines, got ${diffLines.length}`);
      }
    },
  },
  constantDebounceVariant('debounce-150ms', 150),
  constantDebounceVariant('debounce-75ms', 75),
  {
    id: 'adaptive',
    role: 'experiment',
    description:
      'Adaptive debounce: 50ms exact ID, 60ms paste, 85/140ms scoped, 240ms <=4-char corpus-wide, 190ms burst, 120ms steady >=5-char',
    debouncePolicy: 'adaptive:id=50,paste=60,scoped=85/140,shortCorpus=240,burst=190,steady=120',
    targetRelPath: CETP_COMPONENT_REL_PATH,
    expectedChangedFiles: [CETP_COMPONENT_REL_PATH],
    maxAddedLines: 26,
    maxRemovedLines: 2,
    apply(originalContent: string): string {
      let next = replaceExactOnce(
        originalContent,
        '  private debounce?: ReturnType<typeof setTimeout>;',
        ADAPTIVE_HELPER,
        'adaptive:helper',
      );
      const onInput = '  protected onInput(event: Event): void {';
      next = replaceExactOnce(next, onInput, onInput + "\n    this.adaptivePaste = (event as InputEvent).inputType === 'insertFromPaste';", 'adaptive:paste');
      next = replaceExactOnce(next, ADAPTIVE_CALL_TARGET, ADAPTIVE_CALL_REPLACEMENT, 'adaptive:callsite');
      return next;
    },
    validateDiff(diffLines: readonly DiffLine[]): void {
      const removed = diffLines.filter((d) => d.kind === 'remove');
      const added = diffLines.filter((d) => d.kind === 'add');
      if (removed.length !== 1) {
        throw new Error(`adaptive expected 1 removed line, got ${removed.length}`);
      }
      if (!removed[0]!.text.includes('belowFloor ? SHORT_QUERY_MS : DEBOUNCE_MS,')) {
        throw new Error(`adaptive unexpected removed line: ${removed[0]!.text}`);
      }
      if (added.length < 15 || added.length > 26) {
        throw new Error(`adaptive unexpected added line count: ${added.length}`);
      }
      if (!added.some((l) => l.text.includes('private adaptiveDebounceMs('))) {
        throw new Error('adaptive diff missing adaptiveDebounceMs helper');
      }
    },
  },
  {
    id: 'control-stale-bug',
    role: 'negative-control',
    description:
      'Intentional failing negative control: disables search abort and stale-operation guard in run() to prove detector catches stale replacements',
    debouncePolicy: 'fixed:250ms+broken-stale-guard',
    targetRelPath: CETP_COMPONENT_REL_PATH,
    expectedChangedFiles: [CETP_COMPONENT_REL_PATH],
    maxAddedLines: 6,
    maxRemovedLines: 6,
    apply(originalContent: string): string {
      // 1. Disable inFlight abort in question() effect
      let next = replaceExactOnce(
        originalContent,
        '      this.hierarchyReads.clear();\n      this.inFlight?.abort();\n      this.candidatesInFlight?.abort();',
        '      this.hierarchyReads.clear();\n      /* control-stale-bug: search abort disabled */\n      this.candidatesInFlight?.abort();',
        'control-stale-bug:effect-abort',
      );
      // 2. Disable inFlight abort at top of run()
      next = replaceExactOnce(
        next,
        '  private async run(query: string): Promise<void> {\n    // Cancel rather than let a slower earlier query land on top of a faster later one.\n    this.inFlight?.abort();',
        '  private async run(query: string): Promise<void> {\n    // control-stale-bug: do not abort prior in-flight search\n    /* this.inFlight?.abort(); */',
        'control-stale-bug:run-abort',
      );
      // 3. Disable operation.current() / signal.aborted check on search settlement
      next = replaceExactOnce(
        next,
        '      if (!operation.current() || controller.signal.aborted) return;\n      operation.finish();\n      this.settle(response);',
        '      if (!this.state.active) return;\n      operation.finish();\n      this.settle(response);',
        'control-stale-bug:settle-guard',
      );
      // 4. Allow finally block to clear searching flag
      next = replaceExactOnce(
        next,
        '    } finally {\n      if (operation.current() && !controller.signal.aborted) {\n        this.searching.set(false);\n      }',
        '    } finally {\n      if (this.state.active) {\n        this.searching.set(false);\n      }',
        'control-stale-bug:finally-guard',
      );
      return next;
    },
    validateDiff(diffLines: readonly DiffLine[]): void {
      const removed = diffLines.filter((d) => d.kind === 'remove');
      const added = diffLines.filter((d) => d.kind === 'add');
      if (removed.length !== 5 || added.length !== 5) {
        throw new Error(
          `control-stale-bug expected 5 removed and 5 added lines, got -${removed.length}/+${added.length}`,
        );
      }
      if (!removed.some((l) => l.text.includes('if (!operation.current() || controller.signal.aborted) return;'))) {
        throw new Error('control-stale-bug missing expected operation.current() removal');
      }
    },
  },
];

export function getVariantSpec(id: string): VariantSpec {
  const found = VARIANT_SPECS.find((v) => v.id === id);
  if (!found) {
    throw new Error(`Unknown variant "${id}". Valid variants: ${VARIANT_SPECS.map((v) => v.id).join(', ')}`);
  }
  return found;
}

/**
 * Computes minimal line-level additions/removals between two files using LCS DP
 * (bounded to the changed prefix/suffix window so it is fast even on 4,000-line TS files).
 */
export function computeLineDiff(beforeText: string, afterText: string): DiffLine[] {
  if (beforeText === afterText) return [];
  const a = beforeText.split('\n');
  const b = afterText.split('\n');

  let prefix = 0;
  while (prefix < a.length && prefix < b.length && a[prefix] === b[prefix]) {
    prefix++;
  }
  let suffix = 0;
  while (
    suffix < a.length - prefix &&
    suffix < b.length - prefix &&
    a[a.length - 1 - suffix] === b[b.length - 1 - suffix]
  ) {
    suffix++;
  }

  const aMid = a.slice(prefix, a.length - suffix);
  const bMid = b.slice(prefix, b.length - suffix);

  // LCS on the trimmed middle slice
  const m = aMid.length;
  const n = bMid.length;
  const dp: Uint32Array[] = Array.from({ length: m + 1 }, () => new Uint32Array(n + 1));
  for (let i = m - 1; i >= 0; i--) {
    const row = dp[i]!;
    const nextRow = dp[i + 1]!;
    for (let j = n - 1; j >= 0; j--) {
      row[j] = aMid[i] === bMid[j] ? nextRow[j + 1]! + 1 : Math.max(nextRow[j]!, row[j + 1]!);
    }
  }

  const out: DiffLine[] = [];
  let i = 0;
  let j = 0;
  while (i < m || j < n) {
    if (i < m && j < n && aMid[i] === bMid[j]) {
      i++;
      j++;
    } else if (i < m && (j === n || dp[i + 1]![j]! >= dp[i]![j + 1]!)) {
      out.push({ kind: 'remove', lineNumber: prefix + i + 1, text: aMid[i]! });
      i++;
    } else {
      out.push({ kind: 'add', lineNumber: prefix + j + 1, text: bMid[j]! });
      j++;
    }
  }
  return out;
}

export function formatDiffSummary(fileRelPath: string, diffLines: readonly DiffLine[]): string {
  if (diffLines.length === 0) return '(no source changes)';
  const header = `--- original/${fileRelPath}\n+++ variant/${fileRelPath}`;
  const body = diffLines
    .map((line) => `${line.kind === 'remove' ? '-' : '+'}L${line.lineNumber}: ${line.text}`)
    .join('\n');
  return `${header}\n${body}`;
}
