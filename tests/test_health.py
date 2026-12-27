"""Unit tests for vehicle health snapshot extraction, robust z-score drift alerts, and maintenance."""

from __future__ import annotations

from datetime import UTC, datetime

import numpy as np
import pandas as pd
import pytest

from carlog.analytics.health import evaluate_health_trends, extract_trip_health_metrics
from carlog.analytics.maintenance import evaluate_maintenance_schedule
from carlog.config import HealthConfig


def test_extract_trip_health_metrics_and_drift_detection() -> None:
    dt = 0.25
    t = np.arange(0.0, 400.0, dt)
    n = len(t)

    # Cold start at 28 C warming up to 85 C at t = 250 s
    coolant = np.minimum(85.0, 28.0 + (80.0 - 28.0) * (t / 250.0))
    speed = np.where(t < 320.0, 60.0, 0.0)  # last 80 s warm idle
    rpm = np.where(t < 320.0, 2100.0, 780.0)
    load = np.where(t < 320.0, 72.0, 18.0)
    map_kpa = np.where(t < 320.0, 195.0, 96.0)
    baro_kpa = np.full(n, 95.0)
    maf_gps = np.where(t < 320.0, 38.0, 8.4)
    batt_v = np.full(n, 14.15)

    grid = pd.DataFrame(
        {
            "coolant_c": coolant,
            "speed_kmh": speed,
            "rpm": rpm,
            "engine_load_pct": load,
            "map_kpa": map_kpa,
            "baro_kpa": baro_kpa,
            "maf_gps": maf_gps,
            "battery_v": batt_v,
        },
        index=pd.Index(t, name="t"),
    )

    cfg = HealthConfig()
    snap = extract_trip_health_metrics(grid, cfg, dt_s=dt)
    assert snap["charging_voltage_v"] == pytest.approx(14.15, abs=0.02)
    assert snap["warmup_to_80c_s"] == pytest.approx(250.0, abs=1.0)
    assert snap["boost_at_load_kpa"] == pytest.approx(100.0, abs=1.0)
    assert snap["warm_idle_maf_gps"] == pytest.approx(8.4, abs=0.05)

    # Build 12 historical trips with thermostat warm-up around 245..255 s, then trip 13 takes 420 s
    # (stuck-open thermostat symptom!) and turbo boost drops from ~100 kPa to 58 kPa (boost leak!)
    rng = np.random.default_rng(7)
    snapshots = []
    for _ in range(12):
        snapshots.append({"metric": "warmup_to_80c_s", "value": float(250.0 + rng.normal(0, 6.0))})
        snapshots.append({"metric": "boost_at_load_kpa", "value": float(100.0 + rng.normal(0, 3.0))})
    snapshots.append({"metric": "warmup_to_80c_s", "value": 420.0})
    snapshots.append({"metric": "boost_at_load_kpa", "value": 58.0})
    snapshots.append({"metric": "crank_min_v", "value": 9.1})

    summaries, alerts = evaluate_health_trends(snapshots, cfg)
    alert_metrics = {a.metric for a in alerts}
    assert "warmup_to_80c_s" in alert_metrics
    assert "boost_at_load_kpa" in alert_metrics
    assert "crank_min_v" in alert_metrics
    assert summaries["warmup_to_80c_s"]["robust_z"] > 3.0
    assert summaries["boost_at_load_kpa"]["robust_z"] < -3.0


def test_maintenance_schedule_statuses() -> None:
    items = [
        {
            "id": "1",
            "item": "Engine oil + oil filter",
            "interval_km": 10000.0,
            "interval_days": 365,
            "last_done_km": 50000.0,
            "last_done_at": "2026-01-01T00:00:00+00:00",
        },
        {
            "id": "2",
            "item": "Diesel fuel filter",
            "interval_km": 20000.0,
            "interval_days": 730,
            "last_done_km": 41500.0,
            "last_done_at": "2025-06-01T00:00:00+00:00",
        },
    ]
    now_dt = datetime(2026, 12, 16, tzinfo=UTC)
    evaluated = evaluate_maintenance_schedule(items, current_odo_km=60800.0, now_dt=now_dt)
    by_item = {r["item"]: r for r in evaluated}
    # 50000 + 10000 - 60800 = -800 km -> overdue
    assert by_item["Engine oil + oil filter"]["status"] == "overdue"
    # 41500 + 20000 - 60800 = +700 km (<= 1000 km) -> due_soon
    assert by_item["Diesel fuel filter"]["status"] == "due_soon"
