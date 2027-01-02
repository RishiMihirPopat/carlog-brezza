"""Driving behaviour event detection and transparent Eco Score (0-100) for a 1.3 diesel."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import pandas as pd

from carlog.analytics.series import contiguous_runs, get_active_mask
from carlog.config import BehaviourConfig
from carlog.types import BehaviourSummary

ECO_PENALTY_WEIGHTS: dict[str, float] = {
    "harsh_brake_per_100km": 2.5,
    "harsh_accel_per_100km": 2.0,
    "lugging_min_per_100km": 3.0,
    "over_rev_min_per_100km": 3.0,
    "cold_abuse_min_per_100km": 4.0,
    "idle_pct_above_10": 0.6,
    "hot_turbo_shutdown": 5.0,
}


@dataclass(frozen=True)
class DrivingEvent:
    type: str
    t_start: float
    t_end: float
    severity: float
    details: dict[str, Any]

    def to_dict(self) -> dict[str, Any]:
        return {
            "type": self.type,
            "t_start": round(self.t_start, 2),
            "t_end": round(self.t_end, 2),
            "severity": round(self.severity, 2),
            "details": self.details,
        }


def detect_harsh_events(
    grid: pd.DataFrame,
    cfg: BehaviourConfig,
    dt_s: float = 0.25,
) -> list[DrivingEvent]:
    """Detect harsh acceleration and harsh braking from smoothed speed (or accelerometer if present).

    Maths:
    - Smooth speed with 1 s rolling mean, convert km/h -> m/s (divide by 3.6)
    - accel [m/s^2] = dv / dt
    - Flag contiguous runs >= 1.0 s above harsh_accel_ms2 or below -harsh_brake_ms2
    """
    if grid.empty:
        return []

    active_leg_arr = get_active_mask(grid)
    active_leg = pd.Series(active_leg_arr, index=grid.index)
    prev_active = active_leg.shift(1, fill_value=False)

    if "accel_long_ms2" in grid.columns and grid["accel_long_ms2"].notna().any():
        accel = grid["accel_long_ms2"].where(active_leg).rolling(
            window=max(1, round(0.5 / dt_s)), min_periods=1
        ).mean()
        accel = accel.where(active_leg, 0.0)
        source = "accelerometer"
    elif "speed_kmh" in grid.columns:
        win = max(1, round(1.0 / dt_s))
        v_ms = (
            grid["speed_kmh"]
            .where(active_leg)
            .interpolate(limit=8)
            .rolling(window=win, min_periods=1)
            .mean()
        ) / 3.6
        accel = (v_ms.diff() / dt_s).where(active_leg & prev_active, 0.0)
        source = "obd_speed"
    else:
        return []

    events: list[DrivingEvent] = []
    for kind, mask in (
        ("harsh_accel", active_leg & (accel > cfg.harsh_accel_ms2)),
        ("harsh_brake", active_leg & (accel < -cfg.harsh_brake_ms2)),
    ):
        for t0, t1 in contiguous_runs(mask, min_duration_s=1.0, dt_s=dt_s):
            seg = accel.loc[(accel.index >= t0) & (accel.index < t1)]
            peak = float(seg.abs().max()) if not seg.empty else 0.0
            events.append(
                DrivingEvent(
                    type=kind,
                    t_start=t0,
                    t_end=t1,
                    severity=peak,
                    details={
                        "peak_ms2": round(peak, 2),
                        "duration_s": round(t1 - t0, 2),
                        "source": source,
                    },
                )
            )
    return events


def analyze_behaviour(
    grid: pd.DataFrame,
    cfg: BehaviourConfig,
    distance_km: float,
    duration_s: float,
    idle_s: float,
    dt_s: float = 0.25,
) -> tuple[list[DrivingEvent], BehaviourSummary]:
    """Run all diesel driving-behaviour detectors and compute the transparent Eco Score."""
    if grid.empty:
        return [], {
            "event_counts": {},
            "lugging_s": 0.0,
            "over_rev_s": 0.0,
            "cold_abuse_s": 0.0,
            "coasting_pct": 0.0,
            "hot_turbo_shutdown": False,
            "eco_score": 100.0,
            "eco_penalties": {},
            "eco_weights": ECO_PENALTY_WEIGHTS,
        }

    active_leg = pd.Series(get_active_mask(grid), index=grid.index)
    events: list[DrivingEvent] = list(detect_harsh_events(grid, cfg, dt_s=dt_s))
    speed = grid["speed_kmh"].fillna(0.0) if "speed_kmh" in grid.columns else pd.Series(0.0, index=grid.index)
    rpm = grid["rpm"].fillna(0.0) if "rpm" in grid.columns else pd.Series(0.0, index=grid.index)
    load = (
        grid["engine_load_pct"].fillna(0.0)
        if "engine_load_pct" in grid.columns
        else pd.Series(0.0, index=grid.index)
    )
    coolant = (
        grid["coolant_c"].ffill().bfill()
        if "coolant_c" in grid.columns
        else pd.Series(85.0, index=grid.index)
    )

    # 1. Over-revving (RPM > 4000 on 1.3 DDiS)
    over_rev_mask = active_leg & (rpm > cfg.over_rev_rpm)
    over_rev_s = float(over_rev_mask.sum() * dt_s)
    for t0, t1 in contiguous_runs(over_rev_mask, min_duration_s=1.0, dt_s=dt_s):
        seg_rpm = rpm.loc[(rpm.index >= t0) & (rpm.index < t1)]
        peak_rpm = float(seg_rpm.max()) if not seg_rpm.empty else cfg.over_rev_rpm
        events.append(
            DrivingEvent(
                type="over_rev",
                t_start=t0,
                t_end=t1,
                severity=peak_rpm,
                details={"peak_rpm": round(peak_rpm, 0), "duration_s": round(t1 - t0, 2)},
            )
        )

    # 2. Lugging: low RPM + high load while moving (strains 1.3 DDiS bottom end / flywheel)
    lug_mask = active_leg & (speed >= 8.0) & (rpm > 400.0) & (rpm < cfg.lug_rpm) & (load > cfg.lug_load_pct)
    lugging_s = float(lug_mask.sum() * dt_s)
    for t0, t1 in contiguous_runs(lug_mask, min_duration_s=1.5, dt_s=dt_s):
        seg_rpm = rpm.loc[(rpm.index >= t0) & (rpm.index < t1)]
        seg_load = load.loc[(load.index >= t0) & (load.index < t1)]
        events.append(
            DrivingEvent(
                type="lugging",
                t_start=t0,
                t_end=t1,
                severity=float(seg_load.max()) if not seg_load.empty else cfg.lug_load_pct,
                details={
                    "min_rpm": round(float(seg_rpm.min()), 0) if not seg_rpm.empty else 0,
                    "peak_load_pct": round(float(seg_load.max()), 1) if not seg_load.empty else 0,
                    "duration_s": round(t1 - t0, 2),
                },
            )
        )

    # 3. Long idling (> 120 s stationary with engine running)
    idle_mask = active_leg & (speed < 1.0) & (rpm > 300.0)
    for t0, t1 in contiguous_runs(idle_mask, min_duration_s=cfg.long_idle_s, dt_s=dt_s):
        events.append(
            DrivingEvent(
                type="long_idle",
                t_start=t0,
                t_end=t1,
                severity=round(t1 - t0, 1),
                details={"duration_s": round(t1 - t0, 1)},
            )
        )

    # 4. Cold-engine abuse (high RPM or high load while coolant < 60 C)
    cold_mask = active_leg & (coolant < cfg.cold_coolant_c) & ((rpm > cfg.cold_rpm) | (load > cfg.cold_load_pct))
    cold_abuse_s = float(cold_mask.sum() * dt_s)
    for t0, t1 in contiguous_runs(cold_mask, min_duration_s=1.5, dt_s=dt_s):
        seg_c = coolant.loc[(coolant.index >= t0) & (coolant.index < t1)]
        seg_rpm = rpm.loc[(rpm.index >= t0) & (rpm.index < t1)]
        seg_load = load.loc[(load.index >= t0) & (load.index < t1)]
        events.append(
            DrivingEvent(
                type="cold_engine_abuse",
                t_start=t0,
                t_end=t1,
                severity=float(seg_rpm.max()) if not seg_rpm.empty else 0.0,
                details={
                    "coolant_c": round(float(seg_c.min()), 1) if not seg_c.empty else 0.0,
                    "peak_rpm": round(float(seg_rpm.max()), 0) if not seg_rpm.empty else 0.0,
                    "peak_load_pct": round(float(seg_load.max()), 1) if not seg_load.empty else 0.0,
                    "duration_s": round(t1 - t0, 2),
                },
            )
        )

    # 5. Turbo cool-down check: sustained high load in final 60 s before engine shutoff
    hot_turbo = False
    running_indices = rpm[active_leg & (rpm > 300.0)].index
    if len(running_indices) > 0:
        t_last_run = float(running_indices[-1])
        tail_start = t_last_run - cfg.turbo_hot_window_s
        tail_active = active_leg.loc[(grid.index >= tail_start) & (grid.index <= t_last_run)]
        tail_load = load.loc[(load.index >= tail_start) & (load.index <= t_last_run)]
        hot_runs = contiguous_runs(tail_active & (tail_load > cfg.turbo_hot_load_pct), min_duration_s=5.0, dt_s=dt_s)
        if hot_runs:
            last_hot_end = hot_runs[-1][1]
            cooldown_after_s = max(0.0, t_last_run - last_hot_end)
            if cooldown_after_s < 15.0:
                hot_turbo = True
                active_tail_load = tail_load.loc[tail_active]
                peak_tail = float(active_tail_load.max()) if not active_tail_load.empty else 0.0
                events.append(
                    DrivingEvent(
                        type="hot_turbo_shutdown",
                        t_start=hot_runs[-1][0],
                        t_end=t_last_run,
                        severity=peak_tail,
                        details={
                            "peak_load_pct": round(peak_tail, 1),
                            "cooldown_s": round(cooldown_after_s, 1),
                        },
                    )
                )

    # 6. Diesel coasting / engine braking (zero fuel cut-off: load < 5%, RPM > 1000, speed > 15)
    moving_s = float((active_leg & (speed >= 1.0)).sum() * dt_s)
    coast_s = float((active_leg & (speed > 15.0) & (rpm > 1000.0) & (load < 5.0)).sum() * dt_s)
    coasting_pct = round((coast_s * 100.0 / moving_s), 1) if moving_s > 0 else 0.0

    events.sort(key=lambda e: e.t_start)
    counts: dict[str, int] = {}
    for ev in events:
        counts[ev.type] = counts.get(ev.type, 0) + 1

    eco = compute_eco_score(
        counts=counts,
        lugging_s=lugging_s,
        over_rev_s=over_rev_s,
        cold_abuse_s=cold_abuse_s,
        idle_s=idle_s,
        duration_s=duration_s,
        distance_km=distance_km,
        hot_turbo=hot_turbo,
    )

    summary: BehaviourSummary = {
        "event_counts": counts,
        "lugging_s": round(lugging_s, 1),
        "over_rev_s": round(over_rev_s, 1),
        "cold_abuse_s": round(cold_abuse_s, 1),
        "coasting_pct": coasting_pct,
        "hot_turbo_shutdown": hot_turbo,
        "eco_score": eco["score"],
        "eco_penalties": eco["penalties"],
        "eco_weights": ECO_PENALTY_WEIGHTS,
    }
    return events, summary


def compute_eco_score(
    *,
    counts: dict[str, int],
    lugging_s: float,
    over_rev_s: float,
    cold_abuse_s: float,
    idle_s: float,
    duration_s: float,
    distance_km: float,
    hot_turbo: bool,
) -> dict[str, Any]:
    """Compute transparent 0-100 Eco Score with itemized penalties normalized per 100 km."""
    # Floor denominator at 2 km so a 500 m parking move doesn't blow up per-100km rates
    norm_km = max(2.0, distance_km)
    scale_100 = 100.0 / norm_km

    idle_pct = (idle_s * 100.0 / duration_s) if duration_s > 0 else 0.0
    excess_idle_pct = max(0.0, idle_pct - 10.0)

    penalties = {
        "harsh_brake": round(
            min(25.0, counts.get("harsh_brake", 0) * scale_100 * ECO_PENALTY_WEIGHTS["harsh_brake_per_100km"]),
            1,
        ),
        "harsh_accel": round(
            min(20.0, counts.get("harsh_accel", 0) * scale_100 * ECO_PENALTY_WEIGHTS["harsh_accel_per_100km"]),
            1,
        ),
        "lugging": round(
            min(25.0, (lugging_s / 60.0) * scale_100 * ECO_PENALTY_WEIGHTS["lugging_min_per_100km"]),
            1,
        ),
        "over_rev": round(
            min(15.0, (over_rev_s / 60.0) * scale_100 * ECO_PENALTY_WEIGHTS["over_rev_min_per_100km"]),
            1,
        ),
        "cold_engine_abuse": round(
            min(20.0, (cold_abuse_s / 60.0) * scale_100 * ECO_PENALTY_WEIGHTS["cold_abuse_min_per_100km"]),
            1,
        ),
        "excess_idling": round(
            min(15.0, excess_idle_pct * ECO_PENALTY_WEIGHTS["idle_pct_above_10"]),
            1,
        ),
        "hot_turbo_shutdown": ECO_PENALTY_WEIGHTS["hot_turbo_shutdown"] if hot_turbo else 0.0,
    }
    total_penalty = sum(penalties.values())
    score = round(max(0.0, min(100.0, 100.0 - total_penalty)), 1)
    return {"score": score, "penalties": {k: v for k, v in penalties.items() if v > 0}}
