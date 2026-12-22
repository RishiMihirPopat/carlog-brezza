"""Unit tests for automatic fill-up detection from fuel-level jumps and PID 31 gap suppression."""

from __future__ import annotations

import pytest

from carlog.analytics.fillup_detect import check_and_create_pending_fillup
from carlog.config import AppConfig
from carlog.storage.db import open_db
from carlog.storage.repository import Repository


def test_detects_fuel_level_jump_when_no_unlogged_gap() -> None:
    cfg = AppConfig()
    repo = Repository(open_db(":memory:"))
    vid = repo.ensure_default_vehicle(cfg.vehicle)
    repo.add_odometer_reading(vid, "2026-12-01T07:00:00+00:00", odometer_km=61000.0, ecu_distance_km=1000.0)

    # Trip 1 ends at 25% fuel, ecu_dist_end = 1020 km
    t1 = repo.start_trip(vid, "2026-12-01T08:00:00+00:00", ecu_dist_start_km=1000.0)
    repo.insert_samples(t1, [(100.0, "fuel_level_pct", 25.0), (200.0, "fuel_level_pct", 24.0)])
    repo.finish_trip(t1, "2026-12-01T08:30:00+00:00", ecu_dist_end_km=1020.0)

    # Refuelled at pump right next door -> Trip 2 starts at 75% fuel (+51% jump = ~24.48 L on 48 L tank)
    t2 = repo.start_trip(vid, "2026-12-01T08:45:00+00:00", ecu_dist_start_km=1020.5)
    repo.insert_samples(t2, [(300.0, "fuel_level_pct", 75.0), (310.0, "fuel_level_pct", 75.0)])
    repo.finish_trip(t2, "2026-12-01T09:15:00+00:00", ecu_dist_end_km=1035.0)

    fid = check_and_create_pending_fillup(repo, vid, t2, cfg)
    assert fid is not None

    pending = repo.list_fillups(vid, status="pending")
    assert len(pending) == 1
    assert pending[0]["source"] == "fuel_level"
    # Trip 1 median edge fuel = 24.5%, Trip 2 = 75.0% -> +50.5% jump = 24.24 L on 48 L tank
    assert pending[0]["litres"] == pytest.approx(0.505 * 48.0, abs=0.1)
    assert pending[0]["odometer_km"] == pytest.approx(61020.5, abs=0.2)


def test_skips_fillup_detection_when_pid31_shows_unlogged_gap() -> None:
    cfg = AppConfig()
    repo = Repository(open_db(":memory:"))
    vid = repo.ensure_default_vehicle(cfg.vehicle)

    t1 = repo.start_trip(vid, "2026-12-01T08:00:00+00:00", ecu_dist_start_km=1000.0)
    repo.insert_samples(t1, [(100.0, "fuel_level_pct", 20.0)])
    repo.finish_trip(t1, "2026-12-01T08:30:00+00:00", ecu_dist_end_km=1020.0)

    # 45 km of unlogged driving before Trip 2 (`ecu_dist_start_km = 1065.0`)
    t2 = repo.start_trip(vid, "2026-12-02T08:00:00+00:00", ecu_dist_start_km=1065.0)
    repo.insert_samples(t2, [(500.0, "fuel_level_pct", 80.0)])
    repo.finish_trip(t2, "2026-12-02T08:30:00+00:00", ecu_dist_end_km=1080.0)

    fid = check_and_create_pending_fillup(repo, vid, t2, cfg)
    assert fid is None
    assert repo.list_fillups(vid) == []
