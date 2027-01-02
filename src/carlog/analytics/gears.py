"""5-speed manual gear ratio clustering, gear timeline, shift RPMs, and lugging per gear."""

from __future__ import annotations

from collections.abc import Sequence
from typing import Any

import numpy as np
import pandas as pd

from carlog.analytics.series import get_active_mask
from carlog.config import BehaviourConfig

# Physical prior ratios (km/h per 1000 RPM) for a 5-speed manual 1.3 DDiS on 215/60 R16 tyres
BREZZA_SEED_RATIOS: tuple[float, ...] = (8.5, 15.5, 23.8, 33.2, 42.5)


def learn_gear_ratios(
    stable_ratios: np.ndarray,
    n_gears: int = 5,
    prior_ratios: Sequence[float] = BREZZA_SEED_RATIOS,
) -> list[float]:
    """Learn 5 manual gear ratios (km/h per 1000 RPM) from stable clutch-engaged samples.

    Maths:
    1. Build a smoothed 1D histogram over [5, 55] km/h per 1000 RPM to locate density peaks.
    2. If all `n_gears` modes are present, refine via 1D k-means starting from those peaks.
    3. If fewer gears were visited (e.g. a short city crawl using only 1st-3rd), snap each
       visited prior centroid to its nearby observations while preserving unvisited priors.
    """
    valid = stable_ratios[(stable_ratios >= 5.0) & (stable_ratios <= 55.0)]
    if len(valid) < 15:
        return [round(float(x), 2) for x in prior_ratios[:n_gears]]

    # 1D histogram peak detection (bin width 0.5)
    edges = np.arange(5.0, 55.5, 0.5)
    counts, _ = np.histogram(valid, bins=edges)
    centers = 0.5 * (edges[:-1] + edges[1:])
    kernel = np.array([0.2, 0.6, 0.2])
    smooth = np.convolve(counts.astype(float), kernel, mode="same")

    min_height = max(2.0, 0.02 * len(valid))
    cand_idxs = [
        i
        for i in range(1, len(smooth) - 1)
        if smooth[i] >= min_height and smooth[i] >= smooth[i - 1] and smooth[i] > smooth[i + 1]
    ]
    # Greedy non-maximum suppression with minimum peak spacing 3.5 km/h per 1000 rpm
    cand_idxs.sort(key=lambda i: smooth[i], reverse=True)
    peaks: list[float] = []
    for idx in cand_idxs:
        c = float(centers[idx])
        if all(abs(c - p) >= 3.5 for p in peaks):
            peaks.append(c)
        if len(peaks) == n_gears:
            break
    peaks.sort()

    if len(peaks) == n_gears:
        centroids = np.array(peaks, dtype=float)
        for _ in range(25):
            dists = np.abs(valid[:, None] - centroids[None, :])
            nearest = np.argmin(dists, axis=1)
            min_dist = dists[np.arange(len(valid)), nearest]
            inliers = min_dist <= (0.18 * centroids[nearest])
            new_c = centroids.copy()
            for g in range(n_gears):
                pts = valid[(nearest == g) & inliers]
                if len(pts) >= 3:
                    new_c[g] = float(np.median(pts))
            new_c.sort()
            if np.max(np.abs(new_c - centroids)) < 1e-3:
                centroids = new_c
                break
            centroids = new_c
        return [round(float(c), 2) for c in centroids]

    # Partial gear coverage: adapt priors that have nearby inliers, preserve unvisited gears
    centroids = np.array(prior_ratios[:n_gears], dtype=float)
    for _ in range(15):
        dists = np.abs(valid[:, None] - centroids[None, :])
        nearest = np.argmin(dists, axis=1)
        min_dist = dists[np.arange(len(valid)), nearest]
        inliers = min_dist <= (0.18 * centroids[nearest])
        for g in range(n_gears):
            pts = valid[(nearest == g) & inliers]
            if len(pts) >= 5:
                centroids[g] = float(np.median(pts))
        centroids.sort()
    return [round(float(c), 2) for c in centroids]


def estimate_gears(
    grid: pd.DataFrame,
    behaviour_cfg: BehaviourConfig,
    prior_ratios: Sequence[float] | None = None,
    n_gears: int = 5,
    dt_s: float = 0.25,
) -> dict[str, Any]:
    """Estimate gear timeline, time in each gear, upshift RPMs, and lugging per gear."""
    if grid.empty or "speed_kmh" not in grid.columns or "rpm" not in grid.columns:
        return {
            "ratios_kmh_per_1000rpm": {},
            "time_in_gear_s": {},
            "time_in_gear_pct": {},
            "avg_upshift_rpm": None,
            "upshifts_by_pair": {},
            "lugging_by_gear_s": {},
        }

    active_leg = get_active_mask(grid)
    prev_active = np.concatenate(([False], active_leg[:-1]))
    speed = grid["speed_kmh"].fillna(0.0).to_numpy(dtype=float)
    rpm = grid["rpm"].fillna(0.0).to_numpy(dtype=float)
    load = (
        grid["engine_load_pct"].fillna(0.0).to_numpy(dtype=float)
        if "engine_load_pct" in grid.columns
        else np.zeros_like(speed)
    )

    with np.errstate(divide="ignore", invalid="ignore"):
        ratio = np.where(active_leg & (rpm >= 600.0), speed / (rpm / 1000.0), 0.0)

    dr = np.where(active_leg & prev_active, np.abs(np.diff(ratio, prepend=ratio[0])), 0.0)
    stable_mask = active_leg & (speed >= 6.0) & (rpm >= 900.0) & (dr <= 1.5) & (ratio >= 5.0) & (ratio <= 55.0)

    seeds = prior_ratios if prior_ratios and len(prior_ratios) == n_gears else BREZZA_SEED_RATIOS
    learned = learn_gear_ratios(ratio[stable_mask], n_gears=n_gears, prior_ratios=seeds)
    centroids = np.array(learned, dtype=float)

    # Assign each step to gear 1..5 if within +-18% of centroid while moving; else 0 (neutral/clutch)
    gears = np.zeros(len(speed), dtype=int)
    engaged_candidates = active_leg & (speed >= 4.0) & (rpm >= 750.0) & (ratio >= 4.5) & (dr <= 2.0)
    if np.any(engaged_candidates):
        cand_ratios = ratio[engaged_candidates]
        dists = np.abs(cand_ratios[:, None] - centroids[None, :])
        nearest = np.argmin(dists, axis=1)
        min_d = dists[np.arange(len(cand_ratios)), nearest]
        matched = min_d <= (0.18 * centroids[nearest])
        assigned = np.where(matched, nearest + 1, 0)
        gears[engaged_candidates] = assigned

    # Debounce brief (< 1.0 s) transient gear matches caused by RPM sweeping during clutch presses
    min_hold_steps = max(2, round(1.0 / dt_s))
    for g_run, r_start, r_end in _gear_runs(gears):
        if g_run != 0 and (r_end - r_start) < min_hold_steps:
            gears[r_start:r_end] = 0

    # Time in each gear
    time_in_gear_s: dict[str, float] = {str(g): round(float((gears == g).sum() * dt_s), 1) for g in range(1, n_gears + 1)}
    neutral_moving_s = round(float((active_leg & (gears == 0) & (speed >= 4.0)).sum() * dt_s), 1)
    total_engaged_s = sum(time_in_gear_s.values())
    time_in_gear_pct = {
        g: round((sec * 100.0 / total_engaged_s), 1) if total_engaged_s > 0 else 0.0
        for g, sec in time_in_gear_s.items()
    }

    # Detect upshift RPMs: when stable gear transitions from g to g+1 within <= 4 s
    max_shift_gap_steps = max(2, round(4.0 / dt_s))
    min_hold_steps = max(2, round(1.0 / dt_s))
    upshift_rpms: dict[str, list[float]] = {}
    all_upshift_rpms: list[float] = []

    runs = _gear_runs(gears)
    for idx in range(len(runs) - 1):
        g_curr, start_c, end_c = runs[idx]
        if g_curr == 0 or (end_c - start_c) < min_hold_steps:
            continue
        # Look ahead across optional brief neutral/clutch run (gear 0)
        next_run = runs[idx + 1]
        if next_run[0] == 0 and idx + 2 < len(runs) and (next_run[2] - next_run[1]) <= max_shift_gap_steps:
            next_run = runs[idx + 2]
        g_next, start_n, end_n = next_run
        if g_next == g_curr + 1 and (end_n - start_n) >= min_hold_steps:
            # Peak RPM in the final 1.5 s of g_curr before clutch disengagement
            lookback = max(start_c, end_c - max(2, round(1.5 / dt_s)))
            shift_rpm = float(np.max(rpm[lookback:end_c]))
            key = f"{g_curr}->{g_next}"
            upshift_rpms.setdefault(key, []).append(shift_rpm)
            all_upshift_rpms.append(shift_rpm)

    upshifts_summary = {
        k: {"count": len(vals), "avg_rpm": round(float(np.mean(vals)), 0)}
        for k, vals in upshift_rpms.items()
    }
    avg_upshift = round(float(np.mean(all_upshift_rpms)), 0) if all_upshift_rpms else None

    # Lugging time per gear
    lug_mask = active_leg & (speed >= 8.0) & (rpm > 400.0) & (rpm < behaviour_cfg.lug_rpm) & (load > behaviour_cfg.lug_load_pct)
    lugging_by_gear_s = {
        str(g): round(float(((gears == g) & lug_mask).sum() * dt_s), 1)
        for g in range(1, n_gears + 1)
    }

    return {
        "ratios_kmh_per_1000rpm": {str(i + 1): learned[i] for i in range(n_gears)},
        "time_in_gear_s": time_in_gear_s,
        "neutral_coast_s": neutral_moving_s,
        "time_in_gear_pct": time_in_gear_pct,
        "avg_upshift_rpm": avg_upshift,
        "upshifts_by_pair": upshifts_summary,
        "lugging_by_gear_s": {k: v for k, v in lugging_by_gear_s.items() if v > 0},
    }


def _gear_runs(gears: np.ndarray) -> list[tuple[int, int, int]]:
    """Return contiguous (gear, start_idx, end_idx_exclusive) runs."""
    if len(gears) == 0:
        return []
    runs: list[tuple[int, int, int]] = []
    cur = int(gears[0])
    start = 0
    for i in range(1, len(gears)):
        g = int(gears[i])
        if g != cur:
            runs.append((cur, start, i))
            cur = g
            start = i
    runs.append((cur, start, len(gears)))
    return runs
