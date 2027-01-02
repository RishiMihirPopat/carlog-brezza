"""Per-trip health snapshots and robust z-score drift alerts tailored to the 1.3 DDiS diesel."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import numpy as np
import pandas as pd

from carlog.analytics.series import get_active_mask
from carlog.config import HealthConfig
from carlog.types import HealthMetricSummary

# Metric metadata: (human label, unit, alert_direction)
# alert_direction: 'high' = alert only if drifting UP, 'low' = alert only if drifting DOWN, 'both' = either
HEALTH_METRIC_META: dict[str, tuple[str, str, str]] = {
    "resting_battery_v": ("Resting battery voltage", "V", "low"),
    "crank_min_v": ("Cranking voltage dip", "V", "low"),
    "charging_voltage_v": ("Alternator charging voltage", "V", "both"),
    "warmup_to_80c_s": ("Coolant warm-up time to 80 C (thermostat)", "s", "high"),
    "max_coolant_c": ("Peak coolant temperature", "C", "high"),
    "boost_at_load_kpa": ("Turbo boost @ 1800-2600 RPM high load", "kPa", "low"),
    "rail_pressure_at_load_kpa": ("Fuel rail pressure @ high load", "kPa", "both"),
    "warm_idle_rpm_std": ("Warm-idle RPM std dev (injectors/mounts)", "rpm", "high"),
    "warm_idle_maf_gps": ("Warm-idle MAF airflow (EGR/intake health)", "g/s", "both"),
    "intercooler_delta_c": ("IAT - ambient @ >=50 km/h (intercooler)", "C", "high"),
}


@dataclass(frozen=True)
class HealthAlert:
    metric: str
    label: str
    severity: str  # warning | critical
    latest: float
    baseline_median: float | None
    robust_z: float | None
    message: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "metric": self.metric,
            "label": self.label,
            "severity": self.severity,
            "latest": self.latest,
            "baseline_median": self.baseline_median,
            "robust_z": self.robust_z,
            "message": self.message,
        }


def extract_trip_health_metrics(
    grid: pd.DataFrame,
    cfg: HealthConfig,
    dt_s: float = 0.25,
) -> dict[str, float]:
    """Compute one health snapshot per metric from a completed trip's 250 ms grid."""
    if grid.empty:
        return {}

    metrics: dict[str, float] = {}
    active_leg_arr = get_active_mask(grid)
    active_leg = pd.Series(active_leg_arr, index=grid.index)
    rpm = grid["rpm"].fillna(0.0) if "rpm" in grid.columns else pd.Series(0.0, index=grid.index)
    speed = grid["speed_kmh"].fillna(0.0) if "speed_kmh" in grid.columns else pd.Series(0.0, index=grid.index)
    load = (
        grid["engine_load_pct"].fillna(0.0)
        if "engine_load_pct" in grid.columns
        else pd.Series(0.0, index=grid.index)
    )

    # 1. Alternator charging voltage while engine running
    volt_col = (
        "battery_v"
        if "battery_v" in grid.columns
        else ("ecu_voltage_v" if "ecu_voltage_v" in grid.columns else None)
    )
    if volt_col is not None:
        running_v = grid.loc[active_leg & (rpm > 700.0), volt_col].dropna()
        if len(running_v) >= 4:
            # Brezza uses a smart-charging alternator (14.2-14.7 V during recovery/overrun,
            # ~12.3-12.8 V float once charged); use p90 so float mode doesn't trigger false alerts
            # while dead (< 13.0 V) or overcharging (> 14.7 V) alternators still alert reliably.
            metrics["charging_voltage_v"] = round(
                float(np.percentile(running_v.to_numpy(dtype=float), 90)), 2
            )
        # Also detect cranking dip if present at very start of grid
        head_len = max(1, round(5.0 / dt_s))
        head_v = grid[volt_col].iloc[:head_len].loc[active_leg.iloc[:head_len]].dropna()
        if not head_v.empty and float(head_v.min()) < 11.2:
            metrics["crank_min_v"] = round(float(head_v.min()), 2)

    # 2. Coolant peak and thermostat warm-up time to 80 C (only on cold starts <= 40 C, first leg only)
    if "coolant_c" in grid.columns:
        active_coolant = grid.loc[active_leg, "coolant_c"].dropna()
        if not active_coolant.empty:
            metrics["max_coolant_c"] = round(float(active_coolant.max()), 1)
        inactive_positions = np.flatnonzero(~active_leg_arr)
        first_leg_end = int(inactive_positions[0]) if len(inactive_positions) > 0 else len(grid)
        first_leg_coolant = grid["coolant_c"].iloc[:first_leg_end].dropna()
        if not first_leg_coolant.empty and float(first_leg_coolant.iloc[0]) <= 40.0:
            reached = first_leg_coolant[first_leg_coolant >= cfg.warmup_target_c]
            if not reached.empty:
                t0 = float(first_leg_coolant.index[0])
                t_warm = float(reached.index[0])
                metrics["warmup_to_80c_s"] = round(t_warm - t0, 1)

    # 3. Turbo boost (MAP - baro) in reference torque band (1800-2600 RPM, load >= 65%)
    torque_band = active_leg & (rpm >= 1800.0) & (rpm <= 2600.0) & (load >= 65.0)
    if "map_kpa" in grid.columns and int(torque_band.sum()) >= 4:
        baro = (
            grid["baro_kpa"].ffill().bfill()
            if "baro_kpa" in grid.columns and grid["baro_kpa"].notna().any()
            else pd.Series(95.0, index=grid.index)  # ~540 m Hyderabad default
        )
        boost = (grid["map_kpa"] - baro).loc[torque_band].dropna()
        if len(boost) >= 4:
            metrics["boost_at_load_kpa"] = round(float(boost.median()), 1)

    # 4. Fuel rail pressure in the same reference load band
    rail_col = (
        "rail_pressure_kpa"
        if "rail_pressure_kpa" in grid.columns
        else ("rail_abs_pressure_kpa" if "rail_abs_pressure_kpa" in grid.columns else None)
    )
    if rail_col is not None and int(torque_band.sum()) >= 4:
        rail_vals = grid.loc[torque_band, rail_col].dropna()
        if len(rail_vals) >= 4:
            metrics["rail_pressure_at_load_kpa"] = round(float(rail_vals.median()), 0)

    # 5. Warm-idle RPM stability & warm-idle MAF (EGR/MAF health on 1.3 DDiS)
    is_warm = (
        (grid["coolant_c"] >= 75.0)
        if "coolant_c" in grid.columns
        else pd.Series(True, index=grid.index)
    )
    warm_idle = active_leg & is_warm & (speed < 1.0) & (rpm >= 650.0) & (rpm <= 1000.0)
    min_idle_steps = max(8, round(8.0 / dt_s))
    if int(warm_idle.sum()) >= min_idle_steps:
        idle_rpm = rpm.loc[warm_idle]
        metrics["warm_idle_rpm_std"] = round(float(idle_rpm.std(ddof=0)), 2)
        if "maf_gps" in grid.columns:
            idle_maf = grid.loc[warm_idle, "maf_gps"].dropna()
            if len(idle_maf) >= min_idle_steps:
                metrics["warm_idle_maf_gps"] = round(float(idle_maf.median()), 2)

    # 6. Intercooler delta (IAT - ambient while cruising >= 50 km/h)
    if "iat_c" in grid.columns and "ambient_c" in grid.columns:
        cruise = active_leg & (speed >= 50.0)
        if int(cruise.sum()) >= 8:
            delta = (grid["iat_c"] - grid["ambient_c"]).loc[cruise].dropna()
            if len(delta) >= 8:
                metrics["intercooler_delta_c"] = round(float(delta.median()), 1)

    return metrics


def evaluate_health_trends(
    snapshots: list[dict[str, Any]],
    cfg: HealthConfig,
) -> tuple[dict[str, HealthMetricSummary], list[HealthAlert]]:
    """Evaluate per-metric baselines and flag hard threshold or robust z-score drifts.

    Maths (robust z-score over up to `baseline_window` prior trips):
    - median = median(baseline)
    - sigma_mad = max(floor_sigma, 1.4826 * median(|baseline - median|))
    - z = (latest - median) / sigma_mad
    """
    ordered = (
        sorted(snapshots, key=lambda r: str(r.get("t") or ""))
        if any(r.get("t") is not None for r in snapshots)
        else snapshots
    )
    by_metric: dict[str, list[float]] = {}
    for row in ordered:
        by_metric.setdefault(str(row["metric"]), []).append(float(row["value"]))

    summaries: dict[str, HealthMetricSummary] = {}
    alerts: list[HealthAlert] = []
    baseline_window = max(1, int(cfg.baseline_window))

    for metric, values in by_metric.items():
        if not values:
            continue
        label, unit, direction = HEALTH_METRIC_META.get(metric, (metric, "", "both"))
        latest = values[-1]
        prior = values[-(baseline_window + 1) : -1]

        med: float | None = None
        z_val: float | None = None
        if len(prior) >= 5:
            arr = np.array(prior, dtype=float)
            med = round(float(np.median(arr)), 2)
            mad = float(np.median(np.abs(arr - med)))
            # Prevent zero-division when historical readings were identical; 2% relative floor
            sigma = max(1e-3, abs(med) * 0.02, 1.4826 * mad)
            z_val = round((latest - med) / sigma, 2)

        summaries[metric] = {
            "label": label,
            "unit": unit,
            "count": len(values),
            "latest": round(latest, 2),
            "baseline_median": med,
            "robust_z": z_val,
        }

        # Hard safety threshold checks
        hard_alert = _check_hard_thresholds(metric, label, unit, latest, med, z_val, cfg)
        if hard_alert is not None:
            alerts.append(hard_alert)
            continue

        # Baseline drift check against car's own history
        if z_val is not None and med is not None:
            drifted_high = z_val >= cfg.drift_z_threshold and direction in {"high", "both"}
            drifted_low = z_val <= -cfg.drift_z_threshold and direction in {"low", "both"}
            if drifted_high or drifted_low:
                dir_word = "higher" if z_val > 0 else "lower"
                sev = "critical" if abs(z_val) >= (cfg.drift_z_threshold + 1.5) else "warning"
                alerts.append(
                    HealthAlert(
                        metric=metric,
                        label=label,
                        severity=sev,
                        latest=round(latest, 2),
                        baseline_median=med,
                        robust_z=z_val,
                        message=(
                            f"{label} ({latest:.2f} {unit}) is significantly {dir_word} than "
                            f"your car's baseline ({med:.2f} {unit}, z={z_val:+.1f})."
                        ),
                    )
                )

    return summaries, alerts


def _check_hard_thresholds(
    metric: str,
    label: str,
    unit: str,
    latest: float,
    med: float | None,
    z_val: float | None,
    cfg: HealthConfig,
) -> HealthAlert | None:
    if metric == "crank_min_v" and latest < cfg.crank_dip_warn_v:
        return HealthAlert(
            metric=metric,
            label=label,
            severity="warning",
            latest=latest,
            baseline_median=med,
            robust_z=z_val,
            message=f"Cranking voltage dipped to {latest:.2f} V (< {cfg.crank_dip_warn_v:.1f} V): battery weakening.",
        )
    if metric == "charging_voltage_v" and not (cfg.charge_min_v <= latest <= cfg.charge_max_v):
        return HealthAlert(
            metric=metric,
            label=label,
            severity="critical" if latest < 13.0 or latest > 15.1 else "warning",
            latest=latest,
            baseline_median=med,
            robust_z=z_val,
            message=(
                f"Charging voltage {latest:.2f} V is outside normal range "
                f"({cfg.charge_min_v:.1f}-{cfg.charge_max_v:.1f} V): check alternator/belt."
            ),
        )
    if metric == "max_coolant_c" and latest >= cfg.overheat_coolant_c:
        return HealthAlert(
            metric=metric,
            label=label,
            severity="critical",
            latest=latest,
            baseline_median=med,
            robust_z=z_val,
            message=f"Coolant reached {latest:.1f} {unit} (>= {cfg.overheat_coolant_c:.1f} C): check cooling system!",
        )
    return None
