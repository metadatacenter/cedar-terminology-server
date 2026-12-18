# Typing and picker latency experiments

Run from this directory on a workstation with the sibling
`cedar-embeddable-value-constraint-designer` checkout, its Node version, installed Angular and
browser dependencies, and the three Playwright browsers. The scripts borrow those
dependencies via local symlinks. Do not run an install in this directory. Use
`CEVCD_CHECKOUT` (or `CETP_CHECKOUT`) and `CETP_NODE_BIN` for a nonstandard checkout or Node location.

```bash
./run.sh --mode gate
./run.sh --mode all --cycles 2 --seed 20261213
```

The first command builds five production-mode copies under ignored paths and
runs unit, contract and race tests. The second adds paired synthetic timing trials.
`--mode benchmark` builds and measures without the gate. `--engines chromium`
and `--profiles fast-local` narrow the measurements. Run one invocation at a time.
Keep `results/` and `variants/` local. A subsequent run can replace them.

The baseline preserves picker source. Two fixed trials change only the debounce
constant. The adaptive build varies the delay for short unscoped queries, pauses,
source scope, identifiers and paste events. Its rules are hypotheses. The deliberately
broken stale-response control is required to trigger the detector in each browser.
No variant is installed, published or served to other CEDAR applications.

## Reading the evidence

* `variants/manifest.json` records the source, differences, toolchain and asset digests.
  A pre-existing checkout distribution can differ from the fresh control. Check the
  build identity before comparing runs. The gate and benchmark verify all four assets.
* `results/correctness-gate.json` covers every selected engine. Errors, skips or a
  missing engine fail the run. The raw Playwright report is retained beside it.
* `results/benchmark-results.json` records individual trials. The summary reports
  time to dispatch, first visible expected group and full page with counts. A useful
  result requires the target IRI, authority system, acronym and release in the
  returned block. Identical label text alone cannot pass. Errors and timeouts remain
  in the threshold denominators and fail the command. Percentiles use successful trials.
* The service and network waits here are simulated. Test cases share seeded delays
  for identical requests across timing variants. Each page uses an ephemeral loopback
  host with routed fixtures. The browser never sends a request to the terminology
  service in this test. Request counts and overlaps matter alongside median latency.
  Estimated service work assumes that aborting the client leaves the server busy.
  Only the timing probe in the [parent guide](../README.md#interactive-picker-timing)
  exercises a real server. Use that separately to test the same bundles.

A short run is suitable for comparing the mechanics of a change. It does not
establish a population tail latency, production traffic mix or human selection quality.
