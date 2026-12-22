"""Configuration loader and typed settings for CarLog."""

from __future__ import annotations

from dataclasses import dataclass, field
import os
from pathlib import Path
import tomllib
from typing import Any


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


def _populate_dataclass(cls: type, raw: dict[str, Any] | None) -> Any:
    if not raw:
        return cls()
    valid_keys = {f.name for f in cls.__dataclass_fields__.values()}  # type: ignore[attr-defined]
    filtered = {k: v for k, v in raw.items() if k in valid_keys}
    return cls(**filtered)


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
            return AppConfig(
                vehicle=_populate_dataclass(VehicleConfig, data.get("vehicle")),
                adapter=_populate_dataclass(AdapterConfig, data.get("adapter")),
                storage=_populate_dataclass(StorageConfig, data.get("storage")),
                trip=_populate_dataclass(TripConfig, data.get("trip")),
                behaviour=_populate_dataclass(BehaviourConfig, data.get("behaviour")),
                fuel=_populate_dataclass(FuelConfig, data.get("fuel")),
                health=_populate_dataclass(HealthConfig, data.get("health")),
            )

    return AppConfig()
