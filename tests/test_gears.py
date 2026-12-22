"""Unit tests for 5-speed manual gear ratio clustering and upshift RPM detection."""

from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from carlog.analytics.gears import estimate_gears
from carlog.config import BehaviourConfig


def test_learns_5_gear_ratios_and_detects_upshift_rpms() -> None:
    true_ratios = [8.4, 15.6, 23.9, 33.4, 42.8]  # km/h per 1000 RPM
    dt = 0.25
    rng = np.random.default_rng(42)

    speeds: list[float] = []
    rpms: list[float] = []
    loads: list[float] = []

    # Accelerate through gears 1 -> 2 -> 3 -> 4 -> 5, shifting up at ~2400 RPM
    # with 0.75 s clutch-disengaged shift gaps
    for g_idx, r in enumerate(true_ratios):
        hold_steps = 48  # 12 s per gear
        rpm_ramp = np.linspace(1450.0, 2400.0, hold_steps)
        for rpm_val in rpm_ramp:
            noisy_r = r + rng.normal(0.0, 0.08)
            speeds.append(noisy_r * (rpm_val / 1000.0))
            rpms.append(float(rpm_val))
            loads.append(55.0)
        if g_idx < 4:
            last_v = speeds[-1]
            for _ in range(3):  # 0.75 s clutch pressed (RPM drops to 1100 while speed holds)
                speeds.append(last_v)
                rpms.append(1000.0)
                loads.append(0.0)

    t = np.arange(len(speeds), dtype=float) * dt
    grid = pd.DataFrame(
        {"speed_kmh": speeds, "rpm": rpms, "engine_load_pct": loads},
        index=pd.Index(t, name="t"),
    )

    res = estimate_gears(grid, BehaviourConfig(), dt_s=dt)
    learned = [res["ratios_kmh_per_1000rpm"][str(g)] for g in range(1, 6)]
    for est_r, true_r in zip(learned, true_ratios, strict=True):
        assert est_r == pytest.approx(true_r, abs=0.4)

    for g in ("1", "2", "3", "4", "5"):
        assert res["time_in_gear_s"][g] == pytest.approx(12.0, abs=1.0)

    assert res["avg_upshift_rpm"] == pytest.approx(2400.0, abs=80.0)
    assert set(res["upshifts_by_pair"].keys()) == {"1->2", "2->3", "3->4", "4->5"}


def test_partial_city_drive_preserves_unvisited_top_gears() -> None:
    prior = [8.5, 15.5, 23.8, 33.2, 42.5]
    dt = 0.25
    speeds: list[float] = []
    rpms: list[float] = []

    # City crawl using only 1st and 2nd gears
    for r in (8.6, 15.4):
        for _ in range(60):
            rpms.append(1800.0)
            speeds.append(r * 1.8)

    t = np.arange(len(speeds), dtype=float) * dt
    grid = pd.DataFrame(
        {"speed_kmh": speeds, "rpm": rpms, "engine_load_pct": np.full(len(t), 40.0)},
        index=pd.Index(t, name="t"),
    )

    res = estimate_gears(grid, BehaviourConfig(), prior_ratios=prior, dt_s=dt)
    assert res["ratios_kmh_per_1000rpm"]["4"] == pytest.approx(33.2, abs=0.1)
    assert res["ratios_kmh_per_1000rpm"]["5"] == pytest.approx(42.5, abs=0.1)
    assert res["time_in_gear_s"]["4"] == 0.0
    assert res["time_in_gear_s"]["5"] == 0.0
