"""Check repeated SearchBatchReplay trials before comparing page costs."""
from collections import Counter
import json
import math
from pathlib import Path
import re
import statistics
import sys


def quantile(values, p):
    return sorted(values)[math.ceil(p * len(values)) - 1]


def check(trial):
    width, cycles, limit = trial["width"], trial["cycles"], trial["request"]["limit"]
    hashes = trial["serialPageDigests"]
    if (not 2 <= width <= 8 or not 1 <= cycles <= 100 or not 1 <= limit <= 100
            or len(set(hashes)) != width or len(hashes) != width
            or any(not re.fullmatch("[0-9a-f]{64}", h) for h in hashes)):
        raise ValueError("Invalid trial or serial page digests")
    offsets = list(range(0, width * limit, limit))
    if len(trial["batches"]) != 3 * cycles * width:
        raise ValueError("Incomplete trial")
    checked = {}
    for shape in ("single", "same", "mixed"):
        rows = [b for b in trial["batches"] if b["shape"] == shape]
        n = 1 if shape == "single" else width
        if Counter(b["offsets"][0] for b in rows) != Counter({o: cycles for o in offsets}):
            raise ValueError("Unbalanced starting offsets")
        for b in rows:
            pages = b["offsets"]
            if type(b["allOverlapped"]) is not bool or (n == 1 and b["allOverlapped"]):
                raise ValueError("Invalid overlap flag")
            if (len(b["callMs"]) != n or len(pages) != n
                    or (sorted(pages) != offsets if shape == "mixed" else len(set(pages)) != 1)):
                raise ValueError("Incorrect page assignment")
            if (any(not math.isfinite(t) or t < 0 for t in [b["processCpuMs"], b["wallMs"], *b["callMs"]])
                    or max(b["callMs"]) > b["wallMs"]):
                raise ValueError("Invalid timing")
        calls = [t for b in rows for t in b["callMs"]]
        wall = [b["wallMs"] for b in rows]
        recalculated = dict(calls=len(calls), batches=len(rows), overlapping=sum(b["allOverlapped"] for b in rows),
                            processCpuMeanMs=statistics.mean(b["processCpuMs"] for b in rows),
                            callP50ms=quantile(calls, .5), callP95ms=quantile(calls, .95),
                            batchWallP50ms=quantile(wall, .5), batchWallP95ms=quantile(wall, .95))
        if any(not math.isclose(trial["summary"][shape][k], v) for k, v in recalculated.items()):
            raise ValueError("Summary disagrees with measured batches")
        checked[shape] = recalculated
    same = checked["same"]["processCpuMeanMs"]
    ratio = checked["mixed"]["processCpuMeanMs"] / same if same else None
    return dict(shapes=checked, mixedToSameCpu=ratio)


def compare(trials):
    results = []
    target = None
    for aligned in zip(*trials, strict=True):
        first = aligned[0]
        # Older reports predate HTTP support and always measured their own JVM.
        for row in aligned:
            identity = row.get("target", {"mode": "offline"})
            if identity != {"mode": "offline"} and (
                    identity.get("mode") != "local-http" or type(identity.get("pid")) is not int
                    or identity["pid"] <= 0 or not isinstance(identity.get("started"), str)
                    or not identity["started"].strip()):
                raise ValueError("Invalid benchmark target")
            if target is not None and target != identity:
                raise ValueError("Changed transport or server process")
            target = identity
        keys = ("request", "width", "cycles", "serialPageDigests")
        if any(row[k] != first[k] for k in keys for row in aligned[1:]):
            raise ValueError("Changed workload or serial page")
        results.append(dict(target=target, request=first["request"], trials=[check(r) for r in aligned]))
    if not results:
        raise ValueError("No measurements")
    return results


if __name__ == "__main__":
    if len(sys.argv) < 3:
        raise SystemExit("page_costs.py TRIAL_JSONL TRIAL_JSONL [...]")
    trials = [map(json.loads, Path(path).read_text(encoding="utf-8").splitlines()) for path in sys.argv[1:]]
    print(json.dumps(compare(trials), sort_keys=True, allow_nan=False))
