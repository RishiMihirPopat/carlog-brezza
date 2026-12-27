"""Regression tests for P2 cross-platform parity, O(N) recompute, config validation, ISO-TP, and Rich escaping."""

from __future__ import annotations

import io
import logging
from pathlib import Path

import numpy as np
import pandas as pd
import pytest
from rich.console import Console

from carlog.analytics import analyze_and_store_trip, recompute_all_trips
from carlog.analytics.fuel import calibrate_fuel_coefficients, summarize_fillup_mileage
from carlog.analytics.health import (
    HealthAlert,
    evaluate_health_trends,
    extract_trip_health_metrics,
)
from carlog.config import AppConfig, FuelConfig, HealthConfig, load_config
from carlog.obd.elm327 import decode_mode01_payload, parse_isotp_payloads
from carlog.reports import render_health_report
from carlog.storage.db import open_db
from carlog.storage.repository import Repository


def test_smart_alternator_p90_parity_avoids_false_float_voltage_alert() -> None:
    dt = 0.25
    t = np.arange(0.0, 30.0, dt)
    # First 6 s recovery at 14.4 V, remaining 24 s float at 12.6 V (same fixture as Kotlin test)
    batt_v = np.where(t < 6.0, 14.4, 12.6)
    grid = pd.DataFrame(
        {
            "rpm": np.full(len(t), 1500.0),
            "speed_kmh": np.full(len(t), 50.0),
            "battery_v": batt_v,
        },
        index=pd.Index(t, name="t"),
    )
    cfg = HealthConfig()
    snap = extract_trip_health_metrics(grid, cfg, dt_s=dt)
    assert snap["charging_voltage_v"] == pytest.approx(14.4, abs=0.05)

    _, alerts = evaluate_health_trends(
        [{"metric": "charging_voltage_v", "value": snap["charging_voltage_v"]}],
        cfg,
    )
    assert all(a.metric != "charging_voltage_v" for a in alerts)


def test_health_trends_sorts_by_timestamp_and_guards_non_positive_baseline_window() -> None:
    # Out-of-order snapshots with timestamps: newest (2026-12-10) should be `latest`
    snaps = [
        {"metric": "warmup_to_80c_s", "value": 310.0, "t": "2026-12-10T08:00:00+00:00"},
        {"metric": "warmup_to_80c_s", "value": 240.0, "t": "2026-12-01T08:00:00+00:00"},
        {"metric": "warmup_to_80c_s", "value": 245.0, "t": "2026-12-05T08:00:00+00:00"},
    ]
    summaries, _ = evaluate_health_trends(snaps, HealthConfig(baseline_window=0))
    assert summaries["warmup_to_80c_s"]["latest"] == pytest.approx(310.0)
    assert summaries["warmup_to_80c_s"]["count"] == 3


def test_fuel_single_window_c_idle_floor_exact_spend_and_duplicate_partial_fills() -> None:
    # Single-window fallback should allow c_idle down to 0.02 (matching OLS & Kotlin)
    cfg = FuelConfig(c_load_seed=0.0036, c_idle_seed=0.10)
    coeffs = calibrate_fuel_coefficients(
        [{"litres": 10.0, "load_rpm_hours": 5000.0, "running_hours": 10.0}],
        cfg,
    )
    assert coeffs.calibrated is True
    assert coeffs.c_idle < 0.2
    assert coeffs.c_idle >= 0.02

    # Duplicate partial fillup dicts with odometer readings must not crash or mis-index via .index()
    dup_fillups = [
        {"t": "2026-12-01T08:00:00+00:00", "odometer_km": 60000.0, "litres": 15.0, "price_per_litre": 104.0, "amount": 1560.0, "full_tank": 0},
        {"t": "2026-12-05T08:00:00+00:00", "odometer_km": 60300.0, "litres": 15.0, "price_per_litre": 104.0, "amount": 1560.0, "full_tank": 0},
    ]
    summary = summarize_fillup_mileage(dup_fillups)
    assert summary["true_km_per_l"] == pytest.approx(20.0, abs=0.01)
    assert summary["true_cost_per_km"] == pytest.approx(5.2, abs=0.01)


def test_recompute_all_trips_fast_path_preserves_trip_stats_and_precrank_health() -> None:
    cfg = AppConfig()
    with Repository(open_db(":memory:")) as repo:
        vid = repo.ensure_default_vehicle(cfg.vehicle)
        repo.add_odometer_reading(vid, "2026-12-01T07:00:00+00:00", odometer_km=60000.0)

        trip_ids: list[str] = []
        for idx in range(3):
            base_t = 1766217600.0 + idx * 3600.0
            tid = repo.start_trip(vid, started_at=f"2026-12-0{idx + 1}T08:00:00+00:00")
            repo.replace_trip_health_snapshots(
                vid,
                tid,
                f"2026-12-0{idx + 1}T08:00:00+00:00",
                {"resting_battery_v": 12.6, "crank_min_v": 10.1},
            )
            pts: list[tuple[float, str, float]] = []
            for step in range(80):
                t = base_t + step * 0.25
                pts.append((t, "rpm", 2000.0))
                pts.append((t, "speed_kmh", 60.0))
                pts.append((t, "engine_load_pct", 45.0))
                pts.append((t, "battery_v", 14.3))
            repo.insert_samples(tid, pts, commit=True)
            repo.finish_trip(tid, ended_at=f"2026-12-0{idx + 1}T08:05:00+00:00", status="complete")
            trip_ids.append(tid)

        recomputed_n = recompute_all_trips(cfg, repo, vid)
        assert recomputed_n == 3
        fast_stats = [repo.get_trip_stats(tid) for tid in trip_ids]

        # Re-analyze each individually and verify identical outputs + preserved pre-crank health
        for tid, st in zip(trip_ids, fast_stats, strict=True):
            assert st is not None
            assert st["health"]["resting_battery_v"] == pytest.approx(12.6)
            assert st["health"]["crank_min_v"] == pytest.approx(10.1)
            single = analyze_and_store_trip(tid, cfg, repo)
            assert single is not None
            assert single["trip"]["distance_km"] == pytest.approx(st["trip"]["distance_km"], abs=1e-6)
            assert single["fuel"]["fuel_l"] == pytest.approx(st["fuel"]["fuel_l"], abs=1e-6)


def test_config_warns_on_unknown_keys_and_rejects_invalid_bounds(
    tmp_path: Path,
    caplog: pytest.LogCaptureFixture,
) -> None:
    good_with_extra = tmp_path / "extra.toml"
    good_with_extra.write_text(
        '[vehicle]\ntank_litres = 48.0\nunknown_typo = 123\n[extra_section]\nfoo = "bar"\n',
        encoding="utf-8",
    )
    with caplog.at_level(logging.WARNING):
        cfg = load_config(good_with_extra)
    assert cfg.vehicle.tank_litres == 48.0
    assert "unknown_typo" in caplog.text
    assert "extra_section" in caplog.text

    bad_cfg = tmp_path / "bad.toml"
    bad_cfg.write_text("[health]\ncharge_min_v = 15.0\ncharge_max_v = 14.0\n", encoding="utf-8")
    with pytest.raises(ValueError, match="charge_min_v"):
        load_config(bad_cfg)


def test_reports_escape_rich_markup_and_use_configured_baseline_window() -> None:
    buf = io.StringIO()
    console = Console(file=buf, force_terminal=False, width=120)
    alert = HealthAlert(
        metric="charging_voltage_v",
        label="Alternator",
        severity="warning",
        latest=12.1,
        baseline_median=14.2,
        robust_z=-4.0,
        message="Bad [bold red]markup[/bold red] payload",
    )
    summaries = {
        "charging_voltage_v": {
            "label": "Alternator [test]",
            "unit": "V",
            "count": 10,
            "latest": 12.1,
            "baseline_median": 14.2,
            "robust_z": -4.0,
        }
    }
    render_health_report(console, summaries, [alert], dtcs=[], baseline_window=15)
    rendered = buf.getvalue()
    assert "15-Trip Baseline" in rendered
    assert "[bold red]markup[/bold red]" in rendered
    assert "Alternator [test]" in rendered


def test_python_isotp_sorts_out_of_order_and_rejects_missing_chunks() -> None:
    # Out-of-order ISO-TP multi-frame (0:, 2:, 1:) is sorted into order before reassembly
    out_of_order = "00B\n0: 41 0C 10 C8 0D\n2: 00\n1: 32 04 80 05 78"
    payloads = parse_isotp_payloads(out_of_order)
    assert len(payloads) == 1
    decoded = decode_mode01_payload(payloads[0])
    assert decoded["rpm"] == pytest.approx(1074.0, abs=0.01)
    assert decoded["speed_kmh"] == pytest.approx(50.0, abs=0.01)

    # Missing sequence chunk (0:, 2: without 1:) must be rejected
    missing = "00B\n0: 41 0C 10 C8 0D\n2: 00"
    assert parse_isotp_payloads(missing) == []
