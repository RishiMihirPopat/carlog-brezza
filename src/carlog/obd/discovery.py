"""Phase 0 vehicle capability discovery ('carlog probe') -> capabilities.json."""

from __future__ import annotations

from dataclasses import asdict, dataclass
from datetime import UTC, datetime
import json
import logging
from pathlib import Path
import time
from typing import Any

from carlog.obd.dtc import read_all_dtcs, read_readiness
from carlog.obd.elm327 import ELM327, parse_isotp_payloads
from carlog.obd.pids import MODE01_BY_PID
from carlog.obd.transport import TransportError

logger = logging.getLogger(__name__)

# Candidate Suzuki / Magneti Marelli 1.3 DDiS Mode 22 PIDs to probe safely
CANDIDATE_MODE22_PIDS: tuple[dict[str, Any], ...] = (
    {
        "code": "221226",
        "name": "rail_pressure_m22_bar",
        "description": "Fuel rail pressure (Marelli/Suzuki Mode 22)",
        "unit": "bar",
        "bytes_len": 2,
        "scale": 0.1,
        "offset": 0.0,
        "tier": "medium",
    },
    {
        "code": "221143",
        "name": "fuel_rate_lph",
        "description": "Diesel fuel consumption rate (Mode 22)",
        "unit": "L/h",
        "bytes_len": 2,
        "scale": 0.05,
        "offset": 0.0,
        "tier": "fast",
    },
    {
        "code": "221942",
        "name": "inj_qty_mm3",
        "description": "Injected fuel quantity per stroke (Marelli candidate)",
        "unit": "mm3/str",
        "bytes_len": 2,
        "scale": 0.01,
        "offset": 0.0,
        "tier": "fast",
    },
)


@dataclass
class CapabilitiesReport:
    probed_at: str
    adapter_id: str
    protocol: str
    protocol_num: str
    battery_v: float | None
    vin: str | None
    mil_on: bool | None
    compression_ignition: bool | None
    supported_mode01_hex: list[str]
    supported_metrics: list[str]
    multi_pid_supported: bool
    single_pid_qps: float
    multi_pid_effective_vps: float
    custom_pids: list[dict[str, Any]]
    dtcs_found: list[dict[str, str]]

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def probe_vehicle(elm: ELM327, benchmark_iters: int = 12) -> CapabilitiesReport:
    """Run full Phase 0 capability discovery and throughput benchmark."""
    info = elm.initialize()
    battery_v = elm.read_voltage()
    # Run 0100 first so ATSP0 protocol auto-search ('SEARCHING...') locks onto CAN cleanly
    supported_pids = sorted(elm.discover_supported_mode01())
    # Re-read active protocol after 0100 locks onto the bus
    try:
        info.protocol = elm.raw_query("ATDP", timeout_s=2.0).strip() or info.protocol
        info.protocol_num = elm.raw_query("ATDPN", timeout_s=2.0).strip() or info.protocol_num
    except TransportError as exc:
        logger.debug("Protocol re-query after 0100 failed: %s", exc)
    readiness = read_readiness(elm)
    vin = elm.read_vin()

    supported_hex = [f"01{p:02X}" for p in supported_pids]
    supported_metrics = [
        MODE01_BY_PID[p].name for p in supported_pids if p in MODE01_BY_PID
    ]

    # Pick up to 4 supported fast PIDs (or fallback to 0x0C, 0x0D) to test multi-PID & speed
    test_candidates = [p for p in (0x0C, 0x0D, 0x04, 0x05, 0x0B) if p in supported_pids]
    if not test_candidates:
        test_candidates = [0x0C, 0x0D]

    # Benchmark single-PID queries/sec
    single_ok = 0
    t0 = time.perf_counter()
    for i in range(max(1, benchmark_iters)):
        pid = test_candidates[i % len(test_candidates)]
        try:
            res = elm.query_mode01_pids([pid])
            if res:
                single_ok += 1
        except TransportError as exc:
            logger.debug("Single-PID benchmark stopped early: %s", exc)
            break
    dt_single = max(1e-6, time.perf_counter() - t0)
    single_qps = round(single_ok / dt_single, 2)

    # Test and benchmark multi-PID CAN packing
    multi_supported = False
    multi_vps = 0.0
    if len(test_candidates) >= 2:
        multi_list = test_candidates[:4]
        try:
            first_multi = elm.query_mode01_pids(multi_list)
            if len(first_multi) >= 2:
                multi_supported = True
                values_rx = len(first_multi)
                iters = max(1, benchmark_iters // 2)
                t1 = time.perf_counter()
                for _ in range(iters):
                    got = elm.query_mode01_pids(multi_list)
                    values_rx += len(got)
                dt_multi = max(1e-6, time.perf_counter() - t1)
                # Exclude the pre-timer probe count from rate numerator
                multi_vps = round((values_rx - len(first_multi)) / dt_multi, 2)
        except TransportError as exc:
            logger.debug("Multi-PID probe unsupported or failed: %s", exc)
            multi_supported = False

    # Probe candidate Mode 22 PIDs targeting Engine ECU 7E0 (only on CAN protocols)
    responding_custom: list[dict[str, Any]] = []
    is_can = "CAN" in info.protocol.upper() or info.protocol_num.upper().endswith(("6", "7", "8", "9"))
    if is_can:
        try:
            elm.raw_query("ATSH7E0", timeout_s=1.5)
            for cand in CANDIDATE_MODE22_PIDS:
                code = cand["code"]
                pid_num = int(code[2:], 16)
                hi, lo = (pid_num >> 8) & 0xFF, pid_num & 0xFF
                try:
                    resp = elm.raw_query(code, timeout_s=1.5)
                except TransportError as exc:
                    logger.debug("Mode 22 candidate %s failed: %s", code, exc)
                    continue
                for payload in parse_isotp_payloads(resp):
                    if (
                        len(payload) >= 3 + int(cand["bytes_len"])
                        and payload[0] == 0x62
                        and payload[1] == hi
                        and payload[2] == lo
                    ):
                        responding_custom.append(dict(cand))
                        break
        except TransportError as exc:
            logger.debug("Mode 22 header setup failed: %s", exc)
        finally:
            try:
                elm.raw_query("ATSH7DF", timeout_s=1.5)
            except TransportError as exc:
                logger.debug("Restoring functional CAN header 7DF failed: %s", exc)

    dtcs = [
        {"code": d.code, "kind": d.kind, "description": d.description}
        for d in read_all_dtcs(elm)
    ]

    return CapabilitiesReport(
        probed_at=datetime.now(UTC).isoformat(),
        adapter_id=info.adapter_id,
        protocol=info.protocol,
        protocol_num=info.protocol_num,
        battery_v=battery_v,
        vin=vin,
        mil_on=readiness.mil_on if readiness else None,
        compression_ignition=readiness.compression_ignition if readiness else None,
        supported_mode01_hex=supported_hex,
        supported_metrics=supported_metrics,
        multi_pid_supported=multi_supported,
        single_pid_qps=single_qps,
        multi_pid_effective_vps=multi_vps,
        custom_pids=responding_custom,
        dtcs_found=dtcs,
    )


def save_capabilities(report: CapabilitiesReport, path: str | Path) -> Path:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(json.dumps(report.to_dict(), indent=2), encoding="utf-8")
    return target


def load_capabilities(path: str | Path) -> dict[str, Any] | None:
    target = Path(path)
    if not target.is_file():
        return None
    return json.loads(target.read_text(encoding="utf-8"))
