"""Run a local picker study. Save only pooled, allowlisted counters."""
import argparse
from collections import Counter
from contextlib import closing
import json
import os
from pathlib import Path
import sqlite3
import subprocess

ROOT = Path(__file__).resolve().parents[3]
DATABASE = ROOT / ".cedar" / "term-ranking-study" / "volunteers.sqlite"
EXPOSURES = ("visible", "obscured", "absent", "unknown")
REASONS = ("meaning", "unavailable", "preference", "position", "accidental", "other", "skipped")
FIRST = ("first_gain", "first_loss", "first_unchanged")
BANDS = ("retained_first_top3", "retained_first_4_5", "retained_first_beyond5")


def counters(sample):
    """Reduce one complete field before persistence. Never copy input keys or raw values."""
    if not isinstance(sample, dict) or any(type(v) is not int or v < 0 for v in sample.values()):
        raise ValueError("expected nonnegative counts")
    c = Counter(sample)
    if c["excluded"] + c["cancelled_fields"] + c["applied_fields"] != 1:
        raise ValueError("expected one outcome")
    if c["excluded"]:
        return Counter(excluded=1)
    if c["cancelled_fields"]:
        return Counter(cancelled=1)
    if (c["applied_first"] > 1 or sum(c[k] for k in FIRST) != c["applied_first"]
            or sum(c[k] for k in BANDS) != c["applied_first"]
            or c["first_gain"] > c["retained_first_4_5"] or c["first_loss"] > c["retained_first_top3"]):
        raise ValueError("inconsistent first-choice outcome")
    out = Counter(applied=1)
    for k in FIRST + BANDS + ("removed_first", "prior_removed", "applied_stay"):
        out[k] = c[k]
    switches = c["applied_switch_present"] + c["applied_switch_absent"]
    exposure = [e for e in EXPOSURES if c["retained_switch_" + e]]
    reasons = [r for r in REASONS if c["reported_" + r]]
    if (sum(c["retained_switch_" + e] for e in EXPOSURES) + c["prior_removed"] != switches
            or c["retained_switch_absent"] > c["applied_switch_absent"]):
        raise ValueError("inconsistent retained switches")
    for e in EXPOSURES:
        out["retained_switch_" + e] = c["retained_switch_" + e]
    if switches == 1 and not c["prior_removed"]:
        if len(reasons) != 1 or c["reported_" + reasons[0]] != 1:
            raise ValueError("expected one category or explicit skip")
        out["reason_" + exposure[0] + "_" + reasons[0]] = 1
    elif reasons:
        raise ValueError("ambiguous reason")
    return out


def add(db, sample):
    counts = counters(sample)
    with db:
        db.execute("CREATE TABLE IF NOT EXISTS totals (metric TEXT PRIMARY KEY, n INTEGER NOT NULL)")
        db.executemany("""INSERT INTO totals VALUES (?,?) ON CONFLICT(metric)
                          DO UPDATE SET n=n+excluded.n""", counts.items())


def summary(c):
    n = sum(c[k] for k in FIRST)
    control = c["retained_first_top3"]
    delta = c["first_gain"] - c["first_loss"]
    return dict(applied_fields=c["applied"], cancelled=c["cancelled"], excluded=c["excluded"],
                first=dict(retained=n, removed=c["removed_first"], control_top3=control,
                           shadow_top3=control + delta, within_reach=c["retained_first_4_5"],
                           beyond_fifth=c["retained_first_beyond5"], gains=c["first_gain"],
                           losses=c["first_loss"], net_pp=round(100*delta/n, 3) if n else None),
                switches={e: c["retained_switch_" + e] for e in EXPOSURES},
                prior_removed=c["prior_removed"],
                reasons_by_exposure={e: {r: c["reason_" + e + "_" + r] for r in REASONS}
                                     for e in EXPOSURES if c["retained_switch_" + e]})


def save(result, database):
    if result.get("mode") != "interactive" or "sample" not in result:
        raise ValueError("only live volunteer sessions can update the study")
    if result["sample"] is None:
        return
    database.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with closing(sqlite3.connect(database)) as db:
        add(db, result["sample"])


def report(database):
    if not database.exists():
        return summary(Counter())
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        return summary(Counter(dict(db.execute("SELECT metric,n FROM totals"))))


def verify(result):
    if result.get("mode") != "rehearsal":
        raise ValueError("expected a rehearsal")
    with closing(sqlite3.connect(":memory:")) as db:
        for sample in result["samples"]:
            add(db, sample)
        data = summary(Counter(dict(db.execute("SELECT metric,n FROM totals"))))
    if (data["first"]["retained"], data["first"]["gains"], data["first"]["removed"],
            data["cancelled"], data["prior_removed"], data["reasons_by_exposure"]["visible"]["meaning"],
            data["reasons_by_exposure"]["absent"]["skipped"]) != (4, 1, 1, 1, 1, 1, 1):
        raise ValueError("unexpected rehearsal totals")
    return dict(rehearsal="passed", simulated_fields=len(result["samples"]), volunteer_writes=0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    for action in ("collect", "verify"):
        sub = commands.add_parser(action)
        sub.add_argument("bundle", type=Path)
        sub.add_argument("store", type=Path)
    commands.add_parser("report")
    args = parser.parse_args()
    os.umask(0o077)
    if args.action == "report":
        return report(DATABASE)
    mode = "--interactive" if args.action == "collect" else "--rehearse"
    script = Path(__file__).with_name("prospective_picker.mjs")
    result = json.loads(subprocess.check_output(["node", script, args.bundle, args.store, mode]))
    if args.action == "verify":
        return verify(result)
    save(result, DATABASE)
    return dict(recorded=result["sample"] is not None)


if __name__ == "__main__":
    print(json.dumps(main(), indent=2))
