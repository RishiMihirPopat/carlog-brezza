"""Core trip summary metrics: distance, moving vs idle time, speed bands, stops, city/highway."""

from __future__ import annotations

import numpy as np
import pandas as pd

from carlog.analytics.series import get_active_mask
from carlog.types import TripSummaryStats

SPEED_BANDS: tuple[tuple[str, float, float], ...] = (
    ("0-40", 0.0, 40.0),
    ("40-80", 40.0, 80.0),
    ("80-100", 80.0, 100.0),
    ("100-120", 100.0, 120.0),
    ("120+", 120.0, float("inf")),
)


def compute_trip_summary(
    grid: pd.DataFrame,
    distance_factor: float = 1.0,
    dt_s: float = 0.25,
) -> TripSummaryStats:
    """Compute core distance, duration, speed distribution, stops/km, and drive classification.

    Maths:
    - raw_distance_km = sum((speed_kmh / 3600) * dt_s)
    - distance_km = raw_distance_km * distance_factor
    """
    if grid.empty or "speed_kmh" not in grid.columns:
        return {
            "duration_s": 0.0,
            "raw_distance_km": 0.0,
            "distance_km": 0.0,
            "moving_s": 0.0,
            "idle_s": 0.0,
            "avg_speed_kmh": 0.0,
            "avg_moving_speed_kmh": 0.0,
            "max_speed_kmh": 0.0,
            "max_rpm": 0.0,
            "avg_rpm": 0.0,
            "stop_count": 0,
            "stops_per_km": 0.0,
            "speed_bands_s": {b[0]: 0.0 for b in SPEED_BANDS},
            "speed_bands_pct": {b[0]: 0.0 for b in SPEED_BANDS},
            "drive_type": "city",
            "leg_count": 0,
            "paused_s": 0.0,
        }

    active_leg_arr = get_active_mask(grid)
    active_leg = pd.Series(active_leg_arr, index=grid.index)
    leg_count = int(grid.attrs.get("leg_count", 1))
    paused_s = float(grid.attrs.get("paused_s", 0.0))

    speed = grid["speed_kmh"].fillna(0.0).clip(lower=0.0)
    rpm = (
        grid["rpm"].fillna(0.0).clip(lower=0.0)
        if "rpm" in grid.columns
        else pd.Series(np.where(speed > 0, 1500.0, 750.0), index=grid.index)
    )

    # Trim trailing engine-off grace samples (rpm == 0 and stationary) so parking does not
    # inflate duration_s or speed bands when recomputing historical trips.
    active_mask = active_leg & ((rpm > 0.0) | (speed >= 1.0))
    active_positions = np.flatnonzero(active_mask.to_numpy(dtype=bool))
    if len(active_positions) > 0:
        last_active_pos = int(active_positions[-1])
        speed = speed.iloc[: last_active_pos + 1]
        rpm = rpm.iloc[: last_active_pos + 1]
        active_leg = active_leg.iloc[: last_active_pos + 1]
        active_mask = active_mask.iloc[: last_active_pos + 1]
        active_leg_arr = active_leg_arr[: last_active_pos + 1]

    duration_s = float(max(dt_s, int(active_leg_arr.sum()) * dt_s))

    raw_distance_km = float((speed.to_numpy()[active_leg_arr] / 3600.0).sum() * dt_s)
    distance_km = raw_distance_km * distance_factor

    moving_mask = active_leg & (speed >= 1.0)
    idle_mask = active_leg & (speed < 1.0) & (rpm > 300.0)
    moving_s = float(moving_mask.sum() * dt_s)
    idle_s = float(idle_mask.sum() * dt_s)

    avg_speed_kmh = (distance_km / (duration_s / 3600.0)) if duration_s > 0 else 0.0
    avg_moving_speed_kmh = (distance_km / (moving_s / 3600.0)) if moving_s > 0 else 0.0
    active_speeds = speed.to_numpy()[active_leg_arr]
    max_speed_kmh = float(active_speeds.max()) if len(active_speeds) > 0 else 0.0

    running_rpm = rpm[active_leg & (rpm > 0)]
    max_rpm = float(running_rpm.max()) if not running_rpm.empty else 0.0
    avg_rpm = float(running_rpm.mean()) if not running_rpm.empty else 0.0

    # Count stops: car reached >= 10 km/h, then stayed < 1 km/h for >= 2.0 s
    stop_count = _count_stops(speed.to_numpy(), active_leg_arr, dt_s=dt_s)
    stops_per_km = (stop_count / distance_km) if distance_km >= 0.2 else 0.0

    # Speed bands (measured over active/running trip time)
    bands_s: dict[str, float] = {}
    for label, lo, hi in SPEED_BANDS:
        if hi == float("inf"):
            in_band = active_mask & (speed >= lo)
        else:
            in_band = active_mask & (speed >= lo) & (speed < hi)
        bands_s[label] = round(float(in_band.sum() * dt_s), 1)

    total_band_s = max(1e-6, sum(bands_s.values()))
    bands_pct = {k: round(v * 100.0 / total_band_s, 1) for k, v in bands_s.items()}

    # Classify city / highway / mixed
    highway_moving_s = float((active_leg & (speed >= 70.0)).sum() * dt_s)
    highway_share = (highway_moving_s / moving_s) if moving_s > 0 else 0.0
    if highway_share >= 0.50 and stops_per_km < 0.35:
        drive_type = "highway"
    elif avg_moving_speed_kmh < 35.0 or stops_per_km >= 0.8:
        drive_type = "city"
    else:
        drive_type = "mixed"

    return {
        "duration_s": round(duration_s, 1),
        "raw_distance_km": round(raw_distance_km, 3),
        "distance_km": round(distance_km, 3),
        "moving_s": round(moving_s, 1),
        "idle_s": round(idle_s, 1),
        "avg_speed_kmh": round(avg_speed_kmh, 1),
        "avg_moving_speed_kmh": round(avg_moving_speed_kmh, 1),
        "max_speed_kmh": round(max_speed_kmh, 1),
        "max_rpm": round(max_rpm, 0),
        "avg_rpm": round(avg_rpm, 0),
        "stop_count": stop_count,
        "stops_per_km": round(stops_per_km, 2),
        "speed_bands_s": bands_s,
        "speed_bands_pct": bands_pct,
        "drive_type": drive_type,
        "leg_count": leg_count,
        "paused_s": round(paused_s, 1),
    }


def _count_stops(speed_arr: np.ndarray, active_leg: np.ndarray, dt_s: float) -> int:
    min_stop_steps = max(1, round(2.0 / dt_s))
    was_cruising = False
    stopped_steps = 0
    stops = 0
    counted_this_stop = False

    for v, active in zip(speed_arr, active_leg, strict=True):
        if not active:
            was_cruising = False
            stopped_steps = 0
            counted_this_stop = False
            continue
        if v >= 10.0:
            was_cruising = True
            stopped_steps = 0
            counted_this_stop = False
        elif v < 1.0 and was_cruising:
            stopped_steps += 1
            if stopped_steps >= min_stop_steps and not counted_this_stop:
                stops += 1
                counted_this_stop = True
        elif v >= 3.0:
            stopped_steps = 0

    return stops
