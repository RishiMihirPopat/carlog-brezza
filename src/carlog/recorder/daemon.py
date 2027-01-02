"""Connect/reconnect recording loop with exponential back-off and replay runner."""

from __future__ import annotations

from collections.abc import Callable
from datetime import UTC, datetime
import logging
from pathlib import Path
import signal
import threading
import time
from typing import Any
import uuid

from carlog.config import AppConfig
from carlog.obd.discovery import load_capabilities
from carlog.obd.dtc import read_all_dtcs, read_freeze_frame
from carlog.obd.elm327 import ELM327
from carlog.obd.poller import SamplePoint, TieredPoller, custom_specs_from_capabilities
from carlog.obd.transport import (
    SerialTransport,
    Transport,
    TransportError,
    TransportTimeoutError,
)
from carlog.recorder.rawlog import RawLoggingTransport, ReplayExhaustedError, ReplayTransport
from carlog.recorder.trip import TripState, TripStateMachine
from carlog.storage.repository import Repository, utc_iso

logger = logging.getLogger(__name__)


class RecorderDaemon:
    """Runs the OBD polling loop, surviving adapter dropouts and splitting trips automatically."""

    def __init__(
        self,
        cfg: AppConfig,
        repo: Repository,
        vehicle_id: str,
        transport_factory: Callable[[], Transport] | None = None,
        on_trip_complete: Callable[[str], Any] | None = None,
        on_status: Callable[[str], None] | None = None,
        capabilities: dict[str, Any] | None = None,
        stop_event: threading.Event | None = None,
        max_consecutive_timeouts: int = 5,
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
        self._stop_event = stop_event if stop_event is not None else threading.Event()
        self._max_consecutive_timeouts = max(1, int(max_consecutive_timeouts))

    def request_stop(self) -> None:
        """Signal the recording loop to stop cleanly and finalize any active trip."""
        self._stop_event.set()

    def _default_transport_factory(self) -> Transport:
        base: Transport = SerialTransport(
            port=self.cfg.adapter.port,
            baudrate=self.cfg.adapter.baudrate,
            timeout_s=self.cfg.adapter.timeout_s,
        )
        if self.cfg.storage.save_raw_jsonl:
            stamp = datetime.now(UTC).strftime("%Y%m%d_%H%M%S")
            suffix = uuid.uuid4().hex[:6]
            raw_path = Path(self.cfg.storage.raw_log_dir) / f"session_{stamp}_{suffix}.jsonl"
            return RawLoggingTransport(base, raw_path)
        return base

    def _run_trip_complete_safely(self, trip_id: str) -> None:
        if self._on_trip_complete is None:
            return
        try:
            self._on_trip_complete(trip_id)
        except Exception as exc:
            logger.exception("Post-trip analytics failed for trip %s", trip_id)
            self._on_status(f"Post-trip analytics error for {trip_id[:8]}: {exc}")

    def _sleep_interruptible(
        self,
        seconds: float,
        wall_start: float,
        max_duration_s: float | None,
    ) -> bool:
        """Sleep up to `seconds`, waking early on stop_event or max_duration_s. Returns True if stopping."""
        if self._stop_event.is_set():
            return True
        wait_s = seconds
        if max_duration_s is not None:
            remaining = max_duration_s - (time.monotonic() - wall_start)
            if remaining <= 0.0:
                return True
            wait_s = min(wait_s, remaining)
        if wait_s <= 0.0:
            return self._stop_event.is_set()
        return self._stop_event.wait(timeout=wait_s)

    def _install_signal_handlers(self) -> list[tuple[int, Any]]:
        if threading.current_thread() is not threading.main_thread():
            return []
        previous: list[tuple[int, Any]] = []

        def _handle_stop_signal(signum: int, _frame: object) -> None:
            logger.info("Received signal %d; stopping recorder cleanly", signum)
            self._on_status(f"Stopping recorder (signal {signum})...")
            self._stop_event.set()

        for sig_name in ("SIGTERM", "SIGHUP"):
            sig = getattr(signal, sig_name, None)
            if sig is None:
                continue
            try:
                prev = signal.getsignal(sig)
                signal.signal(sig, _handle_stop_signal)
                previous.append((int(sig), prev))
            except (ValueError, OSError):
                continue
        return previous

    def _restore_signal_handlers(self, previous: list[tuple[int, Any]]) -> None:
        for sig_num, handler in previous:
            try:
                signal.signal(sig_num, handler)
            except (ValueError, OSError):
                continue

    def run(
        self,
        max_duration_s: float | None = None,
        reconnect: bool = True,
        poll_sleep_s: float = 0.05,
    ) -> list[str]:
        """Run recording loop until SIGTERM/Ctrl+C, max_duration_s, or ReplayExhaustedError."""
        completed_trips: list[str] = []
        elm_holder: list[ELM327 | None] = [None]
        poller_holder: list[TieredPoller | None] = [None]

        # Recover any orphaned active trips left behind by an unclean crash
        orphaned_ids = self.repo.recover_orphaned_trips(self.vehicle_id)
        for orphan_id in orphaned_ids:
            self._on_status(f"Recovered orphaned trip {orphan_id[:8]} as interrupted")
            self._run_trip_complete_safely(orphan_id)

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
                        self.repo.set_trip_ecu_distance(trip_id, end_km=ecu_end)
                except TransportError as exc:
                    logger.debug("Post-trip ECU distance poll skipped: %s", exc)
            if trip_id not in completed_trips:
                completed_trips.append(trip_id)
            self._on_status(f"Trip {trip_id[:8]} finalized ({status})")
            self._run_trip_complete_safely(trip_id)

        sm = TripStateMachine(
            repo=self.repo,
            vehicle_id=self.vehicle_id,
            end_grace_s=self.cfg.trip.end_grace_s,
            commit_interval_s=self.cfg.storage.commit_interval_s,
            continuation_window_s=self.cfg.trip.continuation_window_s,
            on_trip_started=_handle_trip_started,
            on_trip_finalized=_handle_trip_finalized,
        )

        wall_start = time.monotonic()
        backoff_s = 1.0
        last_t = time.time()
        prev_signals = self._install_signal_handlers()

        try:
            while not self._stop_event.is_set():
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
                    consecutive_timeouts = 0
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

                    while not self._stop_event.is_set():
                        if (
                            max_duration_s is not None
                            and (time.monotonic() - wall_start) >= max_duration_s
                        ):
                            break

                        last_t = transport.now()
                        try:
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
                            consecutive_timeouts = 0
                        except TransportTimeoutError as exc:
                            consecutive_timeouts += 1
                            logger.warning(
                                "Transient OBD timeout (%d/%d): %s",
                                consecutive_timeouts,
                                self._max_consecutive_timeouts,
                                exc,
                            )
                            if consecutive_timeouts >= self._max_consecutive_timeouts:
                                raise
                            if self._sleep_interruptible(
                                max(poll_sleep_s, 0.1), wall_start, max_duration_s
                            ):
                                break
                            continue

                        if poll_sleep_s > 0 and self._sleep_interruptible(
                            poll_sleep_s, wall_start, max_duration_s
                        ):
                            break

                except ReplayExhaustedError:
                    break
                except TransportError as exc:
                    self._on_status(f"Adapter connection lost: {exc}")
                    sm.on_disconnected(last_t)
                    if not reconnect or self._stop_event.is_set():
                        break
                    if self._sleep_interruptible(backoff_s, wall_start, max_duration_s):
                        break
                    backoff_s = min(15.0, backoff_s * 2.0)
                finally:
                    elm_holder[0] = None
                    poller_holder[0] = None
                    transport.close()
        except KeyboardInterrupt:
            self._on_status("Stopping recorder (Ctrl+C)...")
        finally:
            self._restore_signal_handlers(prev_signals)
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
        return discovered or None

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
    on_trip_complete: Callable[[str], Any] | None = None,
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
