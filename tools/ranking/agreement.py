"""Validate complete independent reviews and measure pre-adjudication agreement."""
import collections
import json
import math
import sys


def grades(rows):
    result = {}
    for row in rows:
        case = row["id"]
        if case in result:
            raise ValueError("duplicate case")
        values = {}
        for hit in row["candidates"]:
            key = json.dumps({k: v for k, v in hit.items() if k != "grade"}, sort_keys=True)
            if key in values or type(hit["grade"]) is not int or not 0 <= hit["grade"] <= 3:
                raise ValueError("duplicate or incomplete judgment in " + case)
            values[key] = hit["grade"]
        if not values and type(row["noResultCorrect"]) is not bool:
            raise ValueError("unassessed empty result in " + case)
        if not isinstance(row["acceptableIRIs"], list) or not isinstance(row["preferredSources"], list):
            raise ValueError("record acceptable IRIs and preferred sources in " + case)
        result[case] = (values, row["noResultCorrect"], sorted(row["acceptableIRIs"]),
                        sorted(row["preferredSources"]), row["query"], row["field"], row["scope"], row["panel"])
    return result


def compare(left, right):
    if not left or left.keys() != right.keys():
        raise ValueError("unpaired tasks")
    pairs = []
    disagreements = []
    for case in left:
        a, b = left[case][0], right[case][0]
        if a.keys() != b.keys() or left[case][4:] != right[case][4:]:
            raise ValueError("different pools or task context")
        pairs.extend((a[k], b[k]) for k in a)
        if left[case] != right[case]:
            disagreements.append(case)
    n = len(pairs)
    x = collections.Counter(i for i, j in pairs)
    y = collections.Counter(j for i, j in pairs)
    expected = sum(x[i]*y[j]*(i-j)**2 for i in x for j in y)
    observed = sum((i-j)**2 for i, j in pairs)
    return dict(tasks=len(left), gradedPairs=n, exact=sum(i == j for i, j in pairs)/n if n else None,
                quadraticKappa=1 - n * observed / expected if expected else None, adjudicate=sorted(disagreements))


def utility(ordered, pool):
    """Compute utility against all adjudicated choices. Unknown candidates require renewed review."""
    if len(set(ordered)) != len(ordered):
        raise ValueError("duplicate candidate")
    def dcg(values):
        return sum((2**g - 1) / math.log2(i + 2) for i, g in enumerate(values[:5]))
    grades = [pool[k] for k in ordered]
    ideal = dcg(sorted(pool.values(), reverse=True))
    useful = sum(g >= 2 for g in pool.values())
    return dict(ndcg5=dcg(grades)/ideal if ideal else None,
                retained5=sum(g >= 2 for g in grades[:5])/useful if useful else None)


if __name__ == "__main__":
    panels = []
    for path in sys.argv[1:]:
        with open(path) as f:
            panels.append(grades(map(json.loads, f)))
    print(json.dumps(compare(*panels)))
