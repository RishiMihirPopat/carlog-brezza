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

    # Start driving again later -> creates a brand-new trip 2
    ev2 = sm.step(1300.0, [SamplePoint(1300.0, "rpm", 800.0)])
    assert sm.state == TripState.IN_TRIP
    assert ev2.trip_id is not None and ev2.trip_id != trip1

    # Adapter unplugged mid-drive -> saved as 'interrupted'
    disc = sm.on_disconnected(1320.0)
    assert sm.state == TripState.DISCONNECTED
    assert disc.finalized_status == "interrupted"
    assert repo.get_trip(ev2.trip_id)["status"] == "interrupted"
