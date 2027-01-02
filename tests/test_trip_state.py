"""Unit tests for the TripStateMachine transitions, 90 s grace window, and voltage capture."""

from __future__ import annotations

from carlog.config import VehicleConfig
from carlog.obd.poller import SamplePoint
from carlog.recorder.trip import TripState, TripStateMachine
from carlog.storage.db import open_db
from carlog.storage.repository import Repository


def _make_repo() -> tuple[Repository, str]:
    conn = open_db(":memory:")
    repo = Repository(conn)
    vid = repo.ensure_default_vehicle(VehicleConfig())
    return repo, vid


def test_short_stop_merges_and_long_stop_splits_trips() -> None:
    repo, vid = _make_repo()
    finalized: list[tuple[str, str]] = []
    sm = TripStateMachine(
        repo=repo,
        vehicle_id=vid,
        end_grace_s=90.0,
        on_trip_finalized=lambda tid, st, _t: finalized.append((tid, st)),
    )

    assert sm.state == TripState.DISCONNECTED
    sm.on_connected(1000.0)
    assert sm.state == TripState.CONNECTED

    # Ignition on, engine off: resting battery 12.5 V, then starter crank dip to 9.9 V
    sm.step(1001.0, [SamplePoint(1001.0, "battery_v", 12.5), SamplePoint(1001.0, "rpm", 0.0)])
    assert sm.state == TripState.WAITING
    sm.step(1002.0, [SamplePoint(1002.0, "battery_v", 9.9), SamplePoint(1002.0, "rpm", 0.0)])

    # Engine fires (RPM = 820) -> IN_TRIP
    ev = sm.step(1003.0, [SamplePoint(1003.0, "rpm", 820.0), SamplePoint(1003.0, "speed_kmh", 0.0)])
    assert sm.state == TripState.IN_TRIP
    trip1 = ev.trip_id
    assert trip1 is not None

    # Pre-crank resting voltage and cranking dip were persisted as health snapshots
    snaps = {r["metric"]: r["value"] for r in repo.list_health_snapshots(vid)}
    assert snaps["resting_battery_v"] == 12.5
    assert snaps["crank_min_v"] == 9.9

    # Drive for 30 s, then stall/stop engine at traffic light for 45 s (< 90 s grace)
    sm.step(1030.0, [SamplePoint(1030.0, "rpm", 1800.0), SamplePoint(1030.0, "speed_kmh", 45.0)])
    sm.step(1040.0, [SamplePoint(1040.0, "rpm", 0.0), SamplePoint(1040.0, "speed_kmh", 0.0)])
    assert sm.state == TripState.ENDING

    # Restart after 45 s -> resumes SAME trip!
    sm.step(1085.0, [SamplePoint(1085.0, "rpm", 850.0), SamplePoint(1085.0, "speed_kmh", 0.0)])
    assert sm.state == TripState.IN_TRIP
    assert sm.current_trip_id == trip1
    assert finalized == []

    # Park and shut off engine for >= 90 s -> finalizes trip 1 and returns to WAITING
    sm.step(1100.0, [SamplePoint(1100.0, "rpm", 0.0), SamplePoint(1100.0, "speed_kmh", 0.0)])
    assert sm.state == TripState.ENDING
    sm.step(1191.0, [SamplePoint(1191.0, "rpm", 0.0)])
    assert sm.state == TripState.WAITING
    assert finalized == [(trip1, "complete")]

    # Restart 30 min later (4:00 -> 4:30, within default 3600 s window) across reconnect -> continues trip1!
    sm.on_disconnected(1200.0)
    sm.on_connected(2900.0)
    sm.step(2900.0, [SamplePoint(2900.0, "battery_v", 12.8), SamplePoint(2900.0, "rpm", 0.0)])
    sm.step(2901.0, [SamplePoint(2901.0, "battery_v", 10.4), SamplePoint(2901.0, "rpm", 0.0)])
    ev_cont = sm.step(2902.0, [SamplePoint(2902.0, "rpm", 800.0)])
    assert sm.state == TripState.IN_TRIP
    assert ev_cont.trip_id == trip1
    trip1_row = repo.get_trip(trip1)
    assert trip1_row["status"] == "active"
    # Pre-crank snapshots from initial cold start are preserved
    snaps_after = {r["metric"]: r["value"] for r in repo.list_health_snapshots(vid)}
    assert snaps_after["resting_battery_v"] == 12.5
    assert snaps_after["crank_min_v"] == 9.9

    # Park and finalize trip1 again
    sm.step(3000.0, [SamplePoint(3000.0, "rpm", 0.0)])
    sm.step(3091.0, [SamplePoint(3091.0, "rpm", 0.0)])
    assert sm.state == TripState.WAITING
    assert finalized == [(trip1, "complete"), (trip1, "complete")]

    # Start driving more than 1 hour later (+3700 s after end at 3000.0) -> creates a brand-new trip 2
    ev2 = sm.step(6700.0, [SamplePoint(6700.0, "rpm", 800.0)])
    assert sm.state == TripState.IN_TRIP
    assert ev2.trip_id is not None and ev2.trip_id != trip1

    # Adapter unplugged mid-drive -> saved as 'interrupted'
    disc = sm.on_disconnected(6720.0)
    assert sm.state == TripState.DISCONNECTED
    assert disc.finalized_status == "interrupted"
    assert repo.get_trip(ev2.trip_id)["status"] == "interrupted"


def test_continuation_window_zero_and_negative_gap_split_trips() -> None:
    repo, vid = _make_repo()
    sm = TripStateMachine(
        repo=repo,
        vehicle_id=vid,
        end_grace_s=90.0,
        continuation_window_s=0.0,
    )
    sm.on_connected(1000.0)
    ev1 = sm.step(1000.0, [SamplePoint(1000.0, "rpm", 900.0)])
    assert ev1.trip_id is not None
    sm.step(1050.0, [SamplePoint(1050.0, "rpm", 0.0)])
    sm.step(1141.0, [SamplePoint(1141.0, "rpm", 0.0)])
    # Disabled window (0.0) splits even after 10 min
    ev2 = sm.step(1650.0, [SamplePoint(1650.0, "rpm", 900.0)])
    assert ev2.trip_id is not None and ev2.trip_id != ev1.trip_id

    # Negative timestamp gap (out-of-order replay) never merges even with 3600 s window
    repo2, vid2 = _make_repo()
    sm2 = TripStateMachine(
        repo=repo2,
        vehicle_id=vid2,
        end_grace_s=90.0,
        continuation_window_s=3600.0,
    )
    sm2.on_connected(5000.0)
    r1 = sm2.step(5000.0, [SamplePoint(5000.0, "rpm", 900.0)])
    assert r1.trip_id is not None
    sm2.step(5100.0, [SamplePoint(5100.0, "rpm", 0.0)])
    sm2.step(5191.0, [SamplePoint(5191.0, "rpm", 0.0)])
    r2 = sm2.step(4000.0, [SamplePoint(4000.0, "rpm", 900.0)])
    assert r2.trip_id is not None and r2.trip_id != r1.trip_id
