"""Fail on a missing or reordered replay result. Report embedded service latency separately."""
import itertools
import json
from pathlib import Path
import sys

from benchmark import quantiles


def verify(first, second, requests):
    times = []
    for i, (a, b, expected) in enumerate(itertools.zip_longest(first, second, requests)):
        if a is None or b is None or expected is None:
            raise ValueError(f"truncated replay at {i}")
        if (a["request"] != b["request"] or a["results"] != b["results"] or
                any(a["request"][k] != v for k, v in expected.items())):
            raise ValueError(f"request or ordered results changed at {i}")
        times.append(b["ms"])
    if len(times) <= 5:
        raise ValueError("insufficient requests for warm-up")
    return dict(n=len(times), timed=len(times)-5, p50_p95_p99_ms=quantiles(times[5:], [.50, .95, .99]))


if __name__ == "__main__":
    root = Path(sys.argv[1])
    for name in ("base", "repair"):
        with (root / f"served-{name}.jsonl").open() as a, (root / f"repeat-{name}.jsonl").open() as b, \
                (root / "requests.jsonl").open() as req:
            print(name, verify(map(json.loads, a), map(json.loads, b), map(json.loads, req)))
