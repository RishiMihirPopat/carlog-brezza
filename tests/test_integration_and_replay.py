"""End-to-end replay determinism, live TCP ELM327-emulator socket test, and CLI test suite."""

from __future__ import annotations

import json
from pathlib import Path
import socket
import time

from elm.elm import Elm
import pytest
from typer.testing import CliRunner

from carlog.analytics import analyze_and_store_trip
from carlog.cli import app
from carlog.config import AppConfig
from carlog.obd.discovery import probe_vehicle
from carlog.obd.elm327 import ELM327
from carlog.obd.transport import SerialTransport
from carlog.recorder.daemon import RecorderDaemon, replay_jsonl_file
from carlog.storage.db import open_db
from carlog.storage.repository import Repository

FIXTURES_DIR = Path(__file__).resolve().parent / "fixtures"


def _free_tcp_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def test_replay_jsonl_is_100_percent_deterministic() -> None:
    fixture = FIXTURES_DIR / "city_drive.jsonl"
    assert fixture.is_file(), "city_drive.jsonl fixture must exist"

    stats_runs = []
    for _ in range(2):
        cfg = AppConfig()
        with Repository(open_db(":memory:")) as repo:
            vid = repo.ensure_default_vehicle(cfg.vehicle)
            trip_ids = replay_jsonl_file(
                fixture,
                cfg=cfg,
                repo=repo,
                vehicle_id=vid,
                on_trip_complete=lambda tid, c=cfg, r=repo: analyze_and_store_trip(tid, c, r),
            )
            assert len(trip_ids) == 1
            st = repo.get_trip_stats(trip_ids[0])
            assert st is not None
            stats_runs.append(st)

    assert stats_runs[0] == stats_runs[1]
    assert stats_runs[0]["trip"]["distance_km"] > 0.5
    assert "harsh_brake" in stats_runs[0]["behaviour"]["event_counts"]
    assert stats_runs[0]["health"]["resting_battery_v"] == pytest.approx(12.55, abs=0.05)


def test_live_tcp_elm327_emulator_probe_and_record() -> None:
    port = _free_tcp_port()
    with Elm(batch_mode=True, net_port=port) as _emu:
        # Wait briefly for ELM327-emulator TCP listener to bind
        deadline = time.monotonic() + 5.0
        connected = False
        while time.monotonic() < deadline:
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=0.3):
                    connected = True
                    break
            except OSError:
                time.sleep(0.1)
        assert connected, "ELM327-emulator TCP server failed to start"

        url = f"socket://127.0.0.1:{port}"

        # 1. Phase 0 capability discovery over TCP socket
        with SerialTransport(url, timeout_s=3.0) as tr:
            elm = ELM327(tr)
            report = probe_vehicle(elm, benchmark_iters=4)
            assert len(report.supported_mode01_hex) > 0
            assert "010C" in report.supported_mode01_hex

        # 2. Live RecorderDaemon recording samples into SQLite over TCP socket
        cfg = AppConfig()
        cfg.adapter.port = url
        cfg.storage.save_raw_jsonl = False
        repo = Repository(open_db(":memory:"))
        vid = repo.ensure_default_vehicle(cfg.vehicle, capabilities=report.to_dict())

        daemon = RecorderDaemon(
            cfg=cfg,
            repo=repo,
            vehicle_id=vid,
            on_trip_complete=lambda tid: analyze_and_store_trip(tid, cfg, repo),
            capabilities=report.to_dict(),
        )
        daemon.run(max_duration_s=2.0, reconnect=False, poll_sleep_s=0.05)

        trips = repo.list_trips(vid)
        assert len(trips) == 1
        samples = repo.get_trip_samples(str(trips[0]["id"]))
        assert len(samples) >= 3
        assert trips[0]["stats"] is not None


def test_cli_end_to_end_commands(tmp_path: Path) -> None:
    runner = CliRunner()
    db_file = tmp_path / "test_carlog.db"
    db_opt = ["--db", str(db_file)]

    # 1. Set initial odometer
    r_odo = runner.invoke(app, ["odo", "61200", *db_opt])
    assert r_odo.exit_code == 0

    # 2. Replay city and highway fixture drives
    for fname in ("city_drive.jsonl", "highway_drive.jsonl"):
        r_rep = runner.invoke(app, ["replay", str(FIXTURES_DIR / fname), *db_opt])
        assert r_rep.exit_code == 0

    # 3. Trips list & single trip detail
    r_trips = runner.invoke(app, ["trips", "--last", "5", *db_opt])
    assert r_trips.exit_code == 0
    assert "highway" in r_trips.stdout

    # 4. Quick fill-up shorthand `carlog fillup 2000` + `carlog fillup list`
    r_fu = runner.invoke(app, ["fillup", "2000", *db_opt])
    assert r_fu.exit_code == 0
    assert "19.23 L" in r_fu.stdout

    r_ful = runner.invoke(app, ["fillup", "list", *db_opt])
    assert r_ful.exit_code == 0

    # 5. Summary, health, maintenance service due & add
    assert runner.invoke(app, ["summary", "--period", "week", *db_opt]).exit_code == 0
    assert runner.invoke(app, ["health", *db_opt]).exit_code == 0
    assert runner.invoke(app, ["service", "add", "Engine oil + oil filter", "--km", "61000", *db_opt]).exit_code == 0
    assert runner.invoke(app, ["service", "due", *db_opt]).exit_code == 0

    # 6. Export trips to JSON and samples to CSV
    json_out = tmp_path / "trips.json"
    csv_out = tmp_path / "samples.csv"
    assert runner.invoke(app, ["export", "--what", "trips", "--format", "json", "--out", str(json_out), *db_opt]).exit_code == 0
    assert runner.invoke(app, ["export", "--what", "samples", "--format", "csv", "--out", str(csv_out), *db_opt]).exit_code == 0
    exported_trips = json.loads(json_out.read_text(encoding="utf-8"))
    assert len(exported_trips) == 2
    assert csv_out.stat().st_size > 100

    # 7. Recompute all trips
    assert runner.invoke(app, ["recompute", "--all", *db_opt]).exit_code == 0
