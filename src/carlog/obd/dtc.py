"""Diagnostic Trouble Codes (Modes 03/07/0A/04), Freeze Frame (Mode 02), and Readiness (0101)."""

from __future__ import annotations

import csv
from dataclasses import dataclass
from functools import lru_cache
import logging
from pathlib import Path

from carlog.obd.elm327 import ELM327, parse_isotp_payloads
from carlog.obd.pids import MODE01_BY_PID
from carlog.obd.transport import TransportError

logger = logging.getLogger(__name__)

_PREFIX_MAP = {
    0: "P",  # Powertrain
    1: "C",  # Chassis
    2: "B",  # Body
    3: "U",  # Network
}


@dataclass(frozen=True)
class DTCEntry:
    code: str
    kind: str  # stored | pending | permanent
    description: str


@dataclass(frozen=True)
class MonitorStatus:
    name: str
    available: bool
    complete: bool


@dataclass(frozen=True)
class ReadinessReport:
    mil_on: bool
    dtc_count: int
    compression_ignition: bool
    monitors: list[MonitorStatus]


def decode_dtc_pair(b1: int, b2: int) -> str | None:
    """Decode two SAE J2012 bytes into a 5-char DTC string (e.g. 0x04, 0x01 -> 'P0401')."""
    if b1 == 0 and b2 == 0:
        return None
    prefix = _PREFIX_MAP[(b1 >> 6) & 0x03]
    d1 = (b1 >> 4) & 0x03
    d2 = b1 & 0x0F
    return f"{prefix}{d1}{d2:X}{b2:02X}"


def parse_dtc_payload(payload: bytes, expected_service: int) -> list[str]:
    """Parse a Mode 03/07/0A response payload (service byte 0x43, 0x47, or 0x4A).

    Handles both ISO 15765-4 CAN format (43 <count> <DTC1_hi> <DTC1_lo> ...)
    and legacy KWP/ISO9141 format without a count byte (43 <DTC1_hi> <DTC1_lo> ...).
    """
    if len(payload) < 2 or payload[0] != expected_service:
        return []
    body = payload[1:]
    if len(body) == 1 and body[0] == 0:
        return []
    # In CAN (ISO 15765-4), body is 1 count byte + 2*N DTC bytes -> odd length!
    if len(body) % 2 == 1:
        body = body[1:]
    codes: list[str] = []
    for idx in range(0, len(body) - 1, 2):
        code = decode_dtc_pair(body[idx], body[idx + 1])
        if code and code not in codes:
            codes.append(code)
    return codes


@lru_cache(maxsize=1)
def load_dtc_descriptions() -> dict[str, str]:
    """Load generic and diesel DTC descriptions from data/dtc_codes.csv."""
    csv_path = Path(__file__).resolve().parent.parent / "data" / "dtc_codes.csv"
    table: dict[str, str] = {}
    if not csv_path.is_file():
        return table
    with csv_path.open("r", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        for row in reader:
            code = (row.get("code") or "").strip().upper()
            desc = (row.get("description") or "").strip()
            if code:
                table[code] = desc
    return table


def describe_dtc(code: str) -> str:
    return load_dtc_descriptions().get(code.upper(), "Manufacturer or unlisted diagnostic code")


def parse_readiness_0101(data_4bytes: bytes) -> ReadinessReport | None:
    """Decode Mode 01 PID 01 (4 bytes A, B, C, D) MIL & readiness monitors.

    Correctly decodes Compression Ignition (diesel, B3=1) vs Spark Ignition (B3=0) monitors.
    """
    if len(data_4bytes) < 4:
        return None
    a, b, c, d = data_4bytes[0], data_4bytes[1], data_4bytes[2], data_4bytes[3]
    mil_on = bool(a & 0x80)
    dtc_count = a & 0x7F
    is_diesel = bool(b & 0x08)

    monitors: list[MonitorStatus] = []
    # Common continuous monitors in byte B (bits 0..2 availability, bits 4..6 incompleteness)
    common_defs = (
        ("Misfire", 0, 4),
        ("Fuel System", 1, 5),
        ("Components", 2, 6),
    )
    for name, avail_bit, inc_bit in common_defs:
        avail = bool(b & (1 << avail_bit))
        incomplete = bool(b & (1 << inc_bit))
        monitors.append(MonitorStatus(name=name, available=avail, complete=avail and not incomplete))

    # Non-continuous monitors: byte C = availability, byte D = incomplete
    cycle_defs: tuple[tuple[str, int], ...]
    if is_diesel:
        cycle_defs = (
            ("NMHC Catalyst", 0),
            ("NOx / SCR Monitor", 1),
            ("Boost Pressure", 3),
            ("Exhaust Gas Sensor", 5),
            ("PM Filter", 6),
            ("EGR / VVT System", 7),
        )
    else:
        cycle_defs = (
            ("Catalyst", 0),
            ("Heated Catalyst", 1),
            ("Evaporative System", 2),
            ("Secondary Air System", 3),
            ("O2 Sensor", 5),
            ("O2 Sensor Heater", 6),
            ("EGR / VVT System", 7),
        )

    for name, bit in cycle_defs:
        avail = bool(c & (1 << bit))
        incomplete = bool(d & (1 << bit))
        monitors.append(MonitorStatus(name=name, available=avail, complete=avail and not incomplete))

    return ReadinessReport(
        mil_on=mil_on,
        dtc_count=dtc_count,
        compression_ignition=is_diesel,
        monitors=monitors,
    )


def read_all_dtcs(elm: ELM327) -> list[DTCEntry]:
    """Query Mode 03 (stored), Mode 07 (pending), and Mode 0A (permanent) DTCs."""
    modes = (
        ("03", 0x43, "stored"),
        ("07", 0x47, "pending"),
        ("0A", 0x4A, "permanent"),
    )
    entries: list[DTCEntry] = []
    for cmd, resp_sid, kind in modes:
        try:
            resp = elm.raw_query(cmd, timeout_s=3.0)
        except TransportError as exc:
            logger.debug("DTC mode %s (%s) query failed: %s", cmd, kind, exc)
            continue
        seen: set[str] = set()
        for payload in parse_isotp_payloads(resp):
            for code in parse_dtc_payload(payload, resp_sid):
                if code not in seen:
                    seen.add(code)
                    entries.append(DTCEntry(code=code, kind=kind, description=describe_dtc(code)))
    return entries


def read_readiness(elm: ELM327) -> ReadinessReport | None:
    """Query Mode 01 PID 01 readiness monitors."""
    try:
        resp = elm.raw_query("0101", timeout_s=2.5)
    except TransportError as exc:
        logger.debug("Readiness query (0101) failed: %s", exc)
        return None
    for payload in parse_isotp_payloads(resp):
        if len(payload) >= 6 and payload[0] == 0x41 and payload[1] == 0x01:
            return parse_readiness_0101(payload[2:6])
    return None


def read_freeze_frame(elm: ELM327, frame_no: int = 0) -> dict[str, float | str]:
    """Read Mode 02 freeze-frame snapshot for key engine metrics."""
    snapshot: dict[str, float | str] = {}
    try:
        dtc_resp = elm.raw_query(f"0202{frame_no:02X}", timeout_s=2.0)
        for payload in parse_isotp_payloads(dtc_resp):
            if len(payload) >= 5 and payload[0] == 0x42 and payload[1] == 0x02:
                code = decode_dtc_pair(payload[3], payload[4])
                if code:
                    snapshot["trigger_dtc"] = code
    except TransportError as exc:
        logger.debug("Freeze-frame trigger DTC query failed: %s", exc)
        return snapshot

    for pid in (0x0C, 0x0D, 0x04, 0x05, 0x0B):
        spec = MODE01_BY_PID.get(pid)
        if spec is None:
            continue
        try:
            resp = elm.raw_query(f"02{pid:02X}{frame_no:02X}", timeout_s=1.5)
        except TransportError as exc:
            logger.debug("Freeze-frame PID 02%02X query failed: %s", pid, exc)
            continue
        for payload in parse_isotp_payloads(resp):
            if (
                len(payload) >= 3 + spec.bytes_len
                and payload[0] == 0x42
                and payload[1] == pid
            ):
                snapshot[spec.name] = spec.decoder(payload[3 : 3 + spec.bytes_len])
                break
    return snapshot


def clear_dtcs(elm: ELM327) -> bool:
    """Send Mode 04 to clear stored DTCs and freeze frame. Returns True if acknowledged."""
    resp = elm.raw_query("04", timeout_s=3.0)
    for payload in parse_isotp_payloads(resp):
        if payload and payload[0] == 0x44:
            return True
    return "OK" in resp.upper()
