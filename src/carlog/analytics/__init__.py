"""Post-trip analytics pipeline orchestrating trip summary, behaviour, gears, fuel, and health."""

from __future__ import annotations

from datetime import datetime
import math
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
from carlog.recorder.trip import should_continue_trip
from carlog.storage.repository import Repository, utc_iso
from carlog.types import FullTripStats

ALGO_VERSION = 2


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


def _parse_iso_ts(raw: object) -> float | None:
    if not isinstance(raw, str) or not raw.strip():
        return None
    try:
        return datetime.fromisoformat(raw.strip()).timestamp()
    except ValueError:
        return None


def consolidate_trips_by_window(cfg: AppConfig, repo: Repository, vehicle_id: str) -> list[str]:
    """Merge past non-active trips separated by <= continuation_window_s and return merged target IDs."""
    window_s = cfg.trip.continuation_window_s
    if not math.isfinite(window_s) or window_s <= 0.0:
        return []

    trips_asc = list(reversed(repo.list_trips(vehicle_id)))
    if len(trips_asc) < 2:
        return []

    entries: list[tuple[dict[str, Any], float, float]] = []
    for tr in trips_asc:
        started_s = _parse_iso_ts(tr.get("started_at"))
        if started_s is None:
            continue
        ended_s = _parse_iso_ts(tr.get("ended_at"))
        if ended_s is None:
            ended_s = repo.get_trip_max_sample_time(str(tr["id"]))
        if ended_s is None:
            ended_s = started_s
        entries.append((tr, started_s, ended_s))

    entries.sort(key=lambda item: item[1])

    groups: list[tuple[str, list[str], str | None, str]] = []
    anchor_id: str | None = None
    chain_end_s = 0.0
    chain_ended_iso: str | None = None
    chain_status = ""
    sources: list[str] = []

    def _flush() -> None:
        nonlocal anchor_id, sources
        if anchor_id is not None and sources:
            groups.append((anchor_id, list(sources), chain_ended_iso, chain_status))
        anchor_id = None
        sources = []

    for tr, started_s, ended_s in entries:
        status = str(tr.get("status") or "")
        if not math.isfinite(started_s) or not math.isfinite(ended_s) or status == "active":
            _flush()
            continue
        tid = str(tr["id"])
        raw_end = tr.get("ended_at")
        end_iso = str(raw_end) if isinstance(raw_end, str) and raw_end.strip() else utc_iso(ended_s)
        if anchor_id is None:
            anchor_id = tid
            chain_end_s = max(started_s, ended_s)
            chain_ended_iso = end_iso if ended_s >= started_s else utc_iso(started_s)
            chain_status = status
        elif should_continue_trip(chain_end_s, started_s, window_s):
            sources.append(tid)
            if ended_s >= chain_end_s and ended_s >= started_s:
                chain_end_s = ended_s
                chain_ended_iso = end_iso
            elif started_s >= chain_end_s:
                chain_end_s = started_s
                chain_ended_iso = utc_iso(started_s)
            chain_status = status
        else:
            _flush()
            anchor_id = tid
            chain_end_s = max(started_s, ended_s)
            chain_ended_iso = end_iso if ended_s >= started_s else utc_iso(started_s)
            chain_status = status
    _flush()

    if not groups:
        return []

    merged_target_ids: list[str] = []
    with repo.transaction():
        for target_id, source_ids, merged_ended_at, merged_status in groups:
            for source_id in source_ids:
                repo.merge_trips(
                    target_id,
                    source_id,
                    ended_at=merged_ended_at,
                    status=merged_status,
                )
            merged_target_ids.append(target_id)
    return merged_target_ids


def recompute_all_trips(
    cfg: AppConfig,
    repo: Repository,
    vehicle_id: str,
    *,
    consolidate: bool = True,
) -> int:
    """Recompute analytics in chronological order across all stored trips in O(N)."""
    merged_target_ids: list[str] = []
    if consolidate and cfg.trip.continuation_window_s > 0.0:
        merged_target_ids = consolidate_trips_by_window(cfg, repo, vehicle_id)

    # Refresh newly merged trips with seed fuel coeffs first so distance_factor
    # and fuel calibration windows include combined legs.
    if merged_target_ids:
        seed_coeffs = FuelCoefficients(
            c_load=cfg.fuel.c_load_seed,
            c_idle=cfg.fuel.c_idle_seed,
            calibrated=False,
            windows_used=0,
        )
        for tid in merged_target_ids:
            analyze_and_store_trip(
                tid,
                cfg,
                repo,
                dist_factor=1.0,
                coeffs=seed_coeffs,
                prior_ratios=None,
                prior_ratios_provided=True,
            )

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
