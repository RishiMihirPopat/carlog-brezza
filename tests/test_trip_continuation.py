"""Unit tests for 1-hour trip continuation analytics and config validation."""

from __future__ import annotations

import pytest

from carlog.analytics import recompute_all_trips
from carlog.analytics.behaviour import analyze_behaviour
from carlog.analytics.fuel import calibrate_fuel_coefficients, estimate_trip_fuel
from carlog.analytics.health import extract_trip_health_metrics
from carlog.analytics.series import samples_to_grid
from carlog.analytics.trip_stats import compute_trip_summary
from carlog.config import AppConfig, TripConfig, validate_config
from carlog.recorder.trip import should_continue_trip
from carlog.storage.db import open_db
from carlog.storage.repository import Repository, utc_iso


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


def _insert_steady_leg(repo: Repository, trip_id: str, start_s: float, duration_s: int = 300) -> None:
    pts: list[tuple[float, str, float]] = []
    for sec in range(duration_s + 1):
        t = start_s + sec
        pts.append((t, "rpm", 1680.0))
        pts.append((t, "speed_kmh", 40.0))
        pts.append((t, "engine_load_pct", 38.0))
    repo.insert_samples(trip_id, pts, commit=True)


def test_recompute_all_trips_consolidates_within_window_and_preserves_precrank_health() -> None:
    t0 = 1_765_880_000.0
    cfg = AppConfig()

    def _seed_trips(repo: Repository, vid: str) -> tuple[str, str, str, str]:
        leg1 = repo.start_trip(vid, started_at=utc_iso(t0), ecu_dist_start_km=100.0)
        repo.replace_trip_health_snapshots(
            vid, leg1, utc_iso(t0), {"resting_battery_v": 12.6, "crank_min_v": 9.9}
        )
        _insert_steady_leg(repo, leg1, t0, duration_s=300)
        repo.finish_trip(leg1, ended_at=utc_iso(t0 + 300.0), status="complete", ecu_dist_end_km=103.3)

        leg2 = repo.start_trip(vid, started_at=utc_iso(t0 + 2100.0), ecu_dist_start_km=103.3)
        repo.replace_trip_health_snapshots(
            vid, leg2, utc_iso(t0 + 2100.0), {"resting_battery_v": 12.8, "crank_min_v": 10.5}
        )
        _insert_steady_leg(repo, leg2, t0 + 2100.0, duration_s=300)
        repo.finish_trip(leg2, ended_at=utc_iso(t0 + 2400.0), status="complete", ecu_dist_end_km=106.7)

        trip3 = repo.start_trip(vid, started_at=utc_iso(t0 + 8000.0), ecu_dist_start_km=120.0)
        _insert_steady_leg(repo, trip3, t0 + 8000.0, duration_s=300)
        repo.finish_trip(trip3, ended_at=utc_iso(t0 + 8300.0), status="complete", ecu_dist_end_km=123.3)

        # Active trip 10 min after trip3 must stay separate and never merge
        active4 = repo.start_trip(vid, started_at=utc_iso(t0 + 8900.0))
        _insert_steady_leg(repo, active4, t0 + 8900.0, duration_s=60)
        return leg1, leg2, trip3, active4

    # Default recompute consolidates leg1 + leg2 while keeping trip3 and active4 separate
    with Repository(open_db(":memory:")) as repo:
        vid = repo.ensure_default_vehicle(cfg.vehicle)
        leg1, leg2, trip3, active4 = _seed_trips(repo, vid)
        before_samples = len(repo.get_trip_samples(leg1)) + len(repo.get_trip_samples(leg2))

        count = recompute_all_trips(cfg, repo, vid)
        assert count == 3
        remaining = {str(r["id"]): r for r in repo.list_trips(vid)}
        assert set(remaining.keys()) == {leg1, trip3, active4}
        assert leg2 not in remaining

        merged = remaining[leg1]
        assert merged["ended_at"] == utc_iso(t0 + 2400.0)
        assert merged["status"] == "complete"
        assert merged["ecu_dist_start_km"] == pytest.approx(100.0)
        assert merged["ecu_dist_end_km"] == pytest.approx(106.7)
        assert len(repo.get_trip_samples(leg1)) == before_samples

        stats = repo.get_trip_stats(leg1)
        assert stats is not None
        assert stats["trip"]["leg_count"] == 2
        assert stats["trip"]["paused_s"] == pytest.approx(1800.0, abs=2.0)
        assert stats["trip"]["duration_s"] == pytest.approx(600.0, abs=2.0)
        assert stats["health"]["resting_battery_v"] == pytest.approx(12.6)
        assert stats["health"]["crank_min_v"] == pytest.approx(9.9)

    # consolidate=False leaves all 4 trips separate
    with Repository(open_db(":memory:")) as repo:
        vid = repo.ensure_default_vehicle(cfg.vehicle)
        _seed_trips(repo, vid)
        assert recompute_all_trips(cfg, repo, vid, consolidate=False) == 4
        assert len(repo.list_trips(vid)) == 4

    # continuation_window_s=0.0 leaves all 4 trips separate
    cfg_off = AppConfig(trip=TripConfig(continuation_window_s=0.0))
    with Repository(open_db(":memory:")) as repo:
        vid = repo.ensure_default_vehicle(cfg_off.vehicle)
        _seed_trips(repo, vid)
        assert recompute_all_trips(cfg_off, repo, vid) == 4
        assert len(repo.list_trips(vid)) == 4
