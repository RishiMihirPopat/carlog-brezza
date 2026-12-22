"""Unit tests for ELM327 framing, multi-PID CAN unpacking, DTCs, readiness, and TieredPoller."""

from __future__ import annotations

import pytest

from carlog.obd.discovery import probe_vehicle
from carlog.obd.dtc import decode_dtc_pair, parse_dtc_payload, parse_readiness_0101
from carlog.obd.elm327 import ELM327, decode_mode01_payload, parse_isotp_payloads
from carlog.obd.poller import TieredPoller
from carlog.obd.transport import Transport


class FakeELMTransport(Transport):
    """Scriptable fake ELM327 transport for deterministic unit testing."""

    def __init__(self, handlers: dict[str, str]) -> None:
        self.handlers = {k.upper(): v for k, v in handlers.items()}
        self.history: list[str] = []
        self._open = False
        self.clock = 1000.0

    def open(self) -> None:
        self._open = True

    def close(self) -> None:
        self._open = False

    @property
    def is_open(self) -> bool:
        return self._open

    def now(self) -> float:
        return self.clock

    def send_command(self, cmd: str, timeout_s: float | None = None) -> str:
        key = cmd.strip().upper().replace(" ", "")
        self.history.append(key)
        return self.handlers.get(key, "NO DATA")


def test_parse_isotp_single_multi_and_errors() -> None:
    # SEARCHING... banner followed by spaces-off hex
    assert parse_isotp_payloads("SEARCHING...\n410C1AF8") == [bytes.fromhex("410C1AF8")]

    # Spaces-on with CAN header 7E8 + single-frame PCI length 04
    assert parse_isotp_payloads("7E8 04 41 0C 1A F8") == [bytes.fromhex("410C1AF8")]

    # Error strings yield empty list
    assert parse_isotp_payloads("NO DATA") == []
    assert parse_isotp_payloads("CAN ERROR") == []

    # Multi-frame ISO-TP VIN response
    vin_raw = (
        "014\n"
        "0: 49 02 01 4D 41 33\n"
        "1: 45 57 4B 44 31 53 30\n"
        "2: 30 31 32 33 34 35 36"
    )
    payloads = parse_isotp_payloads(vin_raw)
    assert len(payloads) == 1
    assert len(payloads[0]) == 0x14
    assert b"MA3EWKD1S00123456" in payloads[0]


def test_multi_pid_mode01_unpacking() -> None:
    # Combined CAN response for RPM (0C=2000 -> 0x1F40), Speed (0D=60 -> 0x3C),
    # Load (04=50.2% -> 0x80), MAP (0B=140 -> 0x8C)
    payload = bytes.fromhex("41 0C 1F 40 0D 3C 04 80 0B 8C")
    decoded = decode_mode01_payload(payload, requested_pids=[0x0C, 0x0D, 0x04, 0x0B])
    assert decoded["rpm"] == 2000.0
    assert decoded["speed_kmh"] == 60.0
    assert decoded["engine_load_pct"] == pytest.approx(50.2, abs=0.05)
    assert decoded["map_kpa"] == 140.0


def test_dtc_and_diesel_readiness_decoding() -> None:
    assert decode_dtc_pair(0x04, 0x01) == "P0401"
    assert decode_dtc_pair(0x02, 0x99) == "P0299"
    assert decode_dtc_pair(0xC1, 0x00) == "U0100"
    assert decode_dtc_pair(0x00, 0x00) is None

    # CAN odd-length body (43 <count=02> 04 01 02 99)
    can_dtcs = parse_dtc_payload(bytes.fromhex("43 02 04 01 02 99"), 0x43)
    assert can_dtcs == ["P0401", "P0299"]

    # Legacy even-length body without count byte + 0000 padding
    legacy_dtcs = parse_dtc_payload(bytes.fromhex("43 04 01 00 00 00 00"), 0x43)
    assert legacy_dtcs == ["P0401"]

    # Diesel readiness (0101): MIL ON + 1 DTC (0x81), compression ignition bit B3=1 + Misfire/Fuel/Comp (0x0F),
    # Boost (bit 3) + EGR (bit 7) available (0x88), EGR incomplete (0x80)
    rep = parse_readiness_0101(bytes.fromhex("81 0F 88 80"))
    assert rep is not None
    assert rep.mil_on is True
    assert rep.dtc_count == 1
    assert rep.compression_ignition is True
    by_name = {m.name: m for m in rep.monitors}
    assert by_name["Boost Pressure"].available is True
    assert by_name["Boost Pressure"].complete is True
    assert by_name["EGR / VVT System"].available is True
    assert by_name["EGR / VVT System"].complete is False


def test_tiered_poller_multi_pid_and_fallback() -> None:
    # Support 04 (load), 05 (coolant - slow), 0C (rpm), 0D (speed), 0F (iat - medium)
    tr = FakeELMTransport(
        {
            "01040C0D": "41 04 80 0C 1F 40 0D 3C",
            "010F": "41 0F 46",  # 70 - 40 = 30 C
            "0105": "41 05 7D",  # 125 - 40 = 85 C
            "ATRV": "14.2V",
        }
    )
    tr.open()
    elm = ELM327(tr)
    poller = TieredPoller(elm, supported_mode01={0x04, 0x05, 0x0C, 0x0D, 0x0F}, multi_pid=True)

    c1 = {s.pid: s.value for s in poller.poll_cycle()}
    assert c1["rpm"] == 2000.0
    assert c1["speed_kmh"] == 60.0
    assert c1["iat_c"] == 30.0
    # One slow PID ran on cycle 1
    assert ("coolant_c" in c1) or ("battery_v" in c1)

    # Advance 0.25 s: medium (2 s) should NOT re-poll yet, fast SHOULD re-poll
    tr.clock += 0.25
    tr.history.clear()
    c2 = {s.pid: s.value for s in poller.poll_cycle()}
    assert c2["rpm"] == 2000.0
    assert "010F" not in tr.history


def test_probe_vehicle_discovery() -> None:
    # Bitmap 0x18180000 -> bits for 04, 05, 0C, 0D
    tr = FakeELMTransport(
        {
            "ATZ": "ELM327 v1.5",
            "ATE0": "OK",
            "ATL0": "OK",
            "ATS0": "OK",
            "ATH0": "OK",
            "ATSP0": "OK",
            "ATDP": "ISO 15765-4 (CAN 11/500)",
            "ATDPN": "A6",
            "ATRV": "12.6V",
            "0902": "014\n0: 49 02 01 4D 41 33\n1: 45 57 4B 44 31 53 30\n2: 30 31 32 33 34 35 36",
            "0101": "41 01 00 0F 88 00",
            "0100": "41 00 18 18 00 00",
            "010C": "41 0C 0B B8",
            "010D": "41 0D 00",
            "0104": "41 04 33",
            "0105": "41 05 50",
            "010C0D0405": "41 0C 0B B8 0D 00 04 33 05 50",
            "ATSH7E0": "OK",
            "221226": "62 12 26 0B B8",
            "ATSH7DF": "OK",
            "03": "43 00",
        }
    )
    elm = ELM327(tr)
    rep = probe_vehicle(elm, benchmark_iters=4)
    assert rep.vin == "MA3EWKD1S00123456"
    assert rep.multi_pid_supported is True
    assert "010C" in rep.supported_mode01_hex
    assert len(rep.custom_pids) == 1
    assert rep.custom_pids[0]["code"] == "221226"
