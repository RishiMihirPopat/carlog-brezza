"""Tiered OBD-II PID scheduler with multi-PID CAN packing."""

from __future__ import annotations

from collections.abc import Callable, Iterable
from dataclasses import dataclass
import logging
from typing import Any

from carlog.obd.elm327 import ELM327
from carlog.obd.pids import PID_BY_CODE, STANDARD_PIDS, PIDSpec, PollTier
from carlog.obd.transport import TransportError

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class SamplePoint:
    t: float
    pid: str
    value: float


class TieredPoller:
    """Schedules FAST (every cycle), MEDIUM (every 2 s), and SLOW (every 10 s) PIDs."""

    def __init__(
        self,
        elm: ELM327,
        supported_mode01: set[int] | None = None,
        custom_specs: Iterable[PIDSpec] = (),
        multi_pid: bool = True,
        medium_interval_s: float = 2.0,
        slow_interval_s: float = 10.0,
        time_fn: Callable[[], float] | None = None,
    ) -> None:
        self.elm = elm
        self.multi_pid = multi_pid
        self.medium_interval_s = medium_interval_s
        self.slow_interval_s = slow_interval_s
        self._time_fn = time_fn or elm.transport.now

        all_specs: list[PIDSpec] = []
        for spec in STANDARD_PIDS:
            if (
                spec.mode == 1
                and spec.pid is not None
                and supported_mode01 is not None
                and spec.pid not in supported_mode01
            ):
                continue
            all_specs.append(spec)

        for cspec in custom_specs:
            self.elm.register_custom_pid(cspec)
            all_specs.append(cspec)

        # On single-PID protocols (e.g. ISO 14230-4 KWP2000 at ~4.7 queries/s), keep only the
        # 3 core dynamics/fuel PIDs in FAST so cycle rate stays ~1.3-1.5 Hz, demoting secondary
        # fast sensors (MAP, MAF, pedal) to MEDIUM (every 2 s).
        core_single_fast = {"rpm", "speed_kmh", "engine_load_pct", "fuel_rate_lph", "inj_qty_mm3"}
        if not self.multi_pid:
            self.fast_specs = [
                s for s in all_specs if s.tier == PollTier.FAST and s.name in core_single_fast
            ]
            demoted = [
                s for s in all_specs if s.tier == PollTier.FAST and s.name not in core_single_fast
            ]
            self.medium_specs = demoted + [s for s in all_specs if s.tier == PollTier.MEDIUM]
        else:
            self.fast_specs = [s for s in all_specs if s.tier == PollTier.FAST]
            self.medium_specs = [s for s in all_specs if s.tier == PollTier.MEDIUM]
        self.slow_specs = [s for s in all_specs if s.tier == PollTier.SLOW]
        self.per_trip_specs = [s for s in all_specs if s.tier == PollTier.PER_TRIP]

        self._last_polled: dict[str, float] = {}
        self._med_cursor = 0
        self._slow_cursor = 0
        self._multi_pid_failed = False

    def poll_cycle(self) -> list[SamplePoint]:
        """Execute one fast-tier cycle plus at most one due medium and one due slow PID."""
        samples: list[SamplePoint] = []
        now = self._time_fn()

        # 1. Fast tier (pack Mode 01 fast PIDs into chunks of <=6 when multi_pid is active)
        fast_m01 = [s for s in self.fast_specs if s.mode == 1 and s.pid is not None]
        fast_other = [s for s in self.fast_specs if s.mode != 1]

        if self.multi_pid and not self._multi_pid_failed and len(fast_m01) > 1:
            for idx in range(0, len(fast_m01), 6):
                chunk = fast_m01[idx : idx + 6]
                pids = [s.pid for s in chunk if s.pid is not None]
                decoded = self.elm.query_mode01_pids(pids)
                ts = self._time_fn()
                if not decoded and len(pids) > 1:
                    # Fallback to single-PID queries if adapter/ECU rejects multi-PID
                    logger.info("Multi-PID query returned empty; falling back to single-PID polling")
                    self._multi_pid_failed = True
                    for s in chunk:
                        samples.extend(self._poll_single(s))
                else:
                    for name, val in decoded.items():
                        samples.append(SamplePoint(t=ts, pid=name, value=val))
        else:
            for s in fast_m01:
                samples.extend(self._poll_single(s))

        for s in fast_other:
            samples.extend(self._poll_single(s))

        # 2. Due medium tier (at most 1 per fast cycle to keep fast loop responsive)
        now = self._time_fn()
        due_med = self._next_due(self.medium_specs, now, self.medium_interval_s, kind="med")
        if due_med is not None:
            samples.extend(self._poll_single(due_med))

        # 3. Due slow tier (at most 1 per fast cycle)
        now = self._time_fn()
        due_slow = self._next_due(self.slow_specs, now, self.slow_interval_s, kind="slow")
        if due_slow is not None:
            samples.extend(self._poll_single(due_slow))

        return samples

    def poll_per_trip(self) -> dict[str, float]:
        """Query once-per-trip PIDs (e.g. 0131 distance since clear, 0121 MIL distance, 01A6)."""
        out: dict[str, float] = {}
        for spec in self.per_trip_specs:
            try:
                res = self.elm.query_code(spec.code)
                out.update(res)
            except TransportError as exc:
                logger.debug("Per-trip PID %s query failed: %s", spec.code, exc)
                continue
        return out

    def _poll_single(self, spec: PIDSpec) -> list[SamplePoint]:
        decoded = self.elm.query_code(spec.code)
        ts = self._time_fn()
        self._last_polled[spec.code] = ts
        return [SamplePoint(t=ts, pid=k, value=v) for k, v in decoded.items()]

    def _next_due(
        self,
        specs: list[PIDSpec],
        now: float,
        interval_s: float,
        kind: str,
    ) -> PIDSpec | None:
        if not specs:
            return None
        n = len(specs)
        start = self._med_cursor if kind == "med" else self._slow_cursor
        for offset in range(n):
            idx = (start + offset) % n
            spec = specs[idx]
            last = self._last_polled.get(spec.code)
            if last is None or (now - last) >= interval_s:
                if kind == "med":
                    self._med_cursor = (idx + 1) % n
                else:
                    self._slow_cursor = (idx + 1) % n
                return spec
        return None


def custom_specs_from_capabilities(capabilities: dict[str, Any] | None) -> list[PIDSpec]:
    """Build custom Mode 22 PIDSpecs discovered during Phase 0 probe, if any."""
    if not capabilities:
        return []
    specs: list[PIDSpec] = []
    for entry in capabilities.get("custom_pids", []):
        code = str(entry.get("code", "")).upper()
        if not code.startswith("22") or code in PID_BY_CODE:
            continue
        pid_num = int(code[2:], 16)
        scale = float(entry.get("scale", 1.0))
        offset = float(entry.get("offset", 0.0))
        bytes_len = int(entry.get("bytes_len", 2))
        tier = PollTier(entry.get("tier", "medium"))

        def _make_decoder(blen: int, sc: float, off: float) -> Callable[[bytes], float]:
            if blen == 1:
                return lambda b: round(b[0] * sc + off, 3)
            return lambda b: round(((b[0] << 8) | b[1]) * sc + off, 3)

        specs.append(
            PIDSpec(
                code=code,
                mode=22,
                pid=pid_num,
                name=str(entry["name"]),
                description=str(entry.get("description", code)),
                unit=str(entry.get("unit", "")),
                bytes_len=bytes_len,
                tier=tier,
                decoder=_make_decoder(bytes_len, scale, offset),
            )
        )
    return specs
