"""Odometer estimation from PID 0131, unlogged-distance detection, and speedo calibration."""

from __future__ import annotations

from typing import Any

from carlog.storage.repository import Repository


def compute_distance_correction_factor(
    trips: list[dict[str, Any]],
    odo_readings: list[dict[str, Any]] | None = None,
) -> float:
    """Compute speed-integration correction factor (true_km / raw_obd_km), clamped to [0.85, 1.15].

    Compares PID 0131 (ECU distance since codes cleared) deltas against raw speed-integrated
    distance across completed trips.
    """
    ecu_sum = 0.0
    obd_sum = 0.0
    for tr in trips:
        e0 = tr.get("ecu_dist_start_km")
        e1 = tr.get("ecu_dist_end_km")
        raw_d = None
        stats = tr.get("stats")
        if isinstance(stats, dict):
            trip_stats = stats.get("trip")
            if isinstance(trip_stats, dict):
                raw_d = trip_stats.get("raw_distance_km")
            if raw_d is None:
                raw_d = stats.get("raw_distance_km")
        if raw_d is None:
            raw_d = tr.get("distance_km")
        if e0 is not None and e1 is not None and raw_d is not None:
            delta_ecu = float(e1) - float(e0)
            if 2.0 <= delta_ecu <= 2000.0 and float(raw_d) > 1.0:
                ratio = delta_ecu / float(raw_d)
                if 0.80 <= ratio <= 1.25:
                    ecu_sum += delta_ecu
                    obd_sum += float(raw_d)

    if obd_sum >= 10.0:
        return round(min(1.15, max(0.85, ecu_sum / obd_sum)), 4)

    # Secondary fallback: compare user-entered odometer readings if >= 2 have ecu_distance_km
    if odo_readings and len(odo_readings) >= 2:
        first, last = odo_readings[0], odo_readings[-1]
        if (
            first.get("ecu_distance_km") is not None
            and last.get("ecu_distance_km") is not None
        ):
            d_odo = float(last["odometer_km"]) - float(first["odometer_km"])
            d_ecu = float(last["ecu_distance_km"]) - float(first["ecu_distance_km"])
            if d_odo > 10.0 and d_ecu > 10.0:
                return round(min(1.15, max(0.85, d_odo / d_ecu)), 4)

    return 1.0


def detect_unlogged_gaps(trips_asc: list[dict[str, Any]], min_gap_km: float = 2.0) -> list[dict[str, Any]]:
    """Identify unlogged driving between consecutive sessions using PID 0131 (ecu_distance_km).

    trips_asc must be ordered chronologically (oldest first).
    """
    gaps: list[dict[str, Any]] = []
    prev_end_ecu: float | None = None
    prev_trip_id: str | None = None

    for tr in trips_asc:
        curr_start = tr.get("ecu_dist_start_km")
        if prev_end_ecu is not None and curr_start is not None:
            diff = float(curr_start) - prev_end_ecu
            # Ignore negative diffs (DTC clear resets PID 0131 to 0)
            if diff >= min_gap_km:
                gaps.append(
                    {
                        "prev_trip_id": prev_trip_id,
                        "curr_trip_id": tr["id"],
                        "unlogged_km": round(diff, 2),
                    }
                )
        if tr.get("ecu_dist_end_km") is not None:
            prev_end_ecu = float(tr["ecu_dist_end_km"])
            prev_trip_id = str(tr["id"])
        elif curr_start is not None and tr.get("distance_km") is not None:
            prev_end_ecu = float(curr_start) + float(tr["distance_km"])
            prev_trip_id = str(tr["id"])

    return gaps


def estimate_odometer_km(
    repo: Repository,
    vehicle_id: str,
    at_iso: str | None = None,
    current_ecu_dist_km: float | None = None,
    *,
    readings: list[dict[str, Any]] | None = None,
    confirmed_fillups: list[dict[str, Any]] | None = None,
    trips_asc: list[dict[str, Any]] | None = None,
) -> tuple[float | None, str]:
    """Estimate vehicle odometer at `at_iso` (or latest) without manual typing every time.

    Returns (odometer_km, source_kind) where source_kind is 'entered' or 'estimated'.
    """
    odo_readings = readings if readings is not None else repo.list_odometer_readings(vehicle_id)
    all_confirmed = (
        confirmed_fillups
        if confirmed_fillups is not None
        else repo.list_fillups(vehicle_id, status="confirmed")
    )
    fillups = [
        f
        for f in all_confirmed
        if f.get("odometer_km") is not None and f.get("odometer_source") == "entered"
    ]

    anchors: list[tuple[str, float, float | None]] = [
        (str(r["t"]), float(r["odometer_km"]), r.get("ecu_distance_km")) for r in odo_readings
    ]
    for f in fillups:
        anchors.append((str(f["t"]), float(f["odometer_km"]), None))

    if not anchors:
        return None, "estimated"

    anchors.sort(key=lambda x: x[0])
    if at_iso is not None:
        prior = [a for a in anchors if a[0] <= at_iso]
        anchor_t, anchor_odo, anchor_ecu = prior[-1] if prior else anchors[0]
    else:
        anchor_t, anchor_odo, anchor_ecu = anchors[-1]

    # Prefer exact PID 0131 delta when available (captures unlogged drives automatically!)
    if trips_asc is None:
        trips_desc = repo.list_trips(vehicle_id)
        trips_asc = list(reversed(trips_desc))

    if current_ecu_dist_km is None:
        relevant_trips = [
            t for t in trips_asc if at_iso is None or str(t["started_at"]) <= at_iso
        ]
        for tr in reversed(relevant_trips):
            if tr.get("ecu_dist_end_km") is not None:
                current_ecu_dist_km = float(tr["ecu_dist_end_km"])
                break
            if tr.get("ecu_dist_start_km") is not None:
                current_ecu_dist_km = float(tr["ecu_dist_start_km"]) + float(tr.get("distance_km") or 0.0)
                break

    if anchor_ecu is not None and current_ecu_dist_km is not None:
        delta = float(current_ecu_dist_km) - float(anchor_ecu)
        if delta >= 0.0:
            return round(anchor_odo + delta, 1), "estimated"

    # Fallback: add logged trip distances since anchor_t
    added_km = 0.0
    for tr in trips_asc:
        st = str(tr["started_at"])
        if st > anchor_t and (at_iso is None or st <= at_iso):
            added_km += float(tr.get("distance_km") or 0.0)

    return round(anchor_odo + added_km, 1), "estimated"
