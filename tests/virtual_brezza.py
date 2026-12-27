"""Physics-coherent virtual 2016 Vitara Brezza 1.3 DDiS ELM327 transport for fixtures & tests."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
import socketserver
import threading
from typing import Any

from carlog.config import AppConfig
from carlog.obd.transport import Transport
from carlog.recorder.daemon import RecorderDaemon
from carlog.recorder.rawlog import RawLoggingTransport
from carlog.storage.db import open_db
from carlog.storage.repository import Repository


@dataclass
class CarStateAtTime:
    rpm: float
    speed_kmh: float
    load_pct: float
    coolant_c: float
    iat_c: float = 34.0
    map_kpa: float = 120.0
    maf_gps: float = 14.0
    baro_kpa: float = 95.0
    battery_v: float = 14.15
    ecu_dist_km: float = 12500.0


class VirtualBrezzaTransport(Transport):
    """Simulates a 2016 Brezza 1.3 DDiS ECU behind an ELM327 over CAN 11-bit/500k."""

    def __init__(
        self,
        profile_fn: Callable[[float], CarStateAtTime | None],
        t_start: float = 1765880000.0,
        step_dt_s: float = 0.25,
    ) -> None:
        self._profile_fn = profile_fn
        self._t = t_start
        self._t0 = t_start
        self._step_dt = step_dt_s
        self._open = False

    def open(self) -> None:
        self._open = True

    def close(self) -> None:
        self._open = False

    @property
    def is_open(self) -> bool:
        return self._open

    def now(self) -> float:
        return self._t

    def send_command(self, cmd: str, timeout_s: float | None = None) -> str:
        norm = cmd.strip().upper().replace(" ", "")
        elapsed = self._t - self._t0
        state = self._profile_fn(elapsed)
        if state is None:
            from carlog.recorder.rawlog import ReplayExhaustedError

            raise ReplayExhaustedError("Virtual drive finished")

        # Advance virtual clock on fast Mode 01 or ATRV queries
        if norm.startswith("01") and norm not in {"0100", "0120", "0140", "0101", "0121", "0131"}:
            self._t += self._step_dt
        elif norm == "ATRV" and state.rpm == 0.0:
            self._t += 1.0

        if norm == "ATZ":
            return "ELM327 v1.5"
        if norm in {"ATE0", "ATL0", "ATS0", "ATH0", "ATSH7E0", "ATSH7DF"} or norm.startswith(("ATSP", "ATAT", "ATST")):
            return "OK"
        if norm == "ATDP":
            return "ISO 15765-4 (CAN 11/500)"
        if norm == "ATDPN":
            return "A6"
        if norm == "ATRV":
            return f"{state.battery_v:.2f}V"
        if norm == "0902":
            return "014\n0: 49 02 01 4D 41 33\n1: 45 57 4B 44 31 53 30\n2: 30 36 35 34 33 32 31"
        if norm == "0101":
            return "4101000F8800"
        if norm == "0100":
            # Supports 01, 04, 05, 0B, 0C, 0D, 0F, 10, 11, 1F, 20
            return "4100983BA013"
        if norm == "0120":
            # Supports 21, 23, 31, 33
            return "4120A000A000"
        if norm in {"03", "07", "0A"}:
            return f"4{norm[1]}00"

        if norm.startswith("01") and len(norm) >= 4 and len(norm) % 2 == 0:
            pids = [int(norm[i : i + 2], 16) for i in range(2, len(norm), 2)]
            body = bytearray([0x41])
            for p in pids:
                encoded = self._encode_mode01(p, state)
                if encoded is not None:
                    body.append(p)
                    body.extend(encoded)
            return body.hex().upper() if len(body) > 1 else "NO DATA"

        return "NO DATA"

    def _encode_mode01(self, pid: int, st: CarStateAtTime) -> bytes | None:
        if pid == 0x04:
            return bytes([min(255, max(0, round(st.load_pct * 255.0 / 100.0)))])
        if pid == 0x05:
            return bytes([min(255, max(0, round(st.coolant_c + 40.0)))])
        if pid == 0x0B:
            return bytes([min(255, max(0, round(st.map_kpa)))])
        if pid == 0x0C:
            raw = min(65535, max(0, round(st.rpm * 4.0)))
            return raw.to_bytes(2, "big")
        if pid == 0x0D:
            return bytes([min(255, max(0, round(st.speed_kmh)))])
        if pid == 0x0F:
            return bytes([min(255, max(0, round(st.iat_c + 40.0)))])
        if pid == 0x10:
            raw = min(65535, max(0, round(st.maf_gps * 100.0)))
            return raw.to_bytes(2, "big")
        if pid == 0x11:
            return bytes([min(255, max(0, round(st.load_pct * 255.0 / 100.0)))])
        if pid == 0x1F:
            return (300).to_bytes(2, "big")
        if pid == 0x21:
            return (0).to_bytes(2, "big")
        if pid == 0x23:
            # 350 bar -> 35000 kPa -> raw 3500
            rail_raw = round((28000.0 + st.load_pct * 1000.0) / 10.0)
            return min(65535, rail_raw).to_bytes(2, "big")
        if pid == 0x31:
            return round(st.ecu_dist_km).to_bytes(2, "big")
        if pid == 0x33:
            return bytes([round(st.baro_kpa)])
        return None


def city_drive_profile(elapsed_s: float) -> CarStateAtTime | None:
    """Scripted ~3-minute Brezza city drive + harsh brake + 95 s engine-off so trip finalizes."""
    ratios = (8.5, 15.5, 23.8, 33.2, 42.5)
    # 0..3 s: pre-start ignition on (resting 12.55 V -> crank dip 10.1 V)
    if elapsed_s < 1.5:
        return CarStateAtTime(0.0, 0.0, 0.0, 32.0, battery_v=12.55, ecu_dist_km=12500.0)
    if elapsed_s < 2.5:
        return CarStateAtTime(0.0, 0.0, 0.0, 32.0, battery_v=10.10, ecu_dist_km=12500.0)

    coolant = min(84.0, 32.0 + (elapsed_s * 0.65))
    dist = 12500.0 + max(0.0, (elapsed_s - 3.0) * 0.011)

    # 2.5..12 s: warm-up idle
    if elapsed_s < 12.0:
        return CarStateAtTime(800.0, 0.0, 18.0, coolant, map_kpa=96.0, maf_gps=8.3, ecu_dist_km=dist)
    # 12..32 s: row through gears 1 -> 2 -> 3 up to 52 km/h
    if elapsed_s < 20.0:
        rpm = 1400.0 + (elapsed_s - 12.0) * 110.0
        return CarStateAtTime(rpm, ratios[0] * rpm / 1000.0, 52.0, coolant, map_kpa=145.0, ecu_dist_km=dist)
    if elapsed_s < 28.0:
        rpm = 1450.0 + (elapsed_s - 20.0) * 110.0
        return CarStateAtTime(rpm, ratios[1] * rpm / 1000.0, 58.0, coolant, map_kpa=165.0, ecu_dist_km=dist)
    if elapsed_s < 65.0:
        rpm = 2100.0
        return CarStateAtTime(rpm, ratios[2] * rpm / 1000.0, 68.0, coolant, map_kpa=192.0, ecu_dist_km=dist)
    # 65..68 s: firm harsh brake from 50 km/h down to 5 km/h (-15 km/h/s = -4.17 m/s^2)
    if elapsed_s < 68.0:
        v = max(5.0, 50.0 - 15.0 * (elapsed_s - 65.0))
        return CarStateAtTime(1200.0, v, 5.0, coolant, map_kpa=98.0, ecu_dist_km=dist)
    # 68..95 s: cruise in 4th gear at ~66 km/h
    if elapsed_s < 95.0:
        rpm = 2000.0
        return CarStateAtTime(rpm, ratios[3] * rpm / 1000.0, 48.0, 84.0, map_kpa=175.0, ecu_dist_km=dist)
    # 95..112 s: gentle idle cool-down before parking
    if elapsed_s < 112.0:
        return CarStateAtTime(780.0, 0.0, 16.0, 84.0, map_kpa=96.0, maf_gps=8.4, ecu_dist_km=12502.0)
    # 112..210 s: engine off for > 90 s so TripStateMachine finalizes the trip as 'complete'
    if elapsed_s < 210.0:
        return CarStateAtTime(0.0, 0.0, 0.0, 83.0, battery_v=12.65, ecu_dist_km=12502.0)
    return None


def highway_drive_profile(elapsed_s: float) -> CarStateAtTime | None:
    """Scripted 5-gear Brezza highway cruise at ~88 km/h in 5th gear + 95 s engine-off."""
    ratios = (8.5, 15.5, 23.8, 33.2, 42.5)
    if elapsed_s < 2.0:
        return CarStateAtTime(0.0, 0.0, 0.0, 78.0, battery_v=12.60, ecu_dist_km=12600.0)
    dist = 12600.0 + max(0.0, (elapsed_s - 2.0) * 0.022)
    if elapsed_s < 32.0:
        # Ramp through gears 1..4 (7.5 s each)
        g = min(3, int((elapsed_s - 2.0) // 7.5))
        sub = (elapsed_s - 2.0) - g * 7.5
        rpm = 1500.0 + sub * 120.0
        return CarStateAtTime(rpm, ratios[g] * rpm / 1000.0, 55.0, 85.0, map_kpa=180.0, ecu_dist_km=dist)
    if elapsed_s < 140.0:
        # Cruise in 5th gear @ 2080 RPM (~88.4 km/h)
        rpm = 2080.0
        return CarStateAtTime(rpm, ratios[4] * rpm / 1000.0, 42.0, 86.0, map_kpa=168.0, ecu_dist_km=dist)
    if elapsed_s < 158.0:
        return CarStateAtTime(780.0, 0.0, 16.0, 85.0, map_kpa=96.0, maf_gps=8.3, ecu_dist_km=12604.0)
    if elapsed_s < 255.0:
        return CarStateAtTime(0.0, 0.0, 0.0, 84.0, battery_v=12.62, ecu_dist_km=12604.0)
    return None


def generate_fixture_jsonl(out_path: Path, profile_fn: Callable[[float], CarStateAtTime | None]) -> Path:
    if out_path.exists():
        out_path.unlink()
    cfg = AppConfig()
    cfg.storage.save_raw_jsonl = False
    repo = Repository(open_db(":memory:"))
    vid = repo.ensure_default_vehicle(cfg.vehicle)

    daemon = RecorderDaemon(
        cfg=cfg,
        repo=repo,
        vehicle_id=vid,
        transport_factory=lambda: RawLoggingTransport(VirtualBrezzaTransport(profile_fn), out_path),
    )
    daemon.run(reconnect=False, poll_sleep_s=0.0)
    return out_path


class _ReusableThreadingTCPServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


class VirtualBrezzaTcpServer:
    """Loopback TCP ELM327 server backed by VirtualBrezzaTransport (stdlib-only)."""

    def __init__(
        self,
        port: int = 0,
        profile_fn: Callable[[float], CarStateAtTime | None] | None = None,
    ) -> None:
        self._requested_port = port
        self._profile_fn = profile_fn or (
            lambda _t: CarStateAtTime(
                rpm=1850.0,
                speed_kmh=48.0,
                load_pct=46.0,
                coolant_c=84.0,
                map_kpa=165.0,
                maf_gps=24.0,
            )
        )
        self._server: _ReusableThreadingTCPServer | None = None
        self._thread: threading.Thread | None = None
        self.port: int = port

    def __enter__(self) -> VirtualBrezzaTcpServer:
        profile_fn = self._profile_fn

        class _ElmHandler(socketserver.BaseRequestHandler):
            def handle(self) -> None:
                ecu = VirtualBrezzaTransport(profile_fn)
                ecu.open()
                buf = bytearray()
                while True:
                    try:
                        chunk = self.request.recv(1024)
                    except OSError:
                        break
                    if not chunk:
                        break
                    buf.extend(chunk)
                    while b"\r" in buf or b"\n" in buf:
                        sep_idx = min(
                            idx for idx in (buf.find(b"\r"), buf.find(b"\n")) if idx != -1
                        )
                        raw_cmd = bytes(buf[:sep_idx]).decode("ascii", errors="ignore").strip()
                        del buf[: sep_idx + 1]
                        if not raw_cmd:
                            continue
                        resp = ecu.send_command(raw_cmd)
                        self.request.sendall(f"{resp}\r\n>".encode("ascii"))

        self._server = _ReusableThreadingTCPServer(("127.0.0.1", self._requested_port), _ElmHandler)
        self.port = int(self._server.server_address[1])
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self

    def __exit__(self, *_exc: Any) -> None:
        if self._server is not None:
            self._server.shutdown()
            self._server.server_close()
            self._server = None
        if self._thread is not None:
            self._thread.join(timeout=2.0)
            self._thread = None


if __name__ == "__main__":
    fixtures_dir = Path(__file__).resolve().parent / "fixtures"
    generate_fixture_jsonl(fixtures_dir / "city_drive.jsonl", city_drive_profile)
    generate_fixture_jsonl(fixtures_dir / "highway_drive.jsonl", highway_drive_profile)
