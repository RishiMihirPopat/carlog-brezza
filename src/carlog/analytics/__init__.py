"""Post-trip analytics pipeline orchestrating trip summary, behaviour, gears, fuel, and health."""

from __future__ import annotations

from typing import Any

from carlog.analytics.behaviour import analyze_behaviour
from carlog.analytics.fillup_detect import check_and_create_pending_fillup
from carlog.analytics.fuel import (
    FuelCoefficients,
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
from carlog.types import FullTripStats

ALGO_VERSION = 1


def analyze_and_store_trip(
    trip_id: str,
    cfg: AppConfig,
    repo: Repository,
    *,
    trip: dict[str, Any] | None = None,
    dist_factor: float | None = None,
    coeffs: FuelCoefficients | None = None,
    prior_ratios: list[float] | None = None,
    prior_ratios_provided: bool = False,
    odo_readings: list[dict[str, Any]] | None = None,
    confirmed_fillups: list[dict[str, Any]] | None = None,
    trips_asc: list[dict[str, Any]] | None = None,
) -> FullTripStats | None:
    """Run all post-trip analytics for `trip_id` and persist events, health snapshots, and stats."""
    trip_row = trip if trip is not None else repo.get_trip(trip_id)
    if trip_row is None:
        return None

    vehicle_id = str(trip_row["vehicle_id"])
    tid = str(trip_row["id"])
    raw_samples = repo.get_trip_samples(tid)
    grid = samples_to_grid(raw_samples, freq_s=0.25)

    # Load vehicle-wide context lazily only when not precomputed by recompute_all_trips
    all_trips_desc: list[dict[str, Any]] | None = None
    all_trips_asc = trips_asc
    if all_trips_asc is None:
        all_trips_desc = repo.list_trips(vehicle_id)
        all_trips_asc = list(reversed(all_trips_desc))
    readings = odo_readings if odo_readings is not None else repo.list_odometer_readings(vehicle_id)
    fillups = (
        confirmed_fillups
        if confirmed_fillups is not None
        else repo.list_fillups(vehicle_id, status="confirmed")
    )

    # Distance correction factor from historical PID 0131 / odometer readings
    active_dist_factor = (
        dist_factor
        if dist_factor is not None
        else compute_distance_correction_factor(all_trips_asc, readings)
    )

    core = compute_trip_summary(grid, distance_factor=active_dist_factor, dt_s=0.25)

    events, behaviour_summary = analyze_behaviour(
        grid=grid,
        cfg=cfg.behaviour,
        distance_km=core["distance_km"],
        duration_s=core["duration_s"],
        idle_s=core["idle_s"],
        dt_s=0.25,
    )

    # Gear estimation (for manual transmission)
    if prior_ratios_provided:
        active_prior_ratios = prior_ratios
    else:
        desc_for_gears = all_trips_desc if all_trips_desc is not None else list(reversed(all_trips_asc))
        active_prior_ratios = _latest_learned_gear_ratios(desc_for_gears, exclude_trip_id=tid)
    gear_summary: dict[str, Any] = {}
    if cfg.vehicle.transmission.lower() == "manual":
        gear_summary = estimate_gears(
            grid=grid,
            behaviour_cfg=cfg.behaviour,
            prior_ratios=active_prior_ratios,
            dt_s=0.25,
        )

    # Fuel model calibration from confirmed fill-ups + trip fuel estimation
    if coeffs is not None:
        active_coeffs = coeffs
    else:
        windows = build_calibration_windows(
            all_trips_asc,
            fillups,
            tank_litres=cfg.vehicle.tank_litres,
        )
        active_coeffs = calibrate_fuel_coefficients(windows, cfg.fuel)
    fuel_summary = estimate_trip_fuel(
        grid=grid,
        cfg=cfg.fuel,
        coeffs=active_coeffs,
        distance_km=core["distance_km"],
        dt_s=0.25,
    )

    # Estimated odometer at trip start
    odo_start, _src = estimate_odometer_km(
        repo,
        vehicle_id,
        at_iso=str(trip_row["started_at"]),
        current_ecu_dist_km=(
            float(trip_row["ecu_dist_start_km"])
            if trip_row.get("ecu_dist_start_km") is not None
            else None
        ),
        readings=readings,
        confirmed_fillups=fillups,
        trips_asc=all_trips_asc,
    )

    # Health snapshot extraction (preserve pre-crank resting_battery_v / crank_min_v captured pre-start)
    existing_pre = {
        str(r["metric"]): float(r["value"])
        for r in repo.get_trip_health_snapshots(tid)
        if r["metric"] in {"resting_battery_v", "crank_min_v"}
    }
    health_metrics = extract_trip_health_metrics(grid, cfg.health, dt_s=0.25)
    merged_health = {**health_metrics, **existing_pre}
    snap_time = str(trip_row.get("ended_at") or trip_row["started_at"])
    full_stats: FullTripStats = {
        "trip": core,
        "behaviour": behaviour_summary,
        "gears": gear_summary,
        "fuel": fuel_summary,
        "health": merged_health,
        "distance_correction_factor": active_dist_factor,
    }

    with repo.transaction():
        repo.replace_trip_health_snapshots(vehicle_id, tid, snap_time, merged_health)
        repo.replace_trip_events(tid, [e.to_dict() for e in events])
        repo.update_trip_summary(
            tid,
            distance_km=core["distance_km"],
            fuel_l_est=fuel_summary["fuel_l"],
            fuel_method=fuel_summary["fuel_method"],
            odo_start_est=odo_start,
        )
        repo.save_trip_stats(tid, dict(full_stats), algo_version=ALGO_VERSION)
        # Check if fuel level jumped prior to this trip (auto-creates a pending fill-up if supported)
        check_and_create_pending_fillup(repo, vehicle_id, tid, cfg)

    return full_stats


def recompute_all_trips(cfg: AppConfig, repo: Repository, vehicle_id: str) -> int:
    """Recompute analytics in chronological order across all stored trips in O(N)."""
    trips_asc = list(reversed(repo.list_trips(vehicle_id)))
    if not trips_asc:
        return 0

    odo_readings = repo.list_odometer_readings(vehicle_id)
    confirmed_fillups = repo.list_fillups(vehicle_id, status="confirmed")
    dist_factor = compute_distance_correction_factor(trips_asc, odo_readings)
    windows = build_calibration_windows(
        trips_asc,
        confirmed_fillups,
        tank_litres=cfg.vehicle.tank_litres,
    )
    coeffs = calibrate_fuel_coefficients(windows, cfg.fuel)

    rolling_ratios: list[float] | None = None
    count = 0
    for tr in trips_asc:
        stats = analyze_and_store_trip(
            str(tr["id"]),
            cfg,
            repo,
            trip=tr,
            dist_factor=dist_factor,
            coeffs=coeffs,
            prior_ratios=rolling_ratios,
            prior_ratios_provided=True,
            odo_readings=odo_readings,
            confirmed_fillups=confirmed_fillups,
            trips_asc=trips_asc,
        )
        if stats is not None:
            tr["distance_km"] = stats["trip"]["distance_km"]
            tr["stats"] = stats
            ratios_map = (stats.get("gears") or {}).get("ratios_kmh_per_1000rpm") or {}
            if len(ratios_map) == 5:
                rolling_ratios = [float(ratios_map[str(i)]) for i in range(1, 6)]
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
