"""Regression tests for P1 reliability, concurrency, SQLite, daemon, OBD, and export hardening."""

from __future__ import annotations

import csv
from pathlib import Path
import sqlite3
import threading

import pytest

from carlog.analytics import analyze_and_store_trip
from carlog.config import AppConfig, VehicleConfig
from carlog.export import export_dataset, sanitize_csv_value
from carlog.obd.transport import Transport, TransportError, TransportTimeoutError
from carlog.recorder.daemon import RecorderDaemon
from carlog.recorder.rawlog import RawLoggingTransport, ReplayTransport
from carlog.storage.db import CURRENT_SCHEMA_VERSION, get_schema_version, open_db
from carlog.storage.repository import Repository


def test_open_db_sets_busy_timeout_and_rejects_newer_schema_version(tmp_path: Path) -> None:
    db_file = tmp_path / "versioned.db"
    conn = open_db(db_file, busy_timeout_ms=4321)
    try:
        busy = conn.execute("PRAGMA busy_timeout;").fetchone()[0]
        assert int(busy) == 4321
        assert get_schema_version(conn) == CURRENT_SCHEMA_VERSION

        # Simulate a database created by a newer CarLog release
        conn.execute(
            "INSERT OR REPLACE INTO schema_meta(key, value) VALUES ('schema_version', '99')"
        )
        conn.commit()
    finally:
        conn.close()

    with pytest.raises(RuntimeError, match="newer than supported"):
        open_db(db_file)


def test_repository_context_manager_transactions_like_escaping_and_orphan_recovery() -> None:
    conn = open_db(":memory:")
    with Repository(conn) as repo:
        vid = repo.ensure_default_vehicle(VehicleConfig())
        tid = repo.start_trip(vid, started_at="2026-12-20T08:00:00+00:00")
        repo.insert_samples(
            tid,
            [
                (1766217601.0, "rpm", 1200.0),
                (1766217615.0, "speed_kmh", 40.0),
            ],
        )

        # Escaped LIKE wildcards: '%' must not match arbitrary trips
        assert repo.get_trip("%") is None
        assert repo.get_trip(tid[:8]) is not None

        # Atomic transaction rollback on error
        with pytest.raises(RuntimeError), repo.transaction():
            repo.add_odometer_reading(vid, "2026-12-20T08:05:00+00:00", odometer_km=62000.0)
            raise RuntimeError("boom")
        assert repo.list_odometer_readings(vid) == []

        # Orphaned active trip recovery sets status='interrupted' using last sample timestamp
        recovered = repo.recover_orphaned_trips(vid)
        assert recovered == [tid]
        trip = repo.get_trip(tid)
        assert trip is not None
        assert trip["status"] == "interrupted"
        assert trip["ended_at"] is not None

    # Connection must be closed after exiting `with Repository(conn)`
    with pytest.raises(sqlite3.ProgrammingError):
        conn.execute("SELECT 1")


def test_rawlog_does_not_create_empty_file_on_open_failure_and_replay_skips_truncated(
    tmp_path: Path,
) -> None:
    class FailingTransport(Transport):
        def open(self) -> None:
            raise TransportError("adapter unreachable")

        def close(self) -> None:
            pass

        @property
        def is_open(self) -> bool:
            return False

        def send_command(self, cmd: str, timeout_s: float | None = None) -> str:
            raise TransportError("not open")

    log_path = tmp_path / "never_created.jsonl"
    raw = RawLoggingTransport(FailingTransport(), log_path)
    with pytest.raises(TransportError):
        raw.open()
    assert not log_path.exists()

    # ReplayTransport skips a truncated final line left by power loss
    truncated = tmp_path / "truncated.jsonl"
    truncated.write_text(
        '{"t": 1000.0, "cmd": "ATRV", "resp": "12.6V"}\n'
        '{"t": 1001.0, "cmd": "010C", "resp": "410C10C8"}\n'
        '{"t": 1002.0, "cmd": "010D", "resp": "410D',
        encoding="utf-8",
    )
    with ReplayTransport(truncated) as rep:
        assert rep.remaining == 2
        assert rep.skipped_malformed_lines == 1
        assert rep.send_command("ATRV") == "12.6V"


def test_daemon_survives_transient_timeout_and_stops_cleanly_on_stop_event() -> None:
    class FlakyTimeoutTransport(Transport):
        def __init__(self, stop_event: threading.Event) -> None:
            self._open = False
            self._t = 1000.0
            self._polls = 0
            self._stop_event = stop_event
            self.open_count = 0

        def open(self) -> None:
            self.open_count += 1
            self._open = True

        def close(self) -> None:
            self._open = False

        @property
        def is_open(self) -> bool:
            return self._open

        def now(self) -> float:
            self._t += 0.25
            return self._t

        def send_command(self, cmd: str, timeout_s: float | None = None) -> str:
            c = cmd.strip().upper()
            if c == "ATZ":
                return "ELM327 v2.1"
            if c in {"ATE0", "ATL0", "ATS0", "ATH0", "ATSP0", "ATSP5", "ATAT2"}:
                return "OK"
            if c == "ATDP":
                return "ISO 14230-4 (KWP FAST)"
            if c == "ATDPN":
                return "5"
            if c == "ATRV":
                return "14.2V"
            if c in {"03", "07", "0A"}:
                return "NO DATA"
            if c.startswith("0100"):
                return "4100983B0011"
            if c in {"0120", "0140"}:
                return "NO DATA"
            self._polls += 1
            # Inject 2 transient timeouts mid-trip (< max_consecutive_timeouts=4)
            if self._polls in {3, 4}:
                raise TransportTimeoutError("transient slow ECU response")
            if self._polls >= 8:
                self._stop_event.set()
            if c == "010C":
                return "410C10C8"  # 1074 RPM
            if c == "010D":
                return "410D28"  # 40 km/h
            if c == "0104":
                return "410466"  # 40% load
            return "NO DATA"

    cfg = AppConfig()
    cfg.adapter.multi_pid = False
    cfg.storage.save_raw_jsonl = False

    stop_event = threading.Event()
    flaky = FlakyTimeoutTransport(stop_event)

    with Repository(open_db(":memory:")) as repo:
        vid = repo.ensure_default_vehicle(cfg.vehicle)
        daemon = RecorderDaemon(
            cfg=cfg,
            repo=repo,
            vehicle_id=vid,
            transport_factory=lambda: flaky,
            on_trip_complete=lambda tid: analyze_and_store_trip(tid, cfg, repo),
            capabilities={"supported_mode01_hex": ["010C", "010D", "0104"], "multi_pid_supported": False},
            stop_event=stop_event,
            max_consecutive_timeouts=4,
        )
        completed = daemon.run(reconnect=True, poll_sleep_s=0.0)
        # Transient timeouts must NOT have triggered reconnect
        assert flaky.open_count == 1
        assert len(completed) == 1
        tr = repo.get_trip(completed[0])
        assert tr is not None
        assert tr["status"] == "interrupted"


def test_csv_export_neutralizes_formulas_and_preserves_numbers(tmp_path: Path) -> None:
    assert sanitize_csv_value("=1+1") == "'=1+1"
    assert sanitize_csv_value("+CMD") == "'+CMD"
    assert sanitize_csv_value("-2+3") == "'-2+3"
    assert sanitize_csv_value("@SUM(A1)") == "'@SUM(A1)"
    assert sanitize_csv_value("  =HYPERLINK()") == "'  =HYPERLINK()"
    assert sanitize_csv_value(-4.5) == -4.5

    with Repository(open_db(":memory:")) as repo:
        vid = repo.ensure_default_vehicle(VehicleConfig())
        repo.add_fillup(
            vehicle_id=vid,
            t_iso="2026-12-20T10:00:00+00:00",
            litres=20.0,
            price_per_litre=104.0,
            notes="=HYPERLINK(\"http://evil\")",
        )
        out_csv = tmp_path / "fillups.csv"
        count = export_dataset(repo.conn, what="fillups", fmt="csv", out_path=out_csv)
        assert count == 1
        with out_csv.open("r", encoding="utf-8", newline="") as f:
            rows = list(csv.DictReader(f))
        assert rows[0]["notes"].startswith("'=")
        assert rows[0]["litres"] == "20.0"
