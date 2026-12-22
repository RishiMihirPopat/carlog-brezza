"""Unit tests for diesel driving behaviour detectors and Eco Score."""

from __future__ import annotations

import numpy as np
import pandas as pd

from carlog.analytics.behaviour import analyze_behaviour
from carlog.config import BehaviourConfig


def test_detects_harsh_accel_brake_lugging_overrev_cold_and_hot_turbo() -> None:
    dt = 0.25
    t = np.arange(0.0, 200.0, dt)
    n = len(t)

    speed = np.full(n, 40.0)
    rpm = np.full(n, 1800.0)
    load = np.full(n, 35.0)
    coolant = np.full(n, 85.0)

    # 1. Cold-engine abuse at t = 2..5 s: coolant 45 C, RPM 3000
    mask_cold = (t >= 2.0) & (t < 5.0)
    coolant[t < 15.0] = 45.0
    rpm[mask_cold] = 3000.0

    # 2. Harsh acceleration at t = 20..23 s: 20 km/h -> 56 km/h in 3 s (+12 km/h/s = 3.33 m/s^2)
    for i, ts in enumerate(t):
        if 15.0 <= ts < 20.0:
            speed[i] = 20.0
        elif 20.0 <= ts < 23.0:
            speed[i] = 20.0 + 12.0 * (ts - 20.0)
        elif 23.0 <= ts < 35.0:
            speed[i] = 56.0

    # 3. Harsh braking at t = 35..38 s: 56 km/h -> 8 km/h in 3 s (-16 km/h/s = -4.44 m/s^2)
    for i, ts in enumerate(t):
        if 35.0 <= ts < 38.0:
            speed[i] = 56.0 - 16.0 * (ts - 35.0)
        elif 38.0 <= ts < 42.0:
            speed[i] = 8.0

    # 4. Lugging at t = 50..54 s: speed 30 km/h, RPM 1150 (< 1400), load 85% (> 70%)
    mask_lug = (t >= 50.0) & (t < 54.0)
    speed[mask_lug] = 30.0
    rpm[mask_lug] = 1150.0
    load[mask_lug] = 85.0

    # 5. Over-rev at t = 70..73 s: RPM 4300 (> 4000)
    mask_over = (t >= 70.0) & (t < 73.0)
    rpm[mask_over] = 4300.0

    # 6. Hot turbo shutdown: load 85% in final 10 s (t = 190..200 s) with immediate shutoff
    mask_hot = t >= 190.0
    load[mask_hot] = 85.0

    grid = pd.DataFrame(
        {
            "speed_kmh": speed,
            "rpm": rpm,
            "engine_load_pct": load,
            "coolant_c": coolant,
        },
        index=pd.Index(t, name="t"),
    )

    events, summary = analyze_behaviour(
        grid=grid,
        cfg=BehaviourConfig(),
        distance_km=5.0,
        duration_s=200.0,
        idle_s=0.0,
        dt_s=dt,
    )

    found_types = {e.type for e in events}
    assert "cold_engine_abuse" in found_types
    assert "harsh_accel" in found_types
    assert "harsh_brake" in found_types
    assert "lugging" in found_types
    assert "over_rev" in found_types
    assert "hot_turbo_shutdown" in found_types
    assert summary["hot_turbo_shutdown"] is True
    assert 0.0 <= summary["eco_score"] < 90.0
    assert "lugging" in summary["eco_penalties"]
