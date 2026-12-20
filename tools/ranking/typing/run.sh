#!/usr/bin/env bash
set -euo pipefail

# Single repeatable entrypoint for the offline CETP interactive typing harness.
# Machine-path independent: honors CEVCD_CHECKOUT, CETP_CHECKOUT, CEDAR_HOME, CETP_NODE_BIN,
# TYPING_LAB_SEED, TYPING_LAB_CYCLES, TYPING_LAB_ENGINES, TYPING_LAB_WORKERS.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

MODE="all"
SEED="${TYPING_LAB_SEED:-20261213}"
CYCLES="${TYPING_LAB_CYCLES:-3}"
ENGINES="${TYPING_LAB_ENGINES:-chromium,firefox,webkit}"
PROFILES="${TYPING_LAB_PROFILES:-fast-local,realistic-corpus}"
VARIANTS="${TYPING_LAB_VARIANTS:-baseline-250ms,debounce-150ms,debounce-75ms,adaptive}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode) MODE="$2"; shift 2 ;;
    --seed) SEED="$2"; shift 2 ;;
    --cycles) CYCLES="$2"; shift 2 ;;
    --engines) ENGINES="$2"; shift 2 ;;
    --profiles) PROFILES="$2"; shift 2 ;;
    --variants) VARIANTS="$2"; shift 2 ;;
    -h|--help)
      cat <<'USAGE'
Usage: ./run.sh [--mode all|build|unit|gate|benchmark] [--seed SEED] [--cycles N]
                [--engines chromium,firefox,webkit] [--profiles fast-local,realistic-corpus]
                [--variants baseline-250ms,debounce-150ms,debounce-75ms,adaptive]

Environment overrides (optional, machine-path independent):
  CEVCD_CHECKOUT       Path to read-only cedar-embeddable-value-constraint-designer checkout
  CETP_CHECKOUT        Legacy alias for CEVCD_CHECKOUT
  CEDAR_HOME           CEDAR root containing cedar-embeddable-value-constraint-designer
  CETP_NODE_BIN        Path to Node 24 binary (auto-detects Homebrew node@24 or PATH node)
  TYPING_LAB_WORKERS   Playwright workers for correctness gate (default: 2)
USAGE
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 2
      ;;
  esac
done

picker="${CEVCD_CHECKOUT:-${CETP_CHECKOUT:-${CEDAR_HOME:-$HOME/CEDAR}/cedar-embeddable-value-constraint-designer}}"
managed="${CEDAR_HOME:-$HOME/CEDAR}/.cedar/toolchains/node-v$(cat "$picker/.nvmrc")-darwin-arm64/bin/node"
if [[ -n "${CETP_NODE_BIN:-}" && -x "$CETP_NODE_BIN" ]]; then
  NODE_BIN="$CETP_NODE_BIN"
elif [[ -x "$managed" ]]; then
  NODE_BIN="$managed"
elif [[ -x "/opt/homebrew/opt/node@24/bin/node" ]]; then
  NODE_BIN="/opt/homebrew/opt/node@24/bin/node"
else
  NODE_BIN="$(command -v node)"
fi

export CETP_NODE_BIN="$NODE_BIN"
export TYPING_LAB_ENGINES="$ENGINES"

echo "==> [cedar-typing-lab] mode=$MODE node=$($NODE_BIN -v) engines=$ENGINES seed=$SEED cycles=$CYCLES"

"$NODE_BIN" src/setup-links.ts > /dev/null

run_typecheck() {
  echo "==> Typechecking harness (tsc --noEmit)..."
  "$NODE_BIN" ./node_modules/.bin/tsc --noEmit
}

run_build() {
  echo "==> Building & validating isolated CETP variants..."
  "$NODE_BIN" src/build-variants.ts
}

run_unit() {
  echo "==> Running unit & contract tests..."
  "$NODE_BIN" --test tests/unit/*.test.ts
}

run_gate() {
  echo "==> Running deterministic cross-browser correctness gate ($ENGINES)..."
  "$NODE_BIN" src/run-gate.ts
}

run_bench() {
  echo "==> Running seeded randomized/rotated typing benchmark (seed=$SEED, cycles=$CYCLES, engines=$ENGINES)..."
  "$NODE_BIN" src/benchmark-runner.ts \
    --seed "$SEED" \
    --cycles "$CYCLES" \
    --engines "$ENGINES" \
    --profiles "$PROFILES" \
    --variants "$VARIANTS"
}

case "$MODE" in
  build)
    run_typecheck
    run_build
    ;;
  unit)
    run_typecheck
    run_build
    run_unit
    ;;
  gate)
    run_typecheck
    run_build
    run_unit
    run_gate
    ;;
  benchmark)
    run_typecheck
    run_build
    run_bench
    ;;
  all)
    run_typecheck
    run_build
    run_unit
    run_gate
    run_bench
    ;;
  *)
    echo "Unsupported --mode: $MODE (expected all|build|unit|gate|benchmark)" >&2
    exit 2
    ;;
esac

echo "==> [cedar-typing-lab] mode=$MODE completed successfully."
