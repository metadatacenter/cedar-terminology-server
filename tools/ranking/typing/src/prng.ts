/**
 * Deterministic seeded PRNG (Mulberry32) and balanced rotation/shuffling utilities
 * for reproducible randomized typing trials.
 */

export interface SeededRng {
  readonly seed: number;
  next(): number;
  nextInt(maxExclusive: number): number;
  nextRange(min: number, max: number): number;
  shuffle<T>(items: readonly T[]): T[];
}

export function hashSeed(input: number | string): number {
  if (typeof input === 'number' && Number.isFinite(input)) {
    return input >>> 0;
  }
  const text = String(input);
  let h = 2166136261 >>> 0;
  for (let i = 0; i < text.length; i++) {
    h ^= text.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return h >>> 0;
}

export function createRng(seedInput: number | string): SeededRng {
  const seed = hashSeed(seedInput);
  let state = seed >>> 0;

  const next = (): number => {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = Math.imul(state ^ (state >>> 15), 1 | state);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };

  const nextInt = (maxExclusive: number): number => {
    if (!Number.isInteger(maxExclusive) || maxExclusive <= 0) {
      throw new RangeError(`maxExclusive must be a positive integer, got ${maxExclusive}`);
    }
    return Math.floor(next() * maxExclusive);
  };

  const nextRange = (min: number, max: number): number => {
    if (max < min) throw new RangeError(`max (${max}) < min (${min})`);
    return min + next() * (max - min);
  };

  const shuffle = <T>(items: readonly T[]): T[] => {
    const out = [...items];
    for (let i = out.length - 1; i > 0; i--) {
      const j = nextInt(i + 1);
      const tmp = out[i]!;
      out[i] = out[j]!;
      out[j] = tmp;
    }
    return out;
  };

  return { seed, next, nextInt, nextRange, shuffle };
}

/**
 * Generates a Latin-square rotated ordering of `items` for a given `cycle` index,
 * combined with an optional seeded permutation so every item appears equally often
 * in every position across cycles.
 */
export function rotatedOrder<T>(items: readonly T[], cycle: number, rng?: SeededRng): T[] {
  if (items.length === 0) return [];
  const base = rng ? rng.shuffle(items) : [...items];
  const shift = ((cycle % base.length) + base.length) % base.length;
  return [...base.slice(shift), ...base.slice(0, shift)];
}
