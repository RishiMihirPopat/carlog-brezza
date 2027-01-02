"""Shared TypedDict domain contracts for CarLog analytics payloads."""

from __future__ import annotations

from typing import Any, TypedDict


class TripSummaryStats(TypedDict):
    duration_s: float
    raw_distance_km: float
    distance_km: float
    moving_s: float
    idle_s: float
    avg_speed_kmh: float
    avg_moving_speed_kmh: float
    max_speed_kmh: float
    max_rpm: float
    avg_rpm: float
    stop_count: int
    stops_per_km: float
    speed_bands_s: dict[str, float]
    speed_bands_pct: dict[str, float]
    drive_type: str
    leg_count: int
    paused_s: float


class BehaviourSummary(TypedDict):
    event_counts: dict[str, int]
    lugging_s: float
    over_rev_s: float
    cold_abuse_s: float
    coasting_pct: float
    hot_turbo_shutdown: bool
    eco_score: float
    eco_penalties: dict[str, float]
    eco_weights: dict[str, float]


class FuelSummary(TypedDict):
    fuel_l: float
    idle_fuel_l: float
    fuel_method: str
    km_per_l: float | None
    cost_est: float
    cost_per_km: float | None
    load_rpm_hours: float
    running_hours: float
    c_load: float
    c_idle: float


class FillupIntervalSummary(TypedDict):
    from_t: str
    to_t: str
    distance_km: float
    litres: float
    km_per_l: float
    cost_per_km: float


class FillupMileageSummary(TypedDict):
    true_km_per_l: float | None
    true_cost_per_km: float | None
    intervals: list[FillupIntervalSummary]


class HealthMetricSummary(TypedDict):
    label: str
    unit: str
    count: int
    latest: float
    baseline_median: float | None
    robust_z: float | None


class FullTripStats(TypedDict):
    trip: TripSummaryStats
    behaviour: BehaviourSummary
    gears: dict[str, Any]
    fuel: FuelSummary
    health: dict[str, float]
    distance_correction_factor: float
