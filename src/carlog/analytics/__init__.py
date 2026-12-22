"""Post-trip analytics pipeline orchestrating trip summary, behaviour, gears, fuel, and health."""

from __future__ import annotations

from typing import Any

from carlog.analytics.behaviour import analyze_behaviour
from carlog.analytics.fillup_detect import check_and_create_pending_fillup
from carlog.analytics.fuel import (
    build_calibration_windows,
    calibrate_fuel_coefficients,
    estimate_trip_fuel,
)
from carlog.analytics.gears import estimate_gears
from carlog.analytics.health import extract_trip_health_metrics
from carlog.analytics.odometer import (
    compute_distance_correction_factor,
    estimate_odometer_km,
)
from carlog.analytics.series import samples_to_grid
from carlog.analytics.trip_stats import compute_trip_summary
from carlog.config import AppConfig
from carlog.storage.repository import Repository

ALGO_VERSION = 1


def analyze_and_store_trip(
    trip_id: str,
    cfg: AppConfig,
    repo: Repository,
) -> dict[str, Any] | None:
    """Run all post-trip analytics for `trip_id` and persist events, health snapshots, and stats."""
    trip = repo.get_trip(trip_id)
    if trip is None:
        return None

    vehicle_id = str(trip["vehicle_id"])
    raw_samples = repo.get_trip_samples(str(trip["id"]))
    grid = samples_to_grid(raw_samples, freq_s=0.25)

    # Distance correction factor from historical PID 0131 / odometer readings
    all_trips_desc = repo.list_trips(vehicle_id)
    all_trips_asc = list(reversed(all_trips_desc))
    odo_readings = repo.list_odometer_readings(vehicle_id)
    dist_factor = compute_distance_correction_factor(all_trips_asc, odo_readings)

    core = compute_trip_summary(grid, distance_factor=dist_factor, dt_s=0.25)

    events, behaviour_summary = analyze_behaviour(
        grid=grid,
        cfg=cfg.behaviour,
        distance_km=core["distance_km"],
        duration_s=core["duration_s"],
        idle_s=core["idle_s"],
        dt_s=0.25,
    )

    # Gear estimation (for manual transmission)
    prior_ratios = _latest_learned_gear_ratios(all_trips_desc, exclude_trip_id=str(trip["id"]))
    gear_summary: dict[str, Any] = {}
    if cfg.vehicle.transmission.lower() == "manual":
        gear_summary = estimate_gears(
            grid=grid,
            behaviour_cfg=cfg.behaviour,
            prior_ratios=prior_ratios,
            dt_s=0.25,
        )

    # Fuel model calibration from confirmed fill-ups + trip fuel estimation
    confirmed_fillups = repo.list_fillups(vehicle_id, status="confirmed")
    windows = build_calibration_windows(
        all_trips_asc,
        confirmed_fillups,
        tank_litres=cfg.vehicle.tank_litres,
    )
    coeffs = calibrate_fuel_coefficients(windows, cfg.fuel)
    fuel_summary = estimate_trip_fuel(
        grid=grid,
        cfg=cfg.fuel,
        coeffs=coeffs,
        distance_km=core["distance_km"],
        dt_s=0.25,
    )

    # Estimated odometer at trip start
    odo_start, _src = estimate_odometer_km(
        repo,
        vehicle_id,
        at_iso=str(trip["started_at"]),
        current_ecu_dist_km=(
            float(trip["ecu_dist_start_km"])
            if trip.get("ecu_dist_start_km") is not None
            else None
        ),
    )

    # Health snapshot extraction (preserve pre-crank resting_battery_v / crank_min_v captured pre-start)
    existing_pre = {
        str(r["metric"]): float(r["value"])
        for r in repo.list_health_snapshots(vehicle_id)
        if r.get("trip_id") == trip["id"] and r["metric"] in {"resting_battery_v", "crank_min_v"}
    }
    health_metrics = extract_trip_health_metrics(grid, cfg.health, dt_s=0.25)
    merged_health = {**health_metrics, **existing_pre}
    snap_time = str(trip.get("ended_at") or trip["started_at"])
    repo.replace_trip_health_snapshots(vehicle_id, str(trip["id"]), snap_time, merged_health)

    # Persist events, summary columns on trips, and full stats JSON
    repo.replace_trip_events(str(trip["id"]), [e.to_dict() for e in events])
    repo.update_trip_summary(
        str(trip["id"]),
        distance_km=core["distance_km"],
        fuel_l_est=fuel_summary["fuel_l"],
        fuel_method=fuel_summary["fuel_method"],
        odo_start_est=odo_start,
    )

    full_stats = {
        "trip": core,
        "behaviour": behaviour_summary,
        "gears": gear_summary,
        "fuel": fuel_summary,
        "health": merged_health,
        "distance_correction_factor": dist_factor,
    }
    repo.save_trip_stats(str(trip["id"]), full_stats, algo_version=ALGO_VERSION)

    # Check if fuel level jumped prior to this trip (auto-creates a pending fill-up if supported)
    check_and_create_pending_fillup(repo, vehicle_id, str(trip["id"]), cfg)

    return full_stats


def recompute_all_trips(cfg: AppConfig, repo: Repository, vehicle_id: str) -> int:
    """Recompute analytics in chronological order across all stored trips."""
    trips_asc = list(reversed(repo.list_trips(vehicle_id)))
    count = 0
    for tr in trips_asc:
        analyze_and_store_trip(str(tr["id"]), cfg, repo)
        count += 1
    return count


def _latest_learned_gear_ratios(
    trips_desc: list[dict[str, Any]],
    exclude_trip_id: str,
) -> list[float] | None:
    for tr in trips_desc:
        if tr["id"] == exclude_trip_id:
            continue
        st = tr.get("stats") or {}
        ratios_map = (st.get("gears") or {}).get("ratios_kmh_per_1000rpm") or {}
        if len(ratios_map) == 5:
            return [float(ratios_map[str(i)]) for i in range(1, 6)]
    return None
