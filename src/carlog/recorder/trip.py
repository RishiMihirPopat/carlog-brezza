"""Trip lifecycle state machine: Disconnected -> Connected -> Waiting -> InTrip -> Ending."""

from __future__ import annotations

from collections.abc import Callable, Sequence
from dataclasses import dataclass
from datetime import datetime
from enum import StrEnum
import math

from carlog.obd.poller import SamplePoint
from carlog.storage.repository import Repository, utc_iso


class TripState(StrEnum):
    DISCONNECTED = "disconnected"
    CONNECTED = "connected"
    WAITING = "waiting"
    IN_TRIP = "in_trip"
    ENDING = "ending"


def should_continue_trip(
    prev_ended_at_s: float,
    new_started_at_s: float,
    continuation_window_s: float,
) -> bool:
    """Return True if a new drive leg starts within the continuation window after the prior leg ended."""
    if not (
        math.isfinite(prev_ended_at_s)
        and math.isfinite(new_started_at_s)
        and math.isfinite(continuation_window_s)
    ):
        return False
    if continuation_window_s <= 0.0:
        return False
    gap_s = new_started_at_s - prev_ended_at_s
    return 0.0 <= gap_s <= continuation_window_s


@dataclass
class TripTransitionEvent:
    prev_state: TripState
    new_state: TripState
    trip_id: str | None
    finalized_status: str | None = None  # complete | interrupted | None


class TripStateMachine:
    """Manages trip detection, 90 s engine-off grace window, 1 h continuation, and pre-crank voltage capture."""

    def __init__(
        self,
        repo: Repository,
        vehicle_id: str,
        end_grace_s: float = 90.0,
        commit_interval_s: float = 2.0,
        continuation_window_s: float = 3600.0,
        on_trip_started: Callable[[str, float], float | None] | None = None,
        on_trip_finalized: Callable[[str, str, float], None] | None = None,
    ) -> None:
        self.repo = repo
        self.vehicle_id = vehicle_id
        self.end_grace_s = end_grace_s
        self.commit_interval_s = commit_interval_s
        self.continuation_window_s = continuation_window_s
        # Optional hooks:
        # on_trip_started(trip_id, t) -> optional ecu_dist_start_km
        # on_trip_finalized(trip_id, status, t) -> runs post-trip per-trip poll & analytics
        self._on_trip_started = on_trip_started
        self._on_trip_finalized = on_trip_finalized

        self.state: TripState = TripState.DISCONNECTED
        self.current_trip_id: str | None = None
        self._ending_since: float | None = None
        self._last_running_t: float | None = None
        self._last_commit_t: float = 0.0
        self._sample_buffer: list[tuple[float, str, float]] = []
        self._ending_buffer: list[tuple[float, str, float]] = []

        # Pre-crank & cranking voltage tracking while ignition is on before RPM > 0
        self.resting_voltage_v: float | None = None
        self.crank_min_voltage_v: float | None = None
        self._pre_start_voltages: list[tuple[float, float]] = []

    def on_connected(self, t: float) -> TripTransitionEvent:
        prev = self.state
        self.state = TripState.CONNECTED
        return TripTransitionEvent(prev, self.state, self.current_trip_id)

    def on_disconnected(self, t: float) -> TripTransitionEvent:
        """Handle adapter loss or session shutdown."""
        prev = self.state
        finalized_trip: str | None = None
        finalized_status: str | None = None

        if self.current_trip_id is not None and prev in {TripState.IN_TRIP, TripState.ENDING}:
            finalized_trip = self.current_trip_id
            # If we were already in ENDING and the grace window elapsed, finalize as complete;
            # otherwise save as 'interrupted' per state diagram.
            if (
                prev == TripState.ENDING
                and self._ending_since is not None
                and (t - self._ending_since) >= self.end_grace_s
            ):
                finalized_status = "complete"
            else:
                finalized_status = "interrupted"
            end_t = self._last_running_t or t
            self._finalize_active_trip(end_t, status=finalized_status)

        self.state = TripState.DISCONNECTED
        return TripTransitionEvent(prev, self.state, finalized_trip, finalized_status)

    def step(self, t: float, samples: Sequence[SamplePoint]) -> TripTransitionEvent:
        """Process one polling cycle of samples and advance the state machine."""
        prev = self.state
        by_name: dict[str, float] = {s.pid: s.value for s in samples}
        rpm = by_name.get("rpm")
        batt_v = by_name.get("battery_v")
        engine_running = rpm is not None and rpm > 0.0

        # Track resting & cranking dip voltages prior to engine start
        if (
            self.state in {TripState.CONNECTED, TripState.WAITING}
            and not engine_running
            and batt_v is not None
        ):
            self._record_pre_start_voltage(t, batt_v)

        if self.state == TripState.CONNECTED:
            if engine_running:
                if batt_v is not None:
                    self._record_pre_start_voltage(t, batt_v)
                self._begin_trip(t, samples)
                return TripTransitionEvent(prev, self.state, self.current_trip_id)
            self.state = TripState.WAITING
            return TripTransitionEvent(prev, self.state, None)

        if self.state == TripState.WAITING:
            if engine_running:
                if batt_v is not None:
                    self._record_pre_start_voltage(t, batt_v)
                self._begin_trip(t, samples)
            return TripTransitionEvent(prev, self.state, self.current_trip_id)

        if self.state == TripState.IN_TRIP:
            if engine_running:
                self._last_running_t = t
                self._buffer_samples(t, samples)
                return TripTransitionEvent(prev, self.state, self.current_trip_id)

            # RPM == 0 or ECU silent -> enter 90 s grace window; hold samples in _ending_buffer
            # so they are only committed if the engine restarts within the grace period.
            self.state = TripState.ENDING
            self._ending_since = t
            self._ending_buffer.extend((s.t, s.pid, s.value) for s in samples)
            return TripTransitionEvent(prev, self.state, self.current_trip_id)

        if self.state == TripState.ENDING:
            if engine_running:
                # Engine restarted within grace window -> same trip continues!
                self.state = TripState.IN_TRIP
                self._ending_since = None
                self._last_running_t = t
                if self._ending_buffer:
                    self._sample_buffer.extend(self._ending_buffer)
                    self._ending_buffer.clear()
                self._buffer_samples(t, samples)
                return TripTransitionEvent(prev, self.state, self.current_trip_id)

            self._ending_buffer.extend((s.t, s.pid, s.value) for s in samples)
            ending_since = self._ending_since if self._ending_since is not None else t
            if (t - ending_since) >= self.end_grace_s:
                done_id = self.current_trip_id
                end_t = self._last_running_t or ending_since
                self._finalize_active_trip(end_t, status="complete")
                self.state = TripState.WAITING
                return TripTransitionEvent(prev, self.state, done_id, finalized_status="complete")
            return TripTransitionEvent(prev, self.state, self.current_trip_id)

        return TripTransitionEvent(prev, self.state, self.current_trip_id)

    def flush(self) -> None:
        if self.current_trip_id is not None and self._sample_buffer:
            self.repo.insert_samples(self.current_trip_id, self._sample_buffer, commit=True)
            self._sample_buffer.clear()

    def _record_pre_start_voltage(self, t: float, v: float) -> None:
        # Keep last 30 s of pre-start voltage samples
        self._pre_start_voltages = [
            (ts, val) for ts, val in self._pre_start_voltages if (t - ts) <= 30.0
        ]
        self._pre_start_voltages.append((t, v))
        resting_candidates = [val for _ts, val in self._pre_start_voltages if 11.5 <= val <= 13.3]
        if resting_candidates:
            # Median-ish resting battery voltage before starter crank dip
            sorted_c = sorted(resting_candidates)
            self.resting_voltage_v = sorted_c[len(sorted_c) // 2]
        min_v = min(val for _ts, val in self._pre_start_voltages)
        if min_v < 11.5:
            self.crank_min_voltage_v = min_v

    def _begin_trip(self, t: float, initial_samples: Sequence[SamplePoint]) -> None:
        started_iso = utc_iso(t)
        latest = self.repo.get_latest_trip(self.vehicle_id)
        if latest is not None and latest.get("ended_at") and self.continuation_window_s > 0.0:
            try:
                prev_end_ts = datetime.fromisoformat(str(latest["ended_at"])).timestamp()
            except ValueError:
                prev_end_ts = float("nan")
            if should_continue_trip(prev_end_ts, t, self.continuation_window_s):
                tid = str(latest["id"])
                self.repo.reopen_trip(tid)
                self.current_trip_id = tid
                self.state = TripState.IN_TRIP
                self._ending_since = None
                self._last_running_t = t
                self._last_commit_t = t

                existing_metrics = {
                    str(r["metric"]) for r in self.repo.get_trip_health_snapshots(tid)
                }
                if self.resting_voltage_v is not None and "resting_battery_v" not in existing_metrics:
                    self.repo.add_health_snapshot(
                        self.vehicle_id, started_iso, "resting_battery_v", self.resting_voltage_v, tid
                    )
                if self.crank_min_voltage_v is not None and "crank_min_v" not in existing_metrics:
                    self.repo.add_health_snapshot(
                        self.vehicle_id, started_iso, "crank_min_v", self.crank_min_voltage_v, tid
                    )
                self._pre_start_voltages.clear()
                self.resting_voltage_v = None
                self.crank_min_voltage_v = None

                if self._on_trip_started is not None:
                    ecu_start = self._on_trip_started(tid, t)
                    if ecu_start is not None and latest.get("ecu_dist_start_km") is None:
                        self.repo.set_trip_ecu_distance(tid, start_km=ecu_start)

                self._buffer_samples(t, initial_samples, force_commit=True)
                return

        tid = self.repo.start_trip(self.vehicle_id, started_at=started_iso)
        self.current_trip_id = tid
        self.state = TripState.IN_TRIP
        self._ending_since = None
        self._last_running_t = t
        self._last_commit_t = t

        # Save resting & cranking dip battery snapshots if captured before RPM > 0
        if self.resting_voltage_v is not None:
            self.repo.add_health_snapshot(
                self.vehicle_id, started_iso, "resting_battery_v", self.resting_voltage_v, tid
            )
        if self.crank_min_voltage_v is not None:
            self.repo.add_health_snapshot(
                self.vehicle_id, started_iso, "crank_min_v", self.crank_min_voltage_v, tid
            )
        self._pre_start_voltages.clear()
        self.resting_voltage_v = None
        self.crank_min_voltage_v = None

        if self._on_trip_started is not None:
            ecu_start = self._on_trip_started(tid, t)
            if ecu_start is not None:
                self.repo.set_trip_ecu_distance(tid, start_km=ecu_start)

        self._buffer_samples(t, initial_samples, force_commit=True)

    def _buffer_samples(
        self,
        t: float,
        samples: Sequence[SamplePoint],
        force_commit: bool = False,
    ) -> None:
        if self.current_trip_id is None:
            return
        for s in samples:
            self._sample_buffer.append((s.t, s.pid, s.value))
        if force_commit or (t - self._last_commit_t) >= self.commit_interval_s:
            self.flush()
            self._last_commit_t = t

    def _finalize_active_trip(self, end_t: float, status: str) -> None:
        if self.current_trip_id is None:
            return
        tid = self.current_trip_id
        self._ending_buffer.clear()
        self.flush()
        self.repo.finish_trip(tid, ended_at=utc_iso(end_t), status=status)
        self.current_trip_id = None
        self._ending_since = None
        self._last_running_t = None
        if self._on_trip_finalized is not None:
            self._on_trip_finalized(tid, status, end_t)
