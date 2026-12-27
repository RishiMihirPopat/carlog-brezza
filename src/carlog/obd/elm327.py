"""ELM327 initialization, ISO-TP frame reassembly, and Mode 01/09/22 queries."""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
import logging
import re

from carlog.obd.pids import (
    MODE01_BY_PID,
    PID_BY_CODE,
    PIDSpec,
    parse_atrv_voltage,
    parse_supported_bitmap,
)
from carlog.obd.transport import Transport, TransportError

logger = logging.getLogger(__name__)

ERROR_TOKENS: tuple[str, ...] = (
    "NO DATA",
    "STOPPED",
    "UNABLE TO CONNECT",
    "CAN ERROR",
    "BUS INIT: ...ERROR",
    "BUS INIT: ERROR",
    "BUS ERROR",
    "DATA ERROR",
    "BUFFER FULL",
    "FB ERROR",
    "ACT ALERT",
    "?",
)

_HEX_CLEAN_RE = re.compile(r"^[0-9A-F]+$")
_ISOTP_SEQ_RE = re.compile(r"^([0-9A-F]):\s*([0-9A-F ]+)$")


class ELMError(Exception):
    """Raised when ELM327 initialization fails."""


@dataclass
class InitInfo:
    adapter_id: str
    protocol: str
    protocol_num: str


def parse_isotp_payloads(raw_response: str) -> list[bytes]:
    """Extract one or more reassembled ECU response byte payloads from an ELM327 response.

    Handles:
    - 'SEARCHING...' banner lines before valid hex data
    - Spaces On ('41 0C 1A F8') and Spaces Off ('410C1AF8')
    - Optional CAN headers when ATH1 is active ('7E8 04 41 0C 1A F8' or '7E804410C1AF8')
    - ISO-TP multi-frame lines ('014\\n0: 49 02 01 ...\\n1: ...\\n2: ...') with sequence validation
    - Multiple single-frame responses from different ECUs (returns one bytes entry per frame)
    """
    if not raw_response:
        return []

    raw_lines = [ln.strip().upper() for ln in raw_response.splitlines() if ln.strip()]
    filtered: list[str] = []
    for ln in raw_lines:
        if ln.startswith("SEARCHING"):
            continue
        if any(ln == tok or ln.startswith(tok) for tok in ERROR_TOKENS):
            continue
        filtered.append(ln)

    if not filtered:
        return []

    expected_len: int | None = None
    seq_chunks: list[tuple[int, bytes]] = []
    single_frames: list[bytes] = []

    for ln in filtered:
        seq_match = _ISOTP_SEQ_RE.match(ln)
        if seq_match:
            seq_idx = int(seq_match.group(1), 16)
            hex_part = seq_match.group(2).replace(" ", "")
            if len(hex_part) % 2 == 0 and _HEX_CLEAN_RE.match(hex_part):
                seq_chunks.append((seq_idx, bytes.fromhex(hex_part)))
            continue

        compact = ln.replace(" ", "")
        if len(compact) == 3 and _HEX_CLEAN_RE.match(compact):
            # 3-hex-digit ISO-TP byte length header (e.g. '014' = 20 bytes)
            expected_len = int(compact, 16)
            continue

        if not _HEX_CLEAN_RE.match(compact):
            continue

        # Strip optional 11-bit CAN header (7E8..7EF) + PCI length byte if present
        if len(compact) >= 7 and compact[:3] in {
            "7E8", "7E9", "7EA", "7EB", "7EC", "7ED", "7EE", "7EF"
        }:
            rest = compact[3:]
            if len(rest) % 2 == 0:
                raw_b = bytes.fromhex(rest)
                if raw_b:
                    pci_type = raw_b[0] >> 4
                    if pci_type == 0:
                        sf_len = raw_b[0] & 0x0F
                        single_frames.append(raw_b[1 : 1 + sf_len])
                        continue
                    if pci_type == 1 and len(raw_b) >= 2:
                        expected_len = ((raw_b[0] & 0x0F) << 8) | raw_b[1]
                        seq_chunks.append((0, raw_b[2:]))
                        continue
                    if pci_type == 2:
                        seq_chunks.append((raw_b[0] & 0x0F, raw_b[1:]))
                        continue

        if len(compact) % 2 == 0:
            single_frames.append(bytes.fromhex(compact))

    if seq_chunks:
        ordered = sorted(seq_chunks, key=lambda item: item[0])
        # Reject corrupt/missing consecutive ISO-TP frames when sequence numbers don't start at 0
        # or have a gap (for standard non-wrapped <= 16-frame transfers).
        if len(ordered) <= 16:
            seq_nums = [idx for idx, _ in ordered]
            if seq_nums != list(range(len(ordered))):
                logger.debug("Rejecting ISO-TP multi-frame with discontinuous sequences: %s", seq_nums)
                return single_frames
        reassembled = bytearray()
        for _idx, chunk in ordered:
            reassembled.extend(chunk)
        if expected_len is not None and len(reassembled) > expected_len:
            reassembled = reassembled[:expected_len]
        return [bytes(reassembled)]

    return single_frames


def decode_mode01_payload(
    payload: bytes,
    requested_pids: Sequence[int] | None = None,
) -> dict[str, float]:
    """Decode a Mode 01 response payload (starting with 0x41) into {metric_name: value}.

    Supports both single-PID and multi-PID CAN responses where multiple <PID><data...>
    tuples are concatenated after 0x41.
    """
    if len(payload) < 2 or payload[0] != 0x41:
        return {}

    wanted = set(requested_pids) if requested_pids is not None else None
    results: dict[str, float] = {}
    idx = 1
    while idx < len(payload):
        pid = payload[idx]
        spec = MODE01_BY_PID.get(pid)
        if spec is None:
            break
        end = idx + 1 + spec.bytes_len
        if end > len(payload):
            break
        data = payload[idx + 1 : end]
        if wanted is None or pid in wanted:
            results[spec.name] = spec.decoder(data)
        idx = end
        # If only a single PID was requested and decoded, ignore trailing CAN zero-padding
        if wanted is not None and len(wanted) == 1 and results:
            break
    return results


class ELM327:
    """Thin ELM327 driver supporting AT setup, multi-PID Mode 01, Mode 09 VIN, and Mode 22."""

    def __init__(self, transport: Transport) -> None:
        self.transport = transport
        self.init_info: InitInfo | None = None
        self._custom_pids: dict[str, PIDSpec] = {}

    def register_custom_pid(self, spec: PIDSpec) -> None:
        self._custom_pids[spec.code.upper()] = spec

    def initialize(self, protocol: str = "0") -> InitInfo:
        """Reset and configure the ELM327 for fast, compact framing."""
        if not self.transport.is_open:
            self.transport.open()

        banner = self.transport.send_command("ATZ", timeout_s=3.5)
        adapter_id = next(
            (ln.strip() for ln in banner.splitlines() if "ELM" in ln.upper() or ln.strip()),
            "ELM327",
        )
        for cmd in ("ATE0", "ATL0", "ATS0", "ATH0", f"ATSP{protocol}"):
            self.transport.send_command(cmd, timeout_s=2.0)

        proto_desc = self.transport.send_command("ATDP", timeout_s=2.0).strip()
        proto_num = self.transport.send_command("ATDPN", timeout_s=2.0).strip()
        self.init_info = InitInfo(
            adapter_id=adapter_id,
            protocol=proto_desc,
            protocol_num=proto_num,
        )
        return self.init_info

    def raw_query(self, cmd: str, timeout_s: float | None = None) -> str:
        """Send a raw hex or AT command and return cleaned response string."""
        return self.transport.send_command(cmd, timeout_s=timeout_s)

    def read_voltage(self) -> float | None:
        """Query battery/charging voltage at the OBD-II pin 16 via ATRV."""
        resp = self.transport.send_command("ATRV")
        return parse_atrv_voltage(resp)

    def query_mode01_pids(self, pids: Sequence[int]) -> dict[str, float]:
        """Query 1..6 Mode 01 PIDs in a single OBD request and decode values."""
        if not pids:
            return {}
        if len(pids) > 6:
            raise ValueError("Mode 01 multi-PID request supports at most 6 PIDs")
        cmd = "01" + "".join(f"{p:02X}" for p in pids)
        resp = self.transport.send_command(cmd)
        payloads = parse_isotp_payloads(resp)
        merged: dict[str, float] = {}
        for payload in payloads:
            decoded = decode_mode01_payload(payload, requested_pids=pids)
            for k, v in decoded.items():
                merged.setdefault(k, v)
        return merged

    def query_code(self, code: str) -> dict[str, float]:
        """Query a single PID code ('010C', 'ATRV', or registered custom Mode 22 code)."""
        upper = code.upper()
        if upper == "ATRV":
            v = self.read_voltage()
            return {"battery_v": v} if v is not None else {}

        spec = self._custom_pids.get(upper) or PID_BY_CODE.get(upper)
        if spec is not None and spec.mode == 1 and spec.pid is not None:
            return self.query_mode01_pids([spec.pid])

        if spec is not None and spec.mode == 22 and spec.pid is not None:
            resp = self.transport.send_command(f"22{spec.pid:04X}")
            for payload in parse_isotp_payloads(resp):
                hi = (spec.pid >> 8) & 0xFF
                lo = spec.pid & 0xFF
                if (
                    len(payload) >= 3 + spec.bytes_len
                    and payload[0] == 0x62
                    and payload[1] == hi
                    and payload[2] == lo
                ):
                    data = payload[3 : 3 + spec.bytes_len]
                    return {spec.name: spec.decoder(data)}
            return {}

        raise ValueError(f"Unknown PID code: {code}")

    def discover_supported_mode01(self) -> set[int]:
        """Walk 0100, 0120, 0140, 0160, 0180, 01A0 bitmaps to discover supported Mode 01 PIDs."""
        supported: set[int] = set()
        for base in (0x00, 0x20, 0x40, 0x60, 0x80, 0xA0):
            if base != 0x00 and base not in supported:
                break
            try:
                resp = self.transport.send_command(
                    f"01{base:02X}",
                    timeout_s=7.0 if base == 0x00 else 3.5,
                )
            except TransportError as exc:
                logger.debug("Mode 01 bitmap 01%02X discovery stopped: %s", base, exc)
                break
            found_any = False
            for payload in parse_isotp_payloads(resp):
                if len(payload) >= 6 and payload[0] == 0x41 and payload[1] == base:
                    supported |= parse_supported_bitmap(base, payload[2:6])
                    found_any = True
            if not found_any and base == 0x00:
                break
        return supported

    def read_vin(self) -> str | None:
        """Read 17-character VIN via Mode 09 PID 02."""
        try:
            resp = self.transport.send_command("0902", timeout_s=3.0)
        except TransportError as exc:
            logger.debug("VIN query (0902) failed: %s", exc)
            return None
        for payload in parse_isotp_payloads(resp):
            idx = payload.find(b"\x49\x02")
            if idx == -1:
                continue
            # After 49 02 <count_byte>, remaining ASCII characters form the VIN
            raw_vin = payload[idx + 3 :]
            chars = [chr(b) for b in raw_vin if 32 < b < 127]
            vin = "".join(chars).strip()
            if len(vin) >= 17:
                return vin[:17]
            if vin:
                return vin
        return None
