"""Automatic fill-up detection from fuel-level jumps between trips (when PID 2F/Mode 22 exists)."""

from __future__ import annotations

import numpy as np

from carlog.analytics.odometer import estimate_odometer_km
from carlog.config import AppConfig
from carlog.storage.repository import Repository


def check_and_create_pending_fillup(
    repo: Repository,
    vehicle_id: str,
    curr_trip_id: str,
    cfg: AppConfig,
    max_unlogged_gap_km: float = 2.0,
) -> str | None:
    """Compare fuel_level_pct at the start of `curr_trip_id` with the end of the previous trip.

    Skipped if PID 0131 (`ecu_dist_start_km - prev.ecu_dist_end_km`) shows unlogged driving
    between the two trips. Creates a `status='pending'` fill-up if jump >= fillup_jump_pct.
    """
    trips_desc = repo.list_trips(vehicle_id)
    trips_asc = list(reversed(trips_desc))
    curr_idx = next((i for i, t in enumerate(trips_asc) if t["id"] == curr_trip_id), None)
    if curr_idx is None or curr_idx == 0:
        return None

    prev_trip = trips_asc[curr_idx - 1]
    curr_trip = trips_asc[curr_idx]

    # Check PID 0131 for unlogged driving gap in between
    prev_ecu_end = prev_trip.get("ecu_dist_end_km")
    curr_ecu_start = curr_trip.get("ecu_dist_start_km")
    if prev_ecu_end is not None and curr_ecu_start is not None:
        gap_km = float(curr_ecu_start) - float(prev_ecu_end)
        if gap_km > max_unlogged_gap_km:
            return None

    prev_level = _trip_edge_fuel_level(repo, str(prev_trip["id"]), edge="end")
    curr_level = _trip_edge_fuel_level(repo, str(curr_trip["id"]), edge="start")
    if prev_level is None or curr_level is None:
        return None

    jump_pct = curr_level - prev_level
    if jump_pct < cfg.fuel.fillup_jump_pct:
        return None

    # Avoid duplicate pending/confirmed fillup between prev_trip end and curr_trip start
    t_prev_end = str(prev_trip.get("ended_at") or prev_trip["started_at"])
    t_curr_start = str(curr_trip["started_at"])
    existing = repo.list_fillups(vehicle_id)
    for f in existing:
        ft = str(f["t"])
        if t_prev_end <= ft <= t_curr_start:
            return None

    est_litres = round((jump_pct / 100.0) * cfg.vehicle.tank_litres, 2)
    full_tank = curr_level >= 93.0
    odo_est, odo_src = estimate_odometer_km(
        repo,
        vehicle_id,
        at_iso=t_curr_start,
        current_ecu_dist_km=float(curr_ecu_start) if curr_ecu_start is not None else None,
    )

    return repo.add_fillup(
        vehicle_id=vehicle_id,
        t_iso=t_curr_start,
        litres=est_litres,
        price_per_litre=cfg.fuel.price_per_litre,
        odometer_km=odo_est,
        odometer_source=odo_src,
        full_tank=full_tank,
        status="pending",
        source="fuel_level",
        fuel_level_before=round(prev_level, 1),
        fuel_level_after=round(curr_level, 1),
        notes="Auto-detected from fuel level jump; confirm with actual receipt/UPI amount",
    )


def _trip_edge_fuel_level(repo: Repository, trip_id: str, edge: str) -> float | None:
    rows = repo.conn.execute(
        "SELECT value FROM samples WHERE trip_id = ? AND pid = 'fuel_level_pct' ORDER BY t ASC",
        (trip_id,),
    ).fetchall()
    if not rows:
        return None
    vals = [float(r["value"]) for r in rows]
    # Median of first/last 5 readings smooths out fuel slosh
    slice_vals = vals[:5] if edge == "start" else vals[-5:]
    return float(np.median(slice_vals))
