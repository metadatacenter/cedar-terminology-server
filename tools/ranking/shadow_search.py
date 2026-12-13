"""Capture a bounded, local Terms sample without changing the service or sending selections."""
import argparse
import hashlib
import json
from pathlib import Path
import time
import urllib.request

from signal_replay import scenarios


class LocalOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        raise ValueError("redirect refused")


def targets(work):
    replay = {r["request"]["query"]: r["results"] for r in
              map(json.loads, (work / "preflight/candidate-results.jsonl").read_text().splitlines())}
    allowed = set((work / "allowed.txt").read_text().splitlines())
    return list(scenarios(work, replay, allowed, "class"))


def cases(work, pins):
    tasks = targets(work)
    if pins:
        with pins.open() as f:
            versions = {x["request"]["query"]: {s["sourceAcronym"]: (s.get("version") or {}).get("id")
                        for s in x["response"]["sources"]} for x in map(json.loads, f)}
        return sorted({(q, a, v) for q, (a, _, v), _ in tasks if q.isascii() and len(q) >= 3
                       and versions[q].get(a) != v})
    return sorted({(q, None, None) for q, _, _ in tasks if q.isascii() and len(q) >= 3})


def capture(work, output, pins):
    queries = cases(work, pins)
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}), LocalOnly())
    if not 0 < len(queries) <= 1000:
        raise ValueError("unexpected sample size")
    with open(output, "x", opener=private) as out:
        for n, (query, acronym, version) in enumerate(queries, 1):
            request = dict(query=query, types=["class"], limit=25, offset=0)
            if acronym:
                request["sources"] = [dict(sourceAcronym=acronym, version=dict(id=version))]
            post = urllib.request.Request("http://127.0.0.1:9004/search", json.dumps(request).encode(),
                                          {"Content-Type": "application/json"})
            start = time.monotonic()
            with client.open(post, timeout=15) as response:
                raw = response.read()
            elapsed = (time.monotonic() - start)*1000
            data = json.loads(raw)
            if data["query"] != query:
                raise ValueError("response belongs to another search")
            print(json.dumps(dict(request=request, response=data, ms=elapsed,
                                  sha256=hashlib.sha256(raw).hexdigest())), file=out, flush=True)
            if n % 100 == 0 or n == len(queries):
                print(n, "of", len(queries), flush=True)


def private(path, flags):
    import os
    return os.open(path, flags, 0o600)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--pins", type=Path, help="unscoped capture used to identify changed releases")
    capture(**vars(parser.parse_args()))
