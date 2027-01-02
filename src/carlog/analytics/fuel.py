"""Diesel fuel estimation fallback chain and least-squares fill-up calibration."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import numpy as np
import pandas as pd

from carlog.analytics.series import get_active_mask
from carlog.config import FuelConfig
from carlog.types import FillupIntervalSummary, FillupMileageSummary, FuelSummary


@dataclass(frozen=True)
class FuelCoefficients:
    c_load: float
    c_idle: float
    calibrated: bool
    windows_used: int


def estimate_trip_fuel(
    grid: pd.DataFrame,
    cfg: FuelConfig,
    coeffs: FuelCoefficients | None = None,
    distance_km: float = 0.0,
    dt_s: float = 0.25,
) -> FuelSummary:
    """Estimate trip fuel consumption using the 3-tier diesel fallback chain.

    Fallback order:
    1. Direct fuel rate ('fuel_rate_lph' from PID 015E or Mode 22)
    2. Mode 22 injected fuel quantity ('inj_qty_mm3' mm^3/stroke):
       fuel_rate_lph = inj_qty_mm3 * 4_cyl * (rpm / 2) * 60 / 1e6 = inj_qty_mm3 * 120 * rpm / 1e6
    3. Calibrated (or physics-seeded) load * RPM model:
       fuel_rate_lph = c_load * (engine_load_pct / 100) * rpm + c_idle * (rpm > 300)
    """
    active_coeffs = coeffs or FuelCoefficients(
        c_load=cfg.c_load_seed,
        c_idle=cfg.c_idle_seed,
        calibrated=False,
        windows_used=0,
    )

    if grid.empty:
        return {
            "fuel_l": 0.0,
            "idle_fuel_l": 0.0,
            "fuel_method": "none",
            "km_per_l": None,
            "cost_est": 0.0,
            "cost_per_km": None,
            "load_rpm_hours": 0.0,
            "running_hours": 0.0,
            "c_load": active_coeffs.c_load,
            "c_idle": active_coeffs.c_idle,
        }

    dt_h = dt_s / 3600.0
    active_leg = pd.Series(get_active_mask(grid), index=grid.index)
    rpm = grid["rpm"].fillna(0.0).clip(lower=0.0) if "rpm" in grid.columns else pd.Series(0.0, index=grid.index)
    speed = (
        grid["speed_kmh"].fillna(0.0).clip(lower=0.0)
        if "speed_kmh" in grid.columns
        else pd.Series(0.0, index=grid.index)
    )
    load = (
        grid["engine_load_pct"].fillna(0.0).clip(lower=0.0, upper=100.0)
        if "engine_load_pct" in grid.columns
        else pd.Series(0.0, index=grid.index)
    )
    running = (active_leg & (rpm > 300.0)).astype(float)
    idle_mask = active_leg & (speed < 1.0) & (rpm > 300.0)

    # Basis integrals saved in trip_stats for fast least-squares recalibration
    # Zero out fuel under diesel deceleration fuel cut-off (speed > 15, rpm > 1000, load < 2%)
    dfco_mask = (speed > 15.0) & (rpm > 1000.0) & (load < 2.0)
    active_fueling = running * (~dfco_mask).astype(float)

    load_rpm_series = (load / 100.0) * rpm * active_fueling
    load_rpm_hours = float(load_rpm_series.sum() * dt_h)
    running_hours = float(active_fueling.sum() * dt_h)

    if "fuel_rate_lph" in grid.columns and grid["fuel_rate_lph"].notna().any():
        rate_lph = grid["fuel_rate_lph"].fillna(0.0).clip(lower=0.0) * active_leg.astype(float)
        method = "direct_fuel_rate"
    elif "inj_qty_mm3" in grid.columns and grid["inj_qty_mm3"].notna().any():
        inj = grid["inj_qty_mm3"].fillna(0.0).clip(lower=0.0)
        rate_lph = ((inj * 120.0 * rpm) / 1_000_000.0) * active_leg.astype(float)
        method = "mode22_inj_qty"
    else:
        rate_lph = active_coeffs.c_load * load_rpm_series + active_coeffs.c_idle * active_fueling
        method = "calibrated_load_rpm" if active_coeffs.calibrated else "seed_load_rpm"

    fuel_l = float(rate_lph.sum() * dt_h)
    idle_fuel_l = float(rate_lph[idle_mask].sum() * dt_h)
    km_per_l = round(distance_km / fuel_l, 2) if fuel_l >= 0.02 and distance_km >= 0.1 else None
    cost_est = round(fuel_l * cfg.price_per_litre, 2)
    cost_per_km = round(cost_est / distance_km, 2) if distance_km >= 0.1 else None

    return {
        "fuel_l": round(fuel_l, 3),
        "idle_fuel_l": round(idle_fuel_l, 3),
        "fuel_method": method,
        "km_per_l": km_per_l,
        "cost_est": cost_est,
        "cost_per_km": cost_per_km,
        "load_rpm_hours": round(load_rpm_hours, 4),
        "running_hours": round(running_hours, 4),
        "c_load": round(active_coeffs.c_load, 6),
        "c_idle": round(active_coeffs.c_idle, 4),
    }


def build_calibration_windows(
    trips_asc: list[dict[str, Any]],
    confirmed_fillups_asc: list[dict[str, Any]],
    tank_litres: float = 48.0,
) -> list[dict[str, float]]:
    """Build (litres_bought, load_rpm_hours, running_hours) windows across confirmed fill-ups.

    - Full-tank -> full-tank intervals (including any intermediate partial fills summed in)
      give exact fuel burned.
    - Pure partial-fill sequences are merged until accumulated fuel makes tank-level ambiguity
      small (litres >= 2.5 * tank_litres) so partial/₹-amount users still calibrate cleanly.
    """
    if len(confirmed_fillups_asc) < 2:
        return []

    windows: list[dict[str, float]] = []
    anchor_idx = 0

    while anchor_idx < len(confirmed_fillups_asc) - 1:
        t_start = str(confirmed_fillups_asc[anchor_idx]["t"])
        anchor_full = bool(confirmed_fillups_asc[anchor_idx].get("full_tank"))
        accum_litres = 0.0
        closed_idx: int | None = None

        for j in range(anchor_idx + 1, len(confirmed_fillups_asc)):
            f_j = confirmed_fillups_asc[j]
            accum_litres += float(f_j["litres"])
            j_full = bool(f_j.get("full_tank"))
            if (anchor_full and j_full) or (accum_litres >= 2.5 * tank_litres):
                closed_idx = j
                break

        if closed_idx is None:
            break

        t_end = str(confirmed_fillups_asc[closed_idx]["t"])
        odo_0 = confirmed_fillups_asc[anchor_idx].get("odometer_km")
        odo_1 = confirmed_fillups_asc[closed_idx].get("odometer_km")

        win_trips = [
            tr
            for tr in trips_asc
            if t_start < str(tr["started_at"]) <= t_end
        ]
        x_load = 0.0
        x_idle = 0.0
        logged_km = 0.0
        for tr in win_trips:
            logged_km += float(tr.get("distance_km") or 0.0)
            st = tr.get("stats") or {}
            fuel_st = st.get("fuel") or {}
            x_load += float(fuel_st.get("load_rpm_hours") or 0.0)
            x_idle += float(fuel_st.get("running_hours") or 0.0)

        # If odometer bounds exist and show unlogged driving, scale integrals proportionally
        # provided at least 50% of the distance in the window was logged.
        usable = x_load > 0.0 and x_idle > 0.0
        if usable and odo_0 is not None and odo_1 is not None:
            true_km = float(odo_1) - float(odo_0)
            if true_km > 5.0:
                coverage = logged_km / true_km
                if coverage < 0.50:
                    usable = False
                elif coverage < 0.98 and logged_km > 1.0:
                    scale = true_km / logged_km
                    x_load *= scale
                    x_idle *= scale

        if usable and accum_litres > 1.0:
            windows.append(
                {
                    "litres": accum_litres,
                    "load_rpm_hours": x_load,
                    "running_hours": x_idle,
                }
            )

        anchor_idx = closed_idx

    return windows


def calibrate_fuel_coefficients(
    windows: list[dict[str, float]],
    cfg: FuelConfig,
) -> FuelCoefficients:
    """Fit (c_load, c_idle) from fill-up windows via least squares.

    Maths:
    litres_i ~= c_load * load_rpm_hours_i + c_idle * running_hours_i
    """
    if not windows:
        return FuelCoefficients(
            c_load=cfg.c_load_seed,
            c_idle=cfg.c_idle_seed,
            calibrated=False,
            windows_used=0,
        )

    x_mat = np.array(
        [[w["load_rpm_hours"], w["running_hours"]] for w in windows],
        dtype=float,
    )
    y_vec = np.array([w["litres"] for w in windows], dtype=float)

    col_norms = np.linalg.norm(x_mat, axis=0)
    if len(windows) >= 2 and np.all(col_norms > 1e-9):
        x_norm = x_mat / col_norms
        if np.linalg.matrix_rank(x_norm) == 2 and np.linalg.cond(x_norm) < 200.0:
            sol_norm, *_ = np.linalg.lstsq(x_norm, y_vec, rcond=None)
            sol = sol_norm / col_norms
            c_load_raw, c_idle_raw = float(sol[0]), float(sol[1])
            if 0.0010 <= c_load_raw <= 0.0120 and 0.02 <= c_idle_raw <= 2.0:
                return FuelCoefficients(
                    c_load=round(c_load_raw, 6),
                    c_idle=round(c_idle_raw, 4),
                    calibrated=True,
                    windows_used=len(windows),
                )

    # Single window or collinear trips: scale physics seed coefficients proportionally
    pred_seed = x_mat[:, 0] * cfg.c_load_seed + x_mat[:, 1] * cfg.c_idle_seed
    total_pred = float(pred_seed.sum())
    if total_pred <= 1e-6:
        return FuelCoefficients(cfg.c_load_seed, cfg.c_idle_seed, False, 0)

    ratio = float(y_vec.sum()) / total_pred
    ratio = min(2.0, max(0.5, ratio))
    return FuelCoefficients(
        c_load=round(min(0.012, max(0.001, cfg.c_load_seed * ratio)), 6),
        c_idle=round(min(2.0, max(0.02, cfg.c_idle_seed * ratio)), 4),
        calibrated=True,
        windows_used=len(windows),
    )


def summarize_fillup_mileage(confirmed_fillups_asc: list[dict[str, Any]]) -> FillupMileageSummary:
    """Compute true tank-to-tank and cumulative km/L and cost/km from confirmed fill-ups."""
    intervals: list[FillupIntervalSummary] = []
    full_indices = [
        i
        for i, f in enumerate(confirmed_fillups_asc)
        if f.get("full_tank") and f.get("odometer_km") is not None
    ]

    tot_dist_raw = 0.0
    tot_litres_raw = 0.0
    tot_spend_raw = 0.0
    for k in range(len(full_indices) - 1):
        i0, i1 = full_indices[k], full_indices[k + 1]
        odo0 = float(confirmed_fillups_asc[i0]["odometer_km"])
        odo1 = float(confirmed_fillups_asc[i1]["odometer_km"])
        dist = odo1 - odo0
        litres = sum(float(confirmed_fillups_asc[j]["litres"]) for j in range(i0 + 1, i1 + 1))
        spend = sum(
            float(
                confirmed_fillups_asc[j].get("amount")
                or (
                    float(confirmed_fillups_asc[j]["litres"])
                    * float(confirmed_fillups_asc[j]["price_per_litre"])
                )
            )
            for j in range(i0 + 1, i1 + 1)
        )
        if dist > 0 and litres > 0:
            tot_dist_raw += dist
            tot_litres_raw += litres
            tot_spend_raw += spend
            intervals.append(
                {
                    "from_t": confirmed_fillups_asc[i0]["t"],
                    "to_t": confirmed_fillups_asc[i1]["t"],
                    "distance_km": round(dist, 1),
                    "litres": round(litres, 2),
                    "km_per_l": round(dist / litres, 2),
                    "cost_per_km": round(spend / dist, 2),
                }
            )

    overall_kml: float | None = None
    overall_cpk: float | None = None
    if intervals:
        overall_kml = round(tot_dist_raw / tot_litres_raw, 2) if tot_litres_raw > 0 else None
        overall_cpk = round(tot_spend_raw / tot_dist_raw, 2) if tot_dist_raw > 0 else None
    elif len(confirmed_fillups_asc) >= 2:
        # Cumulative fallback across partial fills when odometer readings exist
        odo_indices = [
            i for i, f in enumerate(confirmed_fillups_asc) if f.get("odometer_km") is not None
        ]
        if len(odo_indices) >= 2:
            idx0, idx1 = odo_indices[0], odo_indices[-1]
            dist = float(confirmed_fillups_asc[idx1]["odometer_km"]) - float(
                confirmed_fillups_asc[idx0]["odometer_km"]
            )
            litres = sum(float(confirmed_fillups_asc[j]["litres"]) for j in range(idx0 + 1, idx1 + 1))
            spend = sum(
                float(
                    confirmed_fillups_asc[j].get("amount")
                    or (
                        float(confirmed_fillups_asc[j]["litres"])
                        * float(confirmed_fillups_asc[j]["price_per_litre"])
                    )
                )
                for j in range(idx0 + 1, idx1 + 1)
            )
            if dist > 50.0 and litres > 0:
                overall_kml = round(dist / litres, 2)
                overall_cpk = round(spend / dist, 2)

    return {
        "true_km_per_l": overall_kml,
        "true_cost_per_km": overall_cpk,
        "intervals": intervals,
    }
