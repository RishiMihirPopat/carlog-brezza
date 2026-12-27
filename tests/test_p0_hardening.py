"""Regression tests for P0 hardening: resampler bounds, grace-window trimming, and CLI validation."""

from __future__ import annotations

from pathlib import Path

import numpy as np
import pandas as pd
import pytest
from typer.testing import CliRunner

from carlog.analytics.series import samples_to_grid
from carlog.analytics.trip_stats import compute_trip_summary
from carlog.cli import app
from carlog.config import VehicleConfig
from carlog.obd.poller import SamplePoint
from carlog.recorder.trip import TripState, TripStateMachine
from carlog.storage.db import open_db
from carlog.storage.repository import Repository


def test_samples_to_grid_caps_clock_jump_and_drops_non_finite() -> None:
    # Normal 10 s trip around t = 1_700_000_000 plus a corrupt 1970 clock-jump outlier & NaN sample
    samples: list[tuple[float, str, float]] = [
        (0.0, "speed_kmh", 20.0),  # huge backward clock jump
        (1_700_000_000.0, "speed_kmh", float("nan")),
        (float("inf"), "speed_kmh", 40.0),
    ]
    for i in range(41):
        t = 1_700_000_000.0 + i * 0.25
        samples.append((t, "speed_kmh", 36.0))
        samples.append((t, "rpm", 1600.0))

    grid = samples_to_grid(samples, freq_s=0.25, max_steps=1000)
    assert not grid.empty
    assert len(grid) <= 1000
    assert grid["speed_kmh"].iloc[-1] == pytest.approx(36.0)
    assert samples_to_grid(samples, freq_s=0.0).empty


def test_samples_to_grid_sub_step_span_produces_single_uniform_row() -> None:
    samples = [
        (100.0, "speed_kmh", 30.0),
        (100.1, "speed_kmh", 50.0),
        (100.1, "rpm", 1800.0),
    ]
    grid = samples_to_grid(samples, freq_s=0.25)
    assert len(grid) == 1
    assert grid["speed_kmh"].iloc[0] == pytest.approx(40.0)
    assert grid["rpm"].iloc[0] == pytest.approx(1800.0)


def test_ending_grace_samples_discarded_on_finalization_and_trimmed_in_summary() -> None:
    repo = Repository(open_db(":memory:"))
    vid = repo.ensure_default_vehicle(VehicleConfig())
    sm = TripStateMachine(repo=repo, vehicle_id=vid, end_grace_s=90.0)
    sm.on_connected(1000.0)

    ev = sm.step(1001.0, [SamplePoint(1001.0, "rpm", 1500.0), SamplePoint(1001.0, "speed_kmh", 36.0)])
    trip_id = ev.trip_id
    assert trip_id is not None

    sm.step(1010.0, [SamplePoint(1010.0, "rpm", 1500.0), SamplePoint(1010.0, "speed_kmh", 36.0)])
    # Engine off for 90 s -> finalizes trip; trailing engine-off samples must NOT be saved
    sm.step(1011.0, [SamplePoint(1011.0, "rpm", 0.0), SamplePoint(1011.0, "speed_kmh", 0.0)])
    assert sm.state == TripState.ENDING
    sm.step(1102.0, [SamplePoint(1102.0, "rpm", 0.0), SamplePoint(1102.0, "speed_kmh", 0.0)])
    assert sm.state == TripState.WAITING

    persisted = repo.get_trip_samples(trip_id)
    assert all(t <= 1010.0 for t, _pid, _val in persisted)

    # Also verify compute_trip_summary trims trailing engine-off samples from legacy DBs
    dt = 0.25
    t_run = np.arange(0.0, 20.0, dt)
    t_off = np.arange(20.0, 110.0, dt)
    t_all = np.concatenate([t_run, t_off])
    speed = np.concatenate([np.full(len(t_run), 36.0), np.zeros(len(t_off))])
    rpm = np.concatenate([np.full(len(t_run), 1600.0), np.zeros(len(t_off))])
    grid = pd.DataFrame({"speed_kmh": speed, "rpm": rpm}, index=pd.Index(t_all, name="t"))

    summary = compute_trip_summary(grid, dt_s=dt)
    assert summary["duration_s"] == pytest.approx(20.0, abs=0.3)
    assert summary["speed_bands_s"]["0-40"] == pytest.approx(20.0, abs=0.3)


def test_cli_rejects_zero_price_and_non_positive_inputs(tmp_path: Path) -> None:
    runner = CliRunner()
    db_opt = ["--db", str(tmp_path / "cli_validation.db")]

    r_zero_price = runner.invoke(app, ["fillup", "add", "2000", "--price", "0", *db_opt])
    assert r_zero_price.exit_code == 1
    assert "Price per litre must be greater than 0" in r_zero_price.stdout

    r_zero_amt = runner.invoke(app, ["fillup", "add", "0", *db_opt])
    assert r_zero_amt.exit_code == 1
    assert "Amount paid must be greater than 0" in r_zero_amt.stdout

    r_neg_amt = runner.invoke(app, ["fillup", "add", *db_opt, "--", "-500"])
    assert r_neg_amt.exit_code == 1
    assert "Amount paid must be greater than 0" in r_neg_amt.stdout

    r_zero_odo = runner.invoke(app, ["odo", "0", *db_opt])
    assert r_zero_odo.exit_code == 1
    assert "Odometer reading must be greater than 0" in r_zero_odo.stdout
