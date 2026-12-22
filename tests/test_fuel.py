"""Unit tests for diesel fuel estimation fallback chain and least-squares fill-up calibration."""

from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from carlog.analytics.fuel import (
    build_calibration_windows,
    calibrate_fuel_coefficients,
    estimate_trip_fuel,
    summarize_fillup_mileage,
)
from carlog.config import FuelConfig


def test_fuel_fallback_chain_direct_mode22_and_seed() -> None:
    dt = 0.25
    # 10 minutes (600 s -> 2400 steps) at 2000 RPM, 50% load, 60 km/h (10 km)
    t = np.arange(0.0, 600.0, dt)
    base_df = pd.DataFrame(
        {
            "speed_kmh": np.full(len(t), 60.0),
            "rpm": np.full(len(t), 2000.0),
            "engine_load_pct": np.full(len(t), 50.0),
        },
        index=pd.Index(t, name="t"),
    )
    cfg = FuelConfig()

    # 1. Seed load*rpm model: rate = 0.0044 * 0.50 * 2000 + 0.6 = 4.4 + 0.6 = 5.0 L/h
    # Over 600 s (1/6 h) -> 5.0 / 6 = 0.833 L
    res_seed = estimate_trip_fuel(base_df, cfg, distance_km=10.0, dt_s=dt)
    assert res_seed["fuel_method"] == "seed_load_rpm"
    assert res_seed["fuel_l"] == pytest.approx(5.0 / 6.0, abs=0.01)

    # 2. Mode 22 injected quantity: 15 mm3/stroke @ 2000 RPM -> 15 * 120 * 2000 / 1e6 = 3.6 L/h -> 0.600 L
    df_m22 = base_df.copy()
    df_m22["inj_qty_mm3"] = 15.0
    res_m22 = estimate_trip_fuel(df_m22, cfg, distance_km=10.0, dt_s=dt)
    assert res_m22["fuel_method"] == "mode22_inj_qty"
    assert res_m22["fuel_l"] == pytest.approx(0.600, abs=0.005)

    # 3. Direct fuel_rate_lph overrides everything: 4.2 L/h -> 0.700 L
    df_direct = df_m22.copy()
    df_direct["fuel_rate_lph"] = 4.2
    res_direct = estimate_trip_fuel(df_direct, cfg, distance_km=10.0, dt_s=dt)
    assert res_direct["fuel_method"] == "direct_fuel_rate"
    assert res_direct["fuel_l"] == pytest.approx(0.700, abs=0.005)


def test_least_squares_recovers_true_diesel_constants_from_fillups() -> None:
    true_c_load = 0.0051
    true_c_idle = 0.72
    cfg = FuelConfig()

    # Create 4 full-tank fill-up intervals (baseline F0 + F1, F2, F3) with varied city vs highway loads
    fillups = [
        {"t": "2026-12-01T08:00:00+00:00", "litres": 40.0, "price_per_litre": 104.0, "full_tank": 1, "odometer_km": 60000.0},
    ]
    trips = []

    window_profiles = [
        # (started_at, fillup_at, distance_km, load_rpm_hours, running_hours)
        ("2026-12-03T10:00:00+00:00", "2026-12-05T18:00:00+00:00", 520.0, 5800.0, 14.0),  # city heavy idle
        ("2026-12-08T10:00:00+00:00", "2026-12-10T18:00:00+00:00", 680.0, 7200.0, 9.5),   # highway fast
        ("2026-12-12T10:00:00+00:00", "2026-12-15T18:00:00+00:00", 450.0, 4900.0, 16.5),  # stop-and-go
    ]
    odo = 60000.0
    for st_iso, fu_iso, dist, x_load, x_idle in window_profiles:
        odo += dist
        true_litres = true_c_load * x_load + true_c_idle * x_idle
        trips.append(
            {
                "started_at": st_iso,
                "distance_km": dist,
                "stats": {"fuel": {"load_rpm_hours": x_load, "running_hours": x_idle}},
            }
        )
        fillups.append(
            {
                "t": fu_iso,
                "litres": round(true_litres, 3),
                "price_per_litre": 104.0,
                "full_tank": 1,
                "odometer_km": odo,
            }
        )

    windows = build_calibration_windows(trips, fillups, tank_litres=48.0)
    assert len(windows) == 3

    coeffs = calibrate_fuel_coefficients(windows, cfg)
    assert coeffs.calibrated is True
    assert coeffs.windows_used == 3
    assert coeffs.c_load == pytest.approx(true_c_load, rel=0.01)
    assert coeffs.c_idle == pytest.approx(true_c_idle, rel=0.01)

    mileage = summarize_fillup_mileage(fillups)
    total_km = 520.0 + 680.0 + 450.0
    total_l = sum(f["litres"] for f in fillups[1:])
    assert mileage["true_km_per_l"] == pytest.approx(total_km / total_l, abs=0.02)
