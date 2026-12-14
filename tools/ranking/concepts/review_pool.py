"""Sample below-first label comparisons for review without showing model orders."""
import argparse
import csv
import hashlib
import json
from collections import Counter
from pathlib import Path

from evaluate import ValidationError, load_corpus, load_replay, normalize_label, _spreadsheet_text


def digest(*fields):
    return hashlib.sha256(json.dumps(fields, ensure_ascii=False).encode()).hexdigest()


def _near_cutoff(labels, rows, depth):
    # Only pairs with at least one label near the top of some order can qualify.
    near = set(labels[:depth])
    for row in rows:
        near.update(row.candidate_norms[:depth])
    for i, a in enumerate(labels[1:], 2):
        if a not in near:
            continue
        for j, b in enumerate(labels[1:], 2):
            if b not in near or i < j:
                yield ((i, a), (j, b)) if i < j else ((j, b), (i, a))


def pool(corpus, replays, depth=5, seed=1, split="all"):
    """Include either side of a cutoff crossing. Never treat the baseline winner as a tail hit."""
    if not replays or depth < 2:
        raise ValidationError("need at least one replay and a depth of two or more")
    result = []
    for q in corpus:
        if split != "all" and q.split != split:
            continue
        rows = [run[q.id] for run in replays]
        labels = rows[0].baseline_norms
        if any(row.baseline_norms != labels for row in rows):
            raise ValidationError(f"{q.id}: inconsistent baseline")
        known = {frozenset((p.preferred_norm, p.dispreferred_norm)) for p in q.preferences}
        orders = [{label: i for i, label in enumerate(row.candidate_norms, 1)} for row in rows]
        controls = []
        for (i, a), (j, b) in _near_cutoff(labels, rows, depth):
            if frozenset((a, b)) in known:
                continue
            # Exclude any pair involving a new winner as well as the old winner.
            if any(min(pos[a], pos[b]) == 1 for pos in orders):
                continue
            changed = any(pos[a] > pos[b] and min(i, pos[b]) <= depth for pos in orders)
            control = j == i + 1 and j <= depth and all(pos[a] < pos[b] for pos in orders)
            if not (changed or control):
                continue
            pair = sorted((rows[0].baseline[i-1], rows[0].baseline[j-1]), key=normalize_label)
            key = digest(q.id, q.query, *pair)
            if int(digest(seed, key, "side"), 16) % 2:
                pair.reverse()
            record = dict(review_id=digest(seed, key, "id")[:20], query=q.query,
                          category=q.category, option_a=pair[0], option_b=pair[1],
                          corpus_id=q.id, split=q.split, stratum="change" if changed else "control")
            if changed:
                result.append(record)
            else:
                controls.append(record)
        if controls:
            result.append(min(controls, key=lambda x: x["review_id"]))
    return sorted(result, key=lambda x: x["review_id"])


VISIBLE = ("review_id", "query", "category", "option_a", "option_b")
COLUMNS = (*VISIBLE, "verdict", "reason")


def visible(item):
    return {k: _spreadsheet_text(item[k]) for k in VISIBLE}


def export(items, directory):
    directory.mkdir(mode=0o700, parents=True)
    with (directory / "review.csv").open("x", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=COLUMNS)
        writer.writeheader()
        writer.writerows(visible(item) for item in items)
    (directory / "key.json").write_text(json.dumps(items, ensure_ascii=False, indent=2) + "\n",
                                         encoding="utf-8")


def decisions(items, path):
    """Check the blind packet against its recomputed key, allowing unfinished rows."""
    expected = {item["review_id"]: item for item in items}
    result = {}
    with path.open(encoding="utf-8-sig", newline="") as stream:
        reader = csv.DictReader(stream)
        if reader.fieldnames != list(COLUMNS):
            raise ValidationError("unexpected review columns")
        for row in reader:
            key = row["review_id"]
            if key not in expected or key in result or None in row or None in row.values():
                raise ValidationError(f"unexpected, repeated or malformed row {key}")
            item = expected[key]
            if any(row[k] != v for k, v in visible(item).items()):
                raise ValidationError(f"review text changed at {key}")
            choice = row["verdict"].strip().lower()
            if choice not in ("a", "b", "tie", "both_poor", "unclear", ""):
                raise ValidationError(f"invalid verdict at {key}")
            if choice in ("a", "b") and not row["reason"].strip():
                raise ValidationError(f"missing rationale at {key}")
            result[key] = (choice, row["reason"].strip())
    if set(result) != set(expected):
        raise ValidationError("missing rows in review packet")
    return result


def adjudicate(corpus, items, reviews, directory):
    """Produce pair-only judgments from two independent, matching directional votes."""
    if len(reviews) != 2 or reviews[0].samefile(reviews[1]):
        raise ValidationError("two distinct review files required")
    left, right = [decisions(items, p) for p in reviews]
    by_id = {q.id: dict(id=q.id, query=q.query, category=q.category, split=q.split,
                        topic_family=q.topic_family, preferences=[],
                        judgment_status="reviewer_agreement") for q in corpus}
    counts = Counter()
    pending = []
    for item in items:
        key = item["review_id"]
        a, b = left[key], right[key]
        status = "pending" if not a[0] or not b[0] else "conflict" if a[0] != b[0] else a[0]
        if status in ("a", "b"):
            winner = "option_" + status
            loser = "option_b" if status == "a" else "option_a"
            by_id[item["corpus_id"]]["preferences"].append(dict(
                preferred=item[winner], dispreferred=item[loser], pair_type=item["stratum"],
                reason=" / ".join([a[1], b[1]])))
            status = "directional"
        else:
            pending.append(dict(item, status=status, left=a, right=b))
        counts[status] += 1
    directory.mkdir(mode=0o700, parents=True)
    (directory / "unresolved.json").write_text(json.dumps(pending, indent=2), encoding="utf-8")
    if counts["directional"]:
        temp = directory / "pending.jsonl"
        temp.write_text("".join(json.dumps(r) + "\n" for r in by_id.values()), encoding="utf-8")
        load_corpus(temp)  # A cycle must never become a scoreable consensus.
        temp.rename(directory / "consensus.jsonl")
    return counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--corpus", type=Path, required=True)
    parser.add_argument("--replays", nargs="+", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--depth", type=int, default=5)
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--split", choices=["dev", "test", "all"], default="all")
    parser.add_argument("--reviews", nargs=2, type=Path)
    args = parser.parse_args()
    corpus = load_corpus(args.corpus)
    by_id = {q.id: q for q in corpus}
    runs = [load_replay(p, by_id) for p in args.replays]
    items = pool(corpus, runs, args.depth, args.seed, args.split)
    if args.reviews:
        print(dict(adjudicate(corpus, items, args.reviews, args.out)))
    else:
        export(items, args.out)
        print(dict(Counter(i["stratum"] for i in items)))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValidationError, csv.Error) as error:
        raise SystemExit(str(error)) from error
