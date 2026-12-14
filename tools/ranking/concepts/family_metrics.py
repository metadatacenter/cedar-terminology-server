"""Offline independent template-family evaluation metrics for frozen within-label ontology ranking.

Python 3.11+ standard library only. Deterministic, input-order invariant, and JSON-safe.
No raw row identifiers, family names, or group strings appear in aggregate outputs.
"""

from __future__ import annotations

from collections import defaultdict
from dataclasses import dataclass
from fractions import Fraction
import math
import random
from typing import Any, Iterable

REQUIRED_STR_KEYS = ("id", "family", "group", "target", "baseline", "predicted")
ALL_REQUIRED_KEYS = frozenset((*REQUIRED_STR_KEYS, "controls"))
EPS = 1e-12


@dataclass(frozen=True)
class _Row:
    id: str
    family: str
    group: str
    target: str
    baseline: str
    predicted: str
    controls: tuple[str, ...]


def _require_nonempty_str(value: Any, field: str, idx: int) -> str:
    if type(value) is not str or value.strip() == "":
        raise ValueError(f"row[{idx}]: field {field!r} must be a non-empty string")
    return value.strip()


def _validate_rows(rows: Any) -> list[_Row]:
    if rows is None or isinstance(rows, (str, bytes, dict)):
        raise ValueError("rows must be an iterable of row dicts")
    try:
        items = list(rows)
    except TypeError as exc:
        raise ValueError("rows must be an iterable of row dicts") from exc

    seen_ids: set[str] = set()
    parsed: list[_Row] = []
    for idx, obj in enumerate(items):
        if type(obj) is not dict:
            raise ValueError(f"row[{idx}]: expected dict, got {type(obj).__name__}")
        missing = sorted(ALL_REQUIRED_KEYS - obj.keys())
        if missing:
            raise ValueError(f"row[{idx}]: missing required keys {missing}")

        rid = _require_nonempty_str(obj["id"], "id", idx)
        if rid in seen_ids:
            raise ValueError(f"row[{idx}]: duplicate id {rid!r}")
        seen_ids.add(rid)

        family = _require_nonempty_str(obj["family"], "family", idx)
        group = _require_nonempty_str(obj["group"], "group", idx)
        target = _require_nonempty_str(obj["target"], "target", idx).upper()
        baseline = _require_nonempty_str(obj["baseline"], "baseline", idx).upper()
        predicted = _require_nonempty_str(obj["predicted"], "predicted", idx).upper()

        raw_controls = obj["controls"]
        if type(raw_controls) is not list:
            raise ValueError(f"row[{idx}]: field 'controls' must be a list of strings")
        controls: list[str] = []
        for cidx, ctrl in enumerate(raw_controls):
            if type(ctrl) is not str or ctrl.strip() == "":
                raise ValueError(f"row[{idx}]: controls[{cidx}] must be a non-empty string")
            controls.append(ctrl.strip().upper())

        parsed.append(
            _Row(
                id=rid,
                family=family,
                group=group,
                target=target,
                baseline=baseline,
                predicted=predicted,
                controls=tuple(controls),
            )
        )

    # Canonical sort guarantees bit-for-bit input-order invariance.
    parsed.sort(key=lambda r: r.id)
    return parsed


def _percentile(sorted_vals: list[float], p: float) -> float:
    if len(sorted_vals) == 1:
        return sorted_vals[0]
    pos = p * (len(sorted_vals) - 1)
    lo = math.floor(pos)
    hi = math.ceil(pos)
    if lo == hi:
        return sorted_vals[lo]
    frac = pos - lo
    return sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac


def _safe_mean(vals: list[float]) -> float | None:
    return (sum(vals) / len(vals)) if vals else None


def _safe_ratio(num: int | float, den: int | float) -> float | None:
    return (num / den) if den > 0 else None


def _paired_counts(deltas: Iterable[float]) -> dict[str, int]:
    wins = losses = ties = 0
    for d in deltas:
        if d > EPS:
            wins += 1
        elif d < -EPS:
            losses += 1
        else:
            ties += 1
    return {"wins": wins, "losses": losses, "ties": ties}


def _paired_family_comparison(
    pairs_by_family: dict[str, list[tuple[float, float]]],
    *,
    seed: int,
    draws: int,
    include_lofo: bool = False,
) -> dict[str, Any]:
    """Compare (metric_a, metric_b) reporting micro & equal-family means, delta = a - b, and family bootstrap CI."""
    families = sorted(pairs_by_family.keys())
    n_fam = len(families)
    if n_fam == 0:
        out: dict[str, Any] = {
            "rows": 0,
            "families": 0,
            "micro": {
                "a": None,
                "b": None,
                "delta": None,
                "ci95_delta": None,
                "paired_rows": {"wins": 0, "losses": 0, "ties": 0},
            },
            "equal_family": {
                "a": None,
                "b": None,
                "delta": None,
                "ci95_delta": None,
                "family_outcomes": {"wins": 0, "losses": 0, "ties": 0},
            },
        }
        if include_lofo:
            out["leave_one_family_out"] = {
                "micro_delta_min": None,
                "micro_delta_max": None,
                "equal_family_delta_min": None,
                "equal_family_delta_max": None,
            }
        return out

    # Pre-aggregate per family in canonical sorted order.
    fam_n: list[int] = []
    fam_a_sum: list[float] = []
    fam_b_sum: list[float] = []
    fam_d_sum: list[float] = []
    fam_a_mean: list[float] = []
    fam_b_mean: list[float] = []
    fam_d_mean: list[float] = []
    row_deltas: list[float] = []

    for fam in families:
        pts = pairs_by_family[fam]
        k = len(pts)
        sa = sum(a for a, _ in pts)
        sb = sum(b for _, b in pts)
        sd = sum(a - b for a, b in pts)
        fam_n.append(k)
        fam_a_sum.append(sa)
        fam_b_sum.append(sb)
        fam_d_sum.append(sd)
        fam_a_mean.append(sa / k)
        fam_b_mean.append(sb / k)
        fam_d_mean.append(sd / k)
        row_deltas.extend(a - b for a, b in pts)

    total_rows = sum(fam_n)
    micro_a = sum(fam_a_sum) / total_rows
    micro_b = sum(fam_b_sum) / total_rows
    micro_delta = sum(fam_d_sum) / total_rows

    eq_a = sum(fam_a_mean) / n_fam
    eq_b = sum(fam_b_mean) / n_fam
    eq_delta = sum(fam_d_mean) / n_fam

    micro_ci: dict[str, float] | None = None
    eq_ci: dict[str, float] | None = None
    if draws > 0:
        rng = random.Random(seed)
        boot_micro: list[float] = []
        boot_eq: list[float] = []
        for _ in range(draws):
            m_num = 0.0
            m_den = 0
            e_sum = 0.0
            for _ in range(n_fam):
                idx = rng.randrange(n_fam)
                m_num += fam_d_sum[idx]
                m_den += fam_n[idx]
                e_sum += fam_d_mean[idx]
            boot_micro.append(m_num / m_den)
            boot_eq.append(e_sum / n_fam)
        boot_micro.sort()
        boot_eq.sort()
        micro_ci = {
            "low": _percentile(boot_micro, 0.025),
            "high": _percentile(boot_micro, 0.975),
        }
        eq_ci = {
            "low": _percentile(boot_eq, 0.025),
            "high": _percentile(boot_eq, 0.975),
        }

    result: dict[str, Any] = {
        "rows": total_rows,
        "families": n_fam,
        "micro": {
            "a": micro_a,
            "b": micro_b,
            "delta": micro_delta,
            "ci95_delta": micro_ci,
            "paired_rows": _paired_counts(row_deltas),
        },
        "equal_family": {
            "a": eq_a,
            "b": eq_b,
            "delta": eq_delta,
            "ci95_delta": eq_ci,
            "family_outcomes": _paired_counts(fam_d_mean),
        },
    }

    if include_lofo:
        if n_fam < 2:
            result["leave_one_family_out"] = {
                "micro_delta_min": None,
                "micro_delta_max": None,
                "equal_family_delta_min": None,
                "equal_family_delta_max": None,
            }
        else:
            tot_d = sum(fam_d_sum)
            tot_eq_d = sum(fam_d_mean)
            lofo_micro = [
                (tot_d - fam_d_sum[i]) / (total_rows - fam_n[i])
                for i in range(n_fam)
            ]
            lofo_eq = [
                (tot_eq_d - fam_d_mean[i]) / (n_fam - 1)
                for i in range(n_fam)
            ]
            result["leave_one_family_out"] = {
                "micro_delta_min": min(lofo_micro),
                "micro_delta_max": max(lofo_micro),
                "equal_family_delta_min": min(lofo_eq),
                "equal_family_delta_max": max(lofo_eq),
            }

    return result


def _relabel(comp: dict[str, Any], a_name: str, b_name: str) -> dict[str, Any]:
    out = dict(comp)
    for key in ("micro", "equal_family"):
        sec = dict(comp[key])
        a_val = sec.pop("a")
        b_val = sec.pop("b")
        out[key] = {a_name: a_val, b_name: b_val, **sec}
    return out


def _compute_lofo_popularity(rows: list[_Row]) -> list[tuple[_Row, str, bool, bool, bool]]:
    """Return (row, pop_pred, has_other_family, has_unique_winner, is_tie) per row.

    Each OTHER family in the same group receives 1 exact Fraction vote split equally across
    that family's distinct target sources in that group. Ties or absence of other families
    fall back to the row's baseline source.
    """
    # Map group -> family -> set of distinct targets in that group.
    group_family_targets: dict[str, dict[str, set[str]]] = defaultdict(lambda: defaultdict(set))
    for r in rows:
        group_family_targets[r.group][r.family].add(r.target)

    # Precompute total group votes per source and per-family contributions for O(1) LOFO subtraction.
    group_total_votes: dict[str, dict[str, Fraction]] = {}
    group_fam_contrib: dict[str, dict[str, dict[str, Fraction]]] = {}
    for grp, fam_map in group_family_targets.items():
        totals: dict[str, Fraction] = defaultdict(Fraction)
        contribs: dict[str, dict[str, Fraction]] = {}
        for fam, targets in fam_map.items():
            share = Fraction(1, len(targets))
            c = {t: share for t in targets}
            contribs[fam] = c
            for t in targets:
                totals[t] += share
        group_total_votes[grp] = dict(totals)
        group_fam_contrib[grp] = contribs

    out: list[tuple[_Row, str, bool, bool, bool]] = []
    for r in rows:
        fam_map = group_family_targets[r.group]
        if len(fam_map) <= 1:
            out.append((r, r.baseline, False, False, False))
            continue

        totals = group_total_votes[r.group]
        own = group_fam_contrib[r.group][r.family]
        other_votes: dict[str, Fraction] = {}
        for src, total_v in totals.items():
            rem = total_v - own.get(src, Fraction(0))
            if rem > 0:
                other_votes[src] = rem

        if not other_votes:
            out.append((r, r.baseline, False, False, False))
            continue

        max_v = max(other_votes.values())
        winners = [src for src, v in other_votes.items() if v == max_v]
        if len(winners) == 1:
            out.append((r, winners[0], True, True, False))
        else:
            out.append((r, r.baseline, True, False, True))
    return out


def summarize(rows: Iterable[dict[str, Any]], *, seed: int = 42, draws: int = 5000) -> dict[str, Any]:
    """Summarize independent template-family ontology ranking metrics for one cohort."""
    if type(seed) is not int:
        raise ValueError("seed must be an int")
    if type(draws) is not int or draws < 0:
        raise ValueError("draws must be a non-negative int")

    parsed = _validate_rows(rows)
    n_rows = len(parsed)
    families = sorted({r.family for r in parsed})
    groups = sorted({r.group for r in parsed})

    supported = [r for r in parsed if r.controls]
    changed = sum(1 for r in parsed if r.predicted != r.baseline)

    # 1. Overall: predicted vs. baseline
    overall_by_fam: dict[str, list[tuple[float, float]]] = defaultdict(list)
    for r in parsed:
        overall_by_fam[r.family].append((float(r.predicted == r.target), float(r.baseline == r.target)))
    overall = _relabel(
        _paired_family_comparison(overall_by_fam, seed=seed, draws=draws, include_lofo=True),
        "predicted_top1",
        "baseline_top1",
    )

    # 2. Matched donor-context controls (supported subset only)
    ctrl_by_fam: dict[str, list[tuple[float, float]]] = defaultdict(list)
    ctrl_base_hits: list[float] = []
    distinguishable_rows = 0
    all_differ_rows = 0
    ctrl_preds_total = 0
    ctrl_preds_differing = 0
    per_row_dist_rates: list[float] = []

    for r in supported:
        n_c = len(r.controls)
        donor_hits = sum(1 for c in r.controls if c == r.target)
        donor_diff = sum(1 for c in r.controls if c != r.predicted)
        ctrl_preds_total += n_c
        ctrl_preds_differing += donor_diff
        if donor_diff > 0:
            distinguishable_rows += 1
        if donor_diff == n_c:
            all_differ_rows += 1
        per_row_dist_rates.append(donor_diff / n_c)
        ctrl_base_hits.append(float(r.baseline == r.target))
        ctrl_by_fam[r.family].append((float(r.predicted == r.target), donor_hits / n_c))

    controls_comp = _relabel(
        _paired_family_comparison(ctrl_by_fam, seed=seed + 1, draws=draws, include_lofo=False),
        "real_top1",
        "expected_donor_top1",
    )
    controls_section = {
        "supported_rows": len(supported),
        "unsupported_rows": n_rows - len(supported),
        "support_rate": _safe_ratio(len(supported), n_rows),
        "supported_families": len(ctrl_by_fam),
        "supported_groups": len({r.group for r in supported}),
        "baseline_top1_on_supported": _safe_mean(ctrl_base_hits),
        "distinguishable_rows": distinguishable_rows,
        "distinguishable_row_rate": _safe_ratio(distinguishable_rows, len(supported)),
        "all_controls_differ_rows": all_differ_rows,
        "expected_distinguishable_rate": _safe_mean(per_row_dist_rates),
        "control_predictions_total": ctrl_preds_total,
        "control_predictions_differing": ctrl_preds_differing,
        "control_prediction_differing_rate": _safe_ratio(ctrl_preds_differing, ctrl_preds_total),
        "real_vs_donor": controls_comp,
    }

    # 3. Leave-one-family-out popularity predictor & switched groups
    lofo_rows = _compute_lofo_popularity(parsed)

    other_fam_rows = sum(1 for _, _, has_other, _, _ in lofo_rows if has_other)
    unique_winner_rows = sum(1 for _, _, _, has_win, _ in lofo_rows if has_win)
    tied_rows = sum(1 for _, _, _, _, is_tie in lofo_rows if is_tie)
    no_other_rows = n_rows - other_fam_rows
    pop_changed_rows = sum(1 for r, pop, _, _, _ in lofo_rows if pop != r.baseline)

    def _build_lofo_slice(
        subset: list[tuple[_Row, str, bool, bool, bool]],
        slice_seed: int,
    ) -> dict[str, Any]:
        pop_vs_base: dict[str, list[tuple[float, float]]] = defaultdict(list)
        real_vs_pop: dict[str, list[tuple[float, float]]] = defaultdict(list)
        real_vs_base: dict[str, list[tuple[float, float]]] = defaultdict(list)
        for r, pop, _, _, _ in subset:
            bh = float(r.baseline == r.target)
            ph = float(pop == r.target)
            rh = float(r.predicted == r.target)
            pop_vs_base[r.family].append((ph, bh))
            real_vs_pop[r.family].append((rh, ph))
            real_vs_base[r.family].append((rh, bh))
        return {
            "rows": len(subset),
            "families": len(pop_vs_base),
            "groups": len({r.group for r, *_ in subset}),
            "popularity_vs_baseline": _relabel(
                _paired_family_comparison(pop_vs_base, seed=slice_seed, draws=draws),
                "popularity_top1",
                "baseline_top1",
            ),
            "real_vs_popularity": _relabel(
                _paired_family_comparison(real_vs_pop, seed=slice_seed + 10, draws=draws),
                "real_top1",
                "popularity_top1",
            ),
            "real_vs_baseline": _relabel(
                _paired_family_comparison(real_vs_base, seed=slice_seed + 20, draws=draws),
                "real_top1",
                "baseline_top1",
            ),
        }

    covered_subset = [item for item in lofo_rows if item[3]]
    switched_subset = [item for item in lofo_rows if item[3] and item[1] != item[0].target]
    aligned_subset = [item for item in lofo_rows if item[3] and item[1] == item[0].target]

    lofo_section = {
        "coverage": {
            "rows_with_other_family": other_fam_rows,
            "other_family_rate": _safe_ratio(other_fam_rows, n_rows),
            "rows_with_unique_winner": unique_winner_rows,
            "unique_winner_rate": _safe_ratio(unique_winner_rows, n_rows),
            "rows_tied_fallback": tied_rows,
            "rows_no_other_family_fallback": no_other_rows,
            "rows_changed_from_baseline": pop_changed_rows,
        },
        "all": _build_lofo_slice(lofo_rows, seed + 100),
        "covered": _build_lofo_slice(covered_subset, seed + 200),
        "switched": _build_lofo_slice(switched_subset, seed + 300),
        "aligned": _build_lofo_slice(aligned_subset, seed + 400),
    }

    return {
        "metadata": {
            "seed": seed,
            "draws": draws,
        },
        "counts": {
            "rows": n_rows,
            "families": len(families),
            "groups": len(groups),
            "supported_rows": len(supported),
            "unsupported_rows": n_rows - len(supported),
            "supported_families": len(ctrl_by_fam),
            "changed_rows": changed,
            "changed_rate": _safe_ratio(changed, n_rows),
        },
        "overall": overall,
        "controls": controls_section,
        "lofo_popularity": lofo_section,
    }
