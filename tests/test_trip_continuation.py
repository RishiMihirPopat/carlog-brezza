"""Unit tests for 1-hour trip continuation analytics and config validation."""

from __future__ import annotations

import pytest

from carlog.analytics.behaviour import analyze_behaviour
from carlog.analytics.fuel import calibrate_fuel_coefficients, estimate_trip_fuel
from carlog.analytics.health import extract_trip_health_metrics
from carlog.analytics.series import samples_to_grid
from carlog.analytics.trip_stats import compute_trip_summary
from carlog.config import AppConfig, TripConfig, validate_config
from carlog.recorder.trip import should_continue_trip


def test_should_continue_trip_boundaries() -> None:
    t0 = 1_765_880_000.0
    assert should_continue_trip(t0, t0 + 1800.0, 3600.0) is True
    assert should_continue_trip(t0, t0 + 3600.0, 3600.0) is True
    assert should_continue_trip(t0, t0 + 3601.0, 3600.0) is False
    assert should_continue_trip(t0 + 1800.0, t0, 3600.0) is False
    assert should_continue_trip(t0, t0 + 1800.0, 0.0) is False
    assert should_continue_trip(float("nan"), t0 + 1800.0, 3600.0) is False
    assert should_continue_trip(t0, float("inf"), 3600.0) is False


def test_validate_config_rejects_negative_continuation_window() -> None:
    cfg = AppConfig(trip=TripConfig(continuation_window_s=-1.0))
    with pytest.raises(ValueError, match="continuation_window_s"):
        validate_config(cfg)


def test_continued_trip_excludes_parked_gap_from_analytics() -> None:
    cfg = AppConfig()
    t_base = 1_765_880_000.0
    gapped_samples: list[tuple[float, str, float]] = []
    continuous_samples: list[tuple[float, str, float]] = []

    # Leg 1: 0..300 s at steady 40 km/h, coolant 35 -> 62 C (never reaches 80 C in Leg 1)
    for sec in range(301):
        t = t_base + sec
        coolant = 35.0 + (sec / 300.0) * 27.0
        for pid, val in (
            ("rpm", 1680.0),
            ("speed_kmh", 40.0),
            ("engine_load_pct", 38.0),
            ("coolant_c", coolant),
        ):
            gapped_samples.append((t, pid, val))
            continuous_samples.append((t, pid, val))

    # 30-min parked break (300..2100 s), then Leg 2: 2100..2400 s at 40 km/h, coolant 55 -> 84 C
    for sec in range(301):
        t_gap = t_base + 2100.0 + sec
        t_cont = t_base + 301.0 + sec
        coolant = 55.0 + (sec / 300.0) * 29.0
        for pid, val in (
            ("rpm", 1680.0),
            ("speed_kmh", 40.0),
            ("engine_load_pct", 38.0),
            ("coolant_c", coolant),
        ):
            gapped_samples.append((t_gap, pid, val))
            continuous_samples.append((t_cont, pid, val))

    grid = samples_to_grid(gapped_samples, freq_s=0.25)
    base_grid = samples_to_grid(continuous_samples, freq_s=0.25)

    core = compute_trip_summary(grid, distance_factor=1.0, dt_s=0.25)
    base_core = compute_trip_summary(base_grid, distance_factor=1.0, dt_s=0.25)

    assert core["leg_count"] == 2
    assert core["paused_s"] == pytest.approx(1800.0, abs=2.0)
    assert core["duration_s"] == pytest.approx(600.0, abs=2.0)
    assert core["avg_speed_kmh"] == pytest.approx(40.0, abs=1.0)

    coeffs = calibrate_fuel_coefficients([], cfg.fuel)
    fuel = estimate_trip_fuel(grid, cfg.fuel, coeffs, core["distance_km"], dt_s=0.25)
    base_fuel = estimate_trip_fuel(base_grid, cfg.fuel, coeffs, base_core["distance_km"], dt_s=0.25)
    assert fuel["running_hours"] == pytest.approx(600.0 / 3600.0, abs=0.01)
    assert fuel["fuel_l"] == pytest.approx(base_fuel["fuel_l"], abs=0.01)

    events, _behaviour = analyze_behaviour(
        grid=grid,
        cfg=cfg.behaviour,
        distance_km=core["distance_km"],
        duration_s=core["duration_s"],
        idle_s=core["idle_s"],
        dt_s=0.25,
    )
    event_types = {e.type for e in events}
    assert "long_idle" not in event_types
    assert "harsh_brake" not in event_types
    assert "harsh_accel" not in event_types

    health = extract_trip_health_metrics(grid, cfg.health, dt_s=0.25)
    assert "warmup_to_80c_s" not in health
