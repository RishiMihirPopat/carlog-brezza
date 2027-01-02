"""Shared time-series resampling and contiguous-run utilities for CarLog analytics."""

from __future__ import annotations

from collections.abc import Sequence

import numpy as np
import pandas as pd

FAST_METRICS = {
    "speed_kmh",
    "rpm",
    "engine_load_pct",
    "map_kpa",
    "maf_gps",
    "pedal_pct",
    "fuel_rate_lph",
    "inj_qty_mm3",
    "accel_long_ms2",
}


MAX_GRID_STEPS = 288_000  # 20 hours at 4 Hz (0.25 s)
SESSION_GAP_THRESHOLD_S = 15.0


def get_active_mask(grid: pd.DataFrame) -> np.ndarray:
    """Return boolean active-leg mask for `grid`, defaulting to all-True for manually built frames."""
    raw = grid.attrs.get("active_mask")
    if raw is not None and len(raw) == len(grid):
        return np.asarray(raw, dtype=bool)
    return np.ones(len(grid), dtype=bool)


def _active_leg_slices(active_mask: np.ndarray) -> list[tuple[int, int]]:
    slices: list[tuple[int, int]] = []
    n = len(active_mask)
    i = 0
    while i < n:
        if not active_mask[i]:
            i += 1
            continue
        start = i
        while i < n and active_mask[i]:
            i += 1
        slices.append((start, i))
    return slices


def samples_to_grid(
    samples: Sequence[tuple[float, str, float]],
    freq_s: float = 0.25,
    max_steps: int = MAX_GRID_STEPS,
) -> pd.DataFrame:
    """Pivot raw (t, pid, value) rows onto a uniform 250 ms time grid (indexed by float seconds).

    Fast sensors interpolate across short gaps (<= 4 s) within each active leg;
    slow/medium sensors forward-fill within each active leg first. Parked breaks
    > SESSION_GAP_THRESHOLD_S are flagged False in `grid.attrs["active_mask"]`.
    """
    if not samples or freq_s <= 0.0:
        return pd.DataFrame()

    df = pd.DataFrame(samples, columns=["t", "pid", "value"])
    df["t"] = pd.to_numeric(df["t"], errors="coerce")
    df["value"] = pd.to_numeric(df["value"], errors="coerce")
    df = df[
        np.isfinite(df["t"].to_numpy(dtype=float))
        & np.isfinite(df["value"].to_numpy(dtype=float))
    ]
    if df.empty:
        return pd.DataFrame()

    df = df.sort_values("t")
    t_min = float(df["t"].iloc[0])
    t_max = float(df["t"].iloc[-1])

    # Guard against clock jumps / outlier timestamps allocating massive dense grids
    max_span_s = max(0.0, (max_steps - 1) * freq_s)
    if (t_max - t_min) > max_span_s:
        t_med = float(df["t"].median())
        half_span = max_span_s / 2.0
        df = df[(df["t"] >= t_med - half_span) & (df["t"] <= t_med + half_span)]
        if df.empty:
            return pd.DataFrame()
        t_min = float(df["t"].iloc[0])
        t_max = float(df["t"].iloc[-1])

    if t_max - t_min < freq_s:
        pivoted = df.pivot_table(
            index=pd.Series(np.zeros(len(df), dtype=int), index=df.index),
            columns="pid",
            values="value",
            aggfunc="mean",
        )
        pivoted.index = pd.Index([t_min], name="t")
        pivoted.attrs["active_mask"] = np.ones(len(pivoted), dtype=bool)
        pivoted.attrs["leg_count"] = 1
        pivoted.attrs["paused_s"] = 0.0
        return pivoted

    n_steps = min(max_steps, int(np.floor((t_max - t_min) / freq_s)) + 1)
    grid_t = t_min + np.arange(n_steps, dtype=float) * freq_s

    # Detect active driving legs separated by parked breaks > SESSION_GAP_THRESHOLD_S
    times = df["t"].to_numpy(dtype=float)
    legs: list[tuple[float, float]] = []
    leg_start_t = float(times[0])
    leg_end_t = float(times[0])
    for tk_val in times[1:]:
        tk = float(tk_val)
        if tk - leg_end_t > SESSION_GAP_THRESHOLD_S:
            legs.append((leg_start_t, leg_end_t))
            leg_start_t = tk
        leg_end_t = tk
    legs.append((leg_start_t, leg_end_t))

    leg_count = len(legs)
    paused_s = sum(max(0.0, legs[i][0] - legs[i - 1][1]) for i in range(1, leg_count))
    active_mask = np.zeros(n_steps, dtype=bool)
    half_dt = freq_s * 0.5
    leg_idx = 0
    for i in range(n_steps):
        ti = float(grid_t[i])
        while leg_idx < leg_count and ti > legs[leg_idx][1] + half_dt:
            leg_idx += 1
        if leg_idx < leg_count and ti >= legs[leg_idx][0] - half_dt:
            active_mask[i] = True

    # Bin timestamps onto nearest 250 ms grid point
    df["bin_idx"] = np.clip(
        np.rint((df["t"].to_numpy() - t_min) / freq_s).astype(int),
        0,
        n_steps - 1,
    )
    pivoted = df.pivot_table(index="bin_idx", columns="pid", values="value", aggfunc="mean")
    pivoted = pivoted.reindex(range(n_steps))
    pivoted.index = pd.Index(grid_t, name="t")

    max_fast_gap = max(1, round(4.0 / freq_s))
    leg_slices = _active_leg_slices(active_mask)
    for col in pivoted.columns:
        if col in FAST_METRICS:
            values = pivoted[col].to_numpy(dtype=float, copy=True)
            for start, end in leg_slices:
                seg = pd.Series(values[start:end]).interpolate(method="linear", limit=max_fast_gap)
                values[start:end] = seg.to_numpy(dtype=float)
            values[~active_mask] = np.nan
            pivoted[col] = values
        else:
            values = pivoted[col].to_numpy(dtype=float, copy=True)
            for start, end in leg_slices:
                seg = pd.Series(values[start:end]).ffill().bfill()
                values[start:end] = seg.to_numpy(dtype=float)
            pivoted[col] = pd.Series(values, index=pivoted.index).ffill().bfill()

    pivoted.attrs["active_mask"] = active_mask
    pivoted.attrs["leg_count"] = leg_count
    pivoted.attrs["paused_s"] = round(paused_s, 1)
    return pivoted


def contiguous_runs(
    mask: pd.Series,
    min_duration_s: float,
    dt_s: float = 0.25,
) -> list[tuple[float, float]]:
    """Find contiguous True intervals in a boolean Series indexed by epoch seconds (t).

    Interval duration is (t_end - t_start + dt_s); returns (t_start, t_end + dt_s) pairs
    whose duration is >= min_duration_s.
    """
    if mask.empty:
        return []
    vals = mask.fillna(False).to_numpy(dtype=bool)
    times = mask.index.to_numpy(dtype=float)
    runs: list[tuple[float, float]] = []

    in_run = False
    start_idx = 0
    for i, flag in enumerate(vals):
        if flag and not in_run:
            in_run = True
            start_idx = i
        elif not flag and in_run:
            in_run = False
            t0 = float(times[start_idx])
            t1 = float(times[i - 1]) + dt_s
            if (t1 - t0) + 1e-9 >= min_duration_s:
                runs.append((t0, t1))

    if in_run:
        t0 = float(times[start_idx])
        t1 = float(times[len(vals) - 1]) + dt_s
        if (t1 - t0) + 1e-9 >= min_duration_s:
            runs.append((t0, t1))

    return runs
