"""Unit tests for PID 0131 odometer estimation, unlogged-gap detection, and speedo calibration."""

from __future__ import annotations

import pytest

from carlog.analytics.odometer import (
    compute_distance_correction_factor,
    detect_unlogged_gaps,
    estimate_odometer_km,
)
from carlog.config import VehicleConfig
from carlog.storage.db import open_db
from carlog.storage.repository import Repository


def test_odometer_estimation_captures_unlogged_km_via_pid31() -> None:
    repo = Repository(open_db(":memory:"))
    vid = repo.ensure_default_vehicle(VehicleConfig())

    # Single initial odometer reading entered by user: 61,000 km when PID 31 = 5000 km
    repo.add_odometer_reading(vid, "2026-12-01T08:00:00+00:00", odometer_km=61000.0, ecu_distance_km=5000.0)

    # Trip 1 logs 20 km (PID 31: 5000 -> 5020)
    t1 = repo.start_trip(vid, "2026-12-01T09:00:00+00:00", ecu_dist_start_km=5000.0)
    repo.finish_trip(t1, "2026-12-01T09:30:00+00:00", ecu_dist_end_km=5020.0)
    repo.update_trip_summary(t1, distance_km=20.0, fuel_l_est=1.1, fuel_method="seed_load_rpm")

    # User drives 80 km without laptop! Next session starts at PID 31 = 5100 -> ends at 5115
    t2 = repo.start_trip(vid, "2026-12-03T09:00:00+00:00", ecu_dist_start_km=5100.0)
    repo.finish_trip(t2, "2026-12-03T09:25:00+00:00", ecu_dist_end_km=5115.0)
    repo.update_trip_summary(t2, distance_km=15.0, fuel_l_est=0.9, fuel_method="seed_load_rpm")

    odo_est, src = estimate_odometer_km(repo, vid)
    assert src == "estimated"
    # 61000 + (5115 - 5000) = 61115.0 km (includes the 80 unlogged km!)
    assert odo_est == pytest.approx(61115.0)

    trips_asc = list(reversed(repo.list_trips(vid)))
    gaps = detect_unlogged_gaps(trips_asc)
    assert len(gaps) == 1
    assert gaps[0]["unlogged_km"] == pytest.approx(80.0)


def test_distance_correction_factor() -> None:
    # ECU distance is 4% higher than raw speed integral across trips.
    # Even if distance_km was already scaled on a prior pass, nested stats.trip.raw_distance_km must be used.
    trips = [
        {
            "ecu_dist_start_km": 1000.0,
            "ecu_dist_end_km": 1052.0,
            "distance_km": 52.0,  # already scaled from previous pass
            "stats": {"trip": {"raw_distance_km": 50.0}},
        }
    ]
    factor = compute_distance_correction_factor(trips)
    assert factor == pytest.approx(1.04, abs=0.001)


def test_distance_correction_factor_legacy_flat_stats_fallback() -> None:
    trips = [
        {
            "ecu_dist_start_km": 1000.0,
            "ecu_dist_end_km": 1052.0,
            "distance_km": 50.0,
            "stats": {"raw_distance_km": 50.0},
        }
    ]
    factor = compute_distance_correction_factor(trips)
    assert factor == pytest.approx(1.04, abs=0.001)
