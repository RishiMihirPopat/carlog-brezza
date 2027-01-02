"""Configuration loader and typed settings for CarLog."""

from __future__ import annotations

from dataclasses import dataclass, field, fields
import logging
import os
from pathlib import Path
import tomllib
from typing import Any, TypeVar

logger = logging.getLogger(__name__)
_T = TypeVar("_T")


@dataclass
class VehicleConfig:
    name: str = "Brezza"
    fuel: str = "diesel"
    transmission: str = "manual"
    engine_cc: int = 1248
    tank_litres: float = 48.0


@dataclass
class AdapterConfig:
    port: str = "COM5"
    baudrate: int = 38400
    timeout_s: float = 2.0
    protocol: str = "0"
    multi_pid: bool = True


@dataclass
class StorageConfig:
    db_path: str = "data/carlog.db"
    raw_log_dir: str = "data/raw"
    save_raw_jsonl: bool = True
    commit_interval_s: float = 2.0
    capabilities_path: str = "config/capabilities.json"


@dataclass
class TripConfig:
    end_grace_s: float = 90.0
    continuation_window_s: float = 3600.0


@dataclass
class BehaviourConfig:
    harsh_accel_ms2: float = 2.5
    harsh_brake_ms2: float = 3.5
    over_rev_rpm: float = 4000.0
    lug_rpm: float = 1400.0
    lug_load_pct: float = 70.0
    cold_coolant_c: float = 60.0
    cold_rpm: float = 2500.0
    cold_load_pct: float = 70.0
    long_idle_s: float = 120.0
    turbo_hot_window_s: float = 60.0
    turbo_hot_load_pct: float = 70.0


@dataclass
class FuelConfig:
    price_per_litre: float = 104.0
    currency: str = "INR"
    c_load_seed: float = 0.0044
    c_idle_seed: float = 0.6
    fillup_jump_pct: float = 10.0


@dataclass
class HealthConfig:
    crank_dip_warn_v: float = 9.6
    charge_min_v: float = 13.8
    charge_max_v: float = 14.7
    overheat_coolant_c: float = 102.0
    warmup_target_c: float = 80.0
    drift_z_threshold: float = 2.5
    baseline_window: int = 30


@dataclass
class AppConfig:
    vehicle: VehicleConfig = field(default_factory=VehicleConfig)
    adapter: AdapterConfig = field(default_factory=AdapterConfig)
    storage: StorageConfig = field(default_factory=StorageConfig)
    trip: TripConfig = field(default_factory=TripConfig)
    behaviour: BehaviourConfig = field(default_factory=BehaviourConfig)
    fuel: FuelConfig = field(default_factory=FuelConfig)
    health: HealthConfig = field(default_factory=HealthConfig)


def _populate_dataclass(cls: type[_T], raw: dict[str, Any] | None, section: str) -> _T:
    if not raw:
        return cls()
    if not isinstance(raw, dict):
        raise ValueError(f"Config section [{section}] must be a TOML table")
    valid_keys = {f.name for f in fields(cls)}  # type: ignore[arg-type]
    unknown = sorted(set(raw.keys()) - valid_keys)
    if unknown:
        logger.warning("Ignoring unknown config key(s) in [%s]: %s", section, ", ".join(unknown))
    filtered = {k: v for k, v in raw.items() if k in valid_keys}
    return cls(**filtered)


def validate_config(cfg: AppConfig) -> AppConfig:
    """Validate critical numeric invariants on AppConfig so bad TOML fails fast."""
    if cfg.vehicle.engine_cc <= 0:
        raise ValueError("vehicle.engine_cc must be > 0")
    if cfg.vehicle.tank_litres <= 0:
        raise ValueError("vehicle.tank_litres must be > 0")
    if cfg.adapter.baudrate <= 0:
        raise ValueError("adapter.baudrate must be > 0")
    if cfg.adapter.timeout_s <= 0:
        raise ValueError("adapter.timeout_s must be > 0")
    if cfg.storage.commit_interval_s <= 0:
        raise ValueError("storage.commit_interval_s must be > 0")
    if cfg.trip.end_grace_s < 0:
        raise ValueError("trip.end_grace_s must be >= 0")
    if cfg.trip.continuation_window_s < 0:
        raise ValueError("trip.continuation_window_s must be >= 0")
    if cfg.fuel.price_per_litre <= 0:
        raise ValueError("fuel.price_per_litre must be > 0")
    if cfg.fuel.c_load_seed <= 0 or cfg.fuel.c_idle_seed < 0:
        raise ValueError("fuel seed constants must be non-negative (c_load_seed > 0)")
    if cfg.health.baseline_window < 1:
        raise ValueError("health.baseline_window must be >= 1")
    if cfg.health.charge_min_v >= cfg.health.charge_max_v:
        raise ValueError("health.charge_min_v must be less than health.charge_max_v")
    if cfg.health.drift_z_threshold <= 0:
        raise ValueError("health.drift_z_threshold must be > 0")
    return cfg


def load_config(path: str | Path | None = None) -> AppConfig:
    """Load AppConfig from a TOML file, falling back to defaults if absent."""
    candidates: list[Path] = []
    if path is not None:
        candidates.append(Path(path))
    elif env_path := os.environ.get("CARLOG_CONFIG"):
        candidates.append(Path(env_path))
    else:
        candidates.extend([
            Path("config/carlog.toml"),
            Path("config/carlog.example.toml"),
        ])

    for candidate in candidates:
        if candidate.is_file():
            with candidate.open("rb") as f:
                data = tomllib.load(f)
            known_sections = {"vehicle", "adapter", "storage", "trip", "behaviour", "fuel", "health"}
            extra_sections = sorted(set(data.keys()) - known_sections)
            if extra_sections:
                logger.warning(
                    "Ignoring unknown config section(s) in %s: %s",
                    candidate,
                    ", ".join(extra_sections),
                )
            cfg = AppConfig(
                vehicle=_populate_dataclass(VehicleConfig, data.get("vehicle"), "vehicle"),
                adapter=_populate_dataclass(AdapterConfig, data.get("adapter"), "adapter"),
                storage=_populate_dataclass(StorageConfig, data.get("storage"), "storage"),
                trip=_populate_dataclass(TripConfig, data.get("trip"), "trip"),
                behaviour=_populate_dataclass(BehaviourConfig, data.get("behaviour"), "behaviour"),
                fuel=_populate_dataclass(FuelConfig, data.get("fuel"), "fuel"),
                health=_populate_dataclass(HealthConfig, data.get("health"), "health"),
            )
            return validate_config(cfg)

    return AppConfig()
