"""Connect/reconnect recording loop with exponential back-off and replay runner."""

from __future__ import annotations

from collections.abc import Callable
from datetime import UTC, datetime
from pathlib import Path
import time
from typing import Any

from carlog.config import AppConfig
from carlog.obd.discovery import load_capabilities
from carlog.obd.dtc import read_all_dtcs, read_freeze_frame
from carlog.obd.elm327 import ELM327
from carlog.obd.poller import SamplePoint, TieredPoller, custom_specs_from_capabilities
from carlog.obd.transport import SerialTransport, Transport, TransportError
from carlog.recorder.rawlog import RawLoggingTransport, ReplayExhaustedError, ReplayTransport
from carlog.recorder.trip import TripState, TripStateMachine
from carlog.storage.repository import Repository, utc_iso


class RecorderDaemon:
    """Runs the OBD polling loop, surviving adapter dropouts and splitting trips automatically."""

    def __init__(
        self,
        cfg: AppConfig,
        repo: Repository,
        vehicle_id: str,
        transport_factory: Callable[[], Transport] | None = None,
        on_trip_complete: Callable[[str], None] | None = None,
        on_status: Callable[[str], None] | None = None,
        capabilities: dict[str, Any] | None = None,
    ) -> None:
        self.cfg = cfg
        self.repo = repo
        self.vehicle_id = vehicle_id
        self._on_trip_complete = on_trip_complete
        self._on_status = on_status or (lambda _msg: None)
        self.capabilities = (
            capabilities
            if capabilities is not None
            else load_capabilities(cfg.storage.capabilities_path)
        )
        self._transport_factory = transport_factory or self._default_transport_factory

    def _default_transport_factory(self) -> Transport:
        base: Transport = SerialTransport(
            port=self.cfg.adapter.port,
            baudrate=self.cfg.adapter.baudrate,
            timeout_s=self.cfg.adapter.timeout_s,
        )
        if self.cfg.storage.save_raw_jsonl:
            stamp = datetime.now(UTC).strftime("%Y%m%d_%H%M%S")
            raw_path = Path(self.cfg.storage.raw_log_dir) / f"session_{stamp}.jsonl"
            return RawLoggingTransport(base, raw_path)
        return base

    def run(
        self,
        max_duration_s: float | None = None,
        reconnect: bool = True,
        poll_sleep_s: float = 0.05,
    ) -> list[str]:
        """Run recording loop until KeyboardInterrupt, max_duration_s, or ReplayExhaustedError."""
        completed_trips: list[str] = []
        elm_holder: list[ELM327 | None] = [None]
        poller_holder: list[TieredPoller | None] = [None]

        def _handle_trip_started(trip_id: str, t: float) -> float | None:
            self._on_status(f"Trip started: {trip_id[:8]}")
            poller = poller_holder[0]
            elm = elm_holder[0]
            ecu_dist: float | None = None
            if poller is not None:
                per_trip = poller.poll_per_trip()
                ecu_dist = per_trip.get("ecu_distance_km")
                # Also store per-trip samples (e.g. fuel_level_pct or ecu_distance_km) at start
                extra = [SamplePoint(t=t, pid=k, value=v) for k, v in per_trip.items()]
                if extra:
                    self.repo.insert_samples(
                        trip_id, [(s.t, s.pid, s.value) for s in extra], commit=True
                    )
            if elm is not None:
                self._scan_and_log_dtcs(elm, utc_iso(t))
            return ecu_dist

        def _handle_trip_finalized(trip_id: str, status: str, t: float) -> None:
            poller = poller_holder[0]
            if poller is not None and poller.elm.transport.is_open:
                try:
                    per_trip = poller.poll_per_trip()
                    ecu_end = per_trip.get("ecu_distance_km")
                    if ecu_end is not None:
                        self.repo.conn.execute(
                            "UPDATE trips SET ecu_dist_end_km = ? WHERE id = ?",
                            (ecu_end, trip_id),
                        )
                        self.repo.conn.commit()
                except TransportError:
                    pass
            completed_trips.append(trip_id)
            self._on_status(f"Trip {trip_id[:8]} finalized ({status})")
            if self._on_trip_complete is not None:
                self._on_trip_complete(trip_id)

        sm = TripStateMachine(
            repo=self.repo,
            vehicle_id=self.vehicle_id,
            end_grace_s=self.cfg.trip.end_grace_s,
            commit_interval_s=self.cfg.storage.commit_interval_s,
            on_trip_started=_handle_trip_started,
            on_trip_finalized=_handle_trip_finalized,
        )

        wall_start = time.monotonic()
        backoff_s = 1.0
        last_t = time.time()

        try:
            while True:
                if max_duration_s is not None and (time.monotonic() - wall_start) >= max_duration_s:
                    break

                transport = self._transport_factory()
                try:
                    transport.open()
                    elm = ELM327(transport)
                    proto = self.cfg.adapter.protocol
                    if proto == "0" and self.capabilities:
                        pnum = str(self.capabilities.get("protocol_num", "")).upper().lstrip("A")
                        if pnum in {"1", "2", "3", "4", "5", "6", "7", "8", "9"}:
                            proto = pnum
                    info = elm.initialize(protocol=proto)
                    elm_holder[0] = elm
                    backoff_s = 1.0
                    last_t = transport.now()
                    self._on_status(f"Connected to {info.adapter_id} ({info.protocol})")

                    supported = self._resolve_supported_pids(elm)
                    multi_ok = self.cfg.adapter.multi_pid
                    if self.capabilities and not self.capabilities.get("multi_pid_supported", True):
                        multi_ok = False

                    poller = TieredPoller(
                        elm=elm,
                        supported_mode01=supported,
                        custom_specs=custom_specs_from_capabilities(self.capabilities),
                        multi_pid=multi_ok,
                        time_fn=transport.now,
                    )
                    poller_holder[0] = poller
                    if sm.state == TripState.DISCONNECTED:
                        sm.on_connected(last_t)

                    while True:
                        if (
                            max_duration_s is not None
                            and (time.monotonic() - wall_start) >= max_duration_s
                        ):
                            break

                        last_t = transport.now()
                        if sm.state in {TripState.CONNECTED, TripState.WAITING}:
                            # Lightweight ignition/crank watch: poll RPM and battery voltage
                            samples: list[SamplePoint] = []
                            v = elm.read_voltage()
                            if v is not None:
                                samples.append(SamplePoint(t=transport.now(), pid="battery_v", value=v))
                            rpm_map = elm.query_mode01_pids([0x0C])
                            if "rpm" in rpm_map:
                                samples.append(
                                    SamplePoint(t=transport.now(), pid="rpm", value=rpm_map["rpm"])
                                )
                            # Also check fuel level while waiting if supported
                            if supported and 0x2F in supported:
                                fl = elm.query_mode01_pids([0x2F])
                                if "fuel_level_pct" in fl:
                                    samples.append(
                                        SamplePoint(
                                            t=transport.now(),
                                            pid="fuel_level_pct",
                                            value=fl["fuel_level_pct"],
                                        )
                                    )
                            sm.step(transport.now(), samples)
                        else:
                            cycle_samples = poller.poll_cycle()
                            sm.step(transport.now(), cycle_samples)

                        if poll_sleep_s > 0:
                            time.sleep(poll_sleep_s)

                except ReplayExhaustedError:
                    break
                except TransportError as exc:
                    self._on_status(f"Adapter connection lost: {exc}")
                    sm.on_disconnected(last_t)
                    if not reconnect:
                        break
                    time.sleep(backoff_s)
                    backoff_s = min(15.0, backoff_s * 2.0)
                finally:
                    elm_holder[0] = None
                    poller_holder[0] = None
                    transport.close()
        except KeyboardInterrupt:
            self._on_status("Stopping recorder (Ctrl+C)...")
        finally:
            if sm.state != TripState.DISCONNECTED:
                sm.on_disconnected(last_t)

        return completed_trips

    def _resolve_supported_pids(self, elm: ELM327) -> set[int] | None:
        if self.capabilities and self.capabilities.get("supported_mode01_hex"):
            return {
                int(code[2:], 16)
                for code in self.capabilities["supported_mode01_hex"]
                if len(code) == 4
            }
        discovered = elm.discover_supported_mode01()
        return discovered if discovered else None

    def _scan_and_log_dtcs(self, elm: ELM327, seen_iso: str) -> None:
        entries = read_all_dtcs(elm)
        ff: dict[str, Any] | None = None
        if any(e.kind == "stored" for e in entries):
            ff = read_freeze_frame(elm) or None
        for entry in entries:
            is_new = self.repo.upsert_dtc(
                self.vehicle_id,
                code=entry.code,
                kind=entry.kind,
                seen_at=seen_iso,
                freeze_frame=ff if entry.kind == "stored" else None,
            )
            if is_new:
                self._on_status(
                    f"NEW DTC [{entry.kind.upper()}]: {entry.code} - {entry.description}"
                )


def replay_jsonl_file(
    jsonl_path: str | Path,
    cfg: AppConfig,
    repo: Repository,
    vehicle_id: str,
    on_trip_complete: Callable[[str], None] | None = None,
) -> list[str]:
    """Replay a recorded .jsonl file at full CPU speed through RecorderDaemon."""
    daemon = RecorderDaemon(
        cfg=cfg,
        repo=repo,
        vehicle_id=vehicle_id,
        transport_factory=lambda: ReplayTransport(jsonl_path),
        on_trip_complete=on_trip_complete,
    )
    return daemon.run(reconnect=False, poll_sleep_s=0.0)
