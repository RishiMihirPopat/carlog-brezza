"""OBD-II PID registry, decode formulas, tiers, and supported-PID bitmap parsing."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass
from enum import StrEnum
import re


class PollTier(StrEnum):
    FAST = "fast"
    MEDIUM = "medium"
    SLOW = "slow"
    PER_TRIP = "per_trip"


@dataclass(frozen=True)
class PIDSpec:
    code: str
    mode: int | None
    pid: int | None
    name: str
    description: str
    unit: str
    bytes_len: int
    tier: PollTier
    decoder: Callable[[bytes], float]


def _u8(b: bytes) -> int:
    return b[0]


def _u16(b: bytes) -> int:
    return (b[0] << 8) | b[1]


def _u32(b: bytes) -> int:
    return (b[0] << 24) | (b[1] << 16) | (b[2] << 8) | b[3]


STANDARD_PIDS: tuple[PIDSpec, ...] = (
    PIDSpec(
        code="0104",
        mode=1,
        pid=0x04,
        name="engine_load_pct",
        description="Calculated engine load",
        unit="%",
        bytes_len=1,
        tier=PollTier.FAST,
        decoder=lambda b: round(_u8(b) * 100.0 / 255.0, 2),
    ),
    PIDSpec(
        code="0105",
        mode=1,
        pid=0x05,
        name="coolant_c",
        description="Engine coolant temperature",
        unit="C",
        bytes_len=1,
        tier=PollTier.SLOW,
        decoder=lambda b: float(_u8(b) - 40),
    ),
    PIDSpec(
        code="010B",
        mode=1,
        pid=0x0B,
        name="map_kpa",
        description="Intake manifold absolute pressure",
        unit="kPa",
        bytes_len=1,
        tier=PollTier.FAST,
        decoder=lambda b: float(_u8(b)),
    ),
    PIDSpec(
        code="010C",
        mode=1,
        pid=0x0C,
        name="rpm",
        description="Engine speed",
        unit="rpm",
        bytes_len=2,
        tier=PollTier.FAST,
        decoder=lambda b: round(_u16(b) / 4.0, 2),
    ),
    PIDSpec(
        code="010D",
        mode=1,
        pid=0x0D,
        name="speed_kmh",
        description="Vehicle speed",
        unit="km/h",
        bytes_len=1,
        tier=PollTier.FAST,
        decoder=lambda b: float(_u8(b)),
    ),
    PIDSpec(
        code="010F",
        mode=1,
        pid=0x0F,
        name="iat_c",
        description="Intake air temperature",
        unit="C",
        bytes_len=1,
        tier=PollTier.MEDIUM,
        decoder=lambda b: float(_u8(b) - 40),
    ),
    PIDSpec(
        code="0110",
        mode=1,
        pid=0x10,
        name="maf_gps",
        description="Mass air flow rate",
        unit="g/s",
        bytes_len=2,
        tier=PollTier.FAST,
        decoder=lambda b: round(_u16(b) / 100.0, 2),
    ),
    PIDSpec(
        code="0111",
        mode=1,
        pid=0x11,
        name="throttle_pct",
        description="Throttle position",
        unit="%",
        bytes_len=1,
        tier=PollTier.MEDIUM,
        decoder=lambda b: round(_u8(b) * 100.0 / 255.0, 2),
    ),
    PIDSpec(
        code="011F",
        mode=1,
        pid=0x1F,
        name="run_time_s",
        description="Run time since engine start",
        unit="s",
        bytes_len=2,
        tier=PollTier.SLOW,
        decoder=lambda b: float(_u16(b)),
    ),
    PIDSpec(
        code="0121",
        mode=1,
        pid=0x21,
        name="mil_distance_km",
        description="Distance traveled with MIL on",
        unit="km",
        bytes_len=2,
        tier=PollTier.PER_TRIP,
        decoder=lambda b: float(_u16(b)),
    ),
    PIDSpec(
        code="0122",
        mode=1,
        pid=0x22,
        name="rail_pressure_rel_kpa",
        description="Fuel rail pressure (relative to manifold vacuum)",
        unit="kPa",
        bytes_len=2,
        tier=PollTier.MEDIUM,
        decoder=lambda b: round(_u16(b) * 0.079, 2),
    ),
    PIDSpec(
        code="0123",
        mode=1,
        pid=0x23,
        name="rail_pressure_kpa",
        description="Fuel rail gauge pressure (diesel)",
        unit="kPa",
        bytes_len=2,
        tier=PollTier.MEDIUM,
        decoder=lambda b: float(_u16(b) * 10),
    ),
    PIDSpec(
        code="012C",
        mode=1,
        pid=0x2C,
        name="egr_cmd_pct",
        description="Commanded EGR",
        unit="%",
        bytes_len=1,
        tier=PollTier.MEDIUM,
        decoder=lambda b: round(_u8(b) * 100.0 / 255.0, 2),
    ),
    PIDSpec(
        code="012D",
        mode=1,
        pid=0x2D,
        name="egr_err_pct",
        description="EGR error",
        unit="%",
        bytes_len=1,
        tier=PollTier.MEDIUM,
        decoder=lambda b: round((_u8(b) - 128) * 100.0 / 128.0, 2),
    ),
    PIDSpec(
        code="012F",
        mode=1,
        pid=0x2F,
        name="fuel_level_pct",
        description="Fuel tank level input",
        unit="%",
        bytes_len=1,
        tier=PollTier.SLOW,
        decoder=lambda b: round(_u8(b) * 100.0 / 255.0, 2),
    ),
    PIDSpec(
        code="0131",
        mode=1,
        pid=0x31,
        name="ecu_distance_km",
        description="Distance traveled since codes cleared",
        unit="km",
        bytes_len=2,
        tier=PollTier.PER_TRIP,
        decoder=lambda b: float(_u16(b)),
    ),
    PIDSpec(
        code="0133",
        mode=1,
        pid=0x33,
        name="baro_kpa",
        description="Absolute barometric pressure",
        unit="kPa",
        bytes_len=1,
        tier=PollTier.SLOW,
        decoder=lambda b: float(_u8(b)),
    ),
    PIDSpec(
        code="0142",
        mode=1,
        pid=0x42,
        name="ecu_voltage_v",
        description="Control module voltage",
        unit="V",
        bytes_len=2,
        tier=PollTier.SLOW,
        decoder=lambda b: round(_u16(b) / 1000.0, 3),
    ),
    PIDSpec(
        code="0146",
        mode=1,
        pid=0x46,
        name="ambient_c",
        description="Ambient air temperature",
        unit="C",
        bytes_len=1,
        tier=PollTier.SLOW,
        decoder=lambda b: float(_u8(b) - 40),
    ),
    PIDSpec(
        code="0149",
        mode=1,
        pid=0x49,
        name="pedal_pct",
        description="Accelerator pedal position D",
        unit="%",
        bytes_len=1,
        tier=PollTier.FAST,
        decoder=lambda b: round(_u8(b) * 100.0 / 255.0, 2),
    ),
    PIDSpec(
        code="0159",
        mode=1,
        pid=0x59,
        name="rail_abs_pressure_kpa",
        description="Fuel rail absolute pressure",
        unit="kPa",
        bytes_len=2,
        tier=PollTier.MEDIUM,
        decoder=lambda b: float(_u16(b) * 10),
    ),
    PIDSpec(
        code="015C",
        mode=1,
        pid=0x5C,
        name="oil_temp_c",
        description="Engine oil temperature",
        unit="C",
        bytes_len=1,
        tier=PollTier.SLOW,
        decoder=lambda b: float(_u8(b) - 40),
    ),
    PIDSpec(
        code="015E",
        mode=1,
        pid=0x5E,
        name="fuel_rate_lph",
        description="Engine fuel rate",
        unit="L/h",
        bytes_len=2,
        tier=PollTier.FAST,
        decoder=lambda b: round(_u16(b) * 0.05, 3),
    ),
    PIDSpec(
        code="01A6",
        mode=1,
        pid=0xA6,
        name="odometer_km",
        description="Odometer",
        unit="km",
        bytes_len=4,
        tier=PollTier.PER_TRIP,
        decoder=lambda b: round(_u32(b) / 10.0, 1),
    ),
    PIDSpec(
        code="ATRV",
        mode=None,
        pid=None,
        name="battery_v",
        description="Adapter supply voltage (ATRV)",
        unit="V",
        bytes_len=0,
        tier=PollTier.SLOW,
        decoder=lambda _b: 0.0,
    ),
)

PID_BY_CODE: dict[str, PIDSpec] = {spec.code: spec for spec in STANDARD_PIDS}
MODE01_BY_PID: dict[int, PIDSpec] = {
    spec.pid: spec for spec in STANDARD_PIDS if spec.mode == 1 and spec.pid is not None
}
PID_BY_NAME: dict[str, PIDSpec] = {spec.name: spec for spec in STANDARD_PIDS}

_VOLTAGE_RE = re.compile(r"([0-9]+(?:\.[0-9]+)?)\s*[vV]?")


def parse_atrv_voltage(text: str) -> float | None:
    """Parse voltage response from ATRV (e.g. '12.6V' -> 12.6)."""
    if not text:
        return None
    for line in text.splitlines():
        upper = line.strip().upper()
        if not upper or upper in {"?", "NO DATA", "STOPPED", "ERROR"}:
            continue
        match = _VOLTAGE_RE.fullmatch(upper)
        if match:
            val = float(match.group(1))
            if 3.0 <= val <= 30.0:
                return round(val, 2)
    return None


def parse_supported_bitmap(base_pid: int, data_4bytes: bytes) -> set[int]:
    """Decode a 4-byte SAE J1979 supported-PID bitmap into supported PID numbers.

    For base_pid=0x00, bit 31 (MSB of byte 0) indicates PID 0x01 and bit 0 indicates PID 0x20.
    """
    if len(data_4bytes) < 4:
        return set()
    mask = _u32(data_4bytes[:4])
    supported: set[int] = set()
    for bit_offset in range(32):
        if mask & (1 << (31 - bit_offset)):
            supported.add(base_pid + bit_offset + 1)
    return supported
