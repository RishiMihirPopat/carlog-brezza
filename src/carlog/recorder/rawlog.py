"""Raw ELM327 command/response JSONL capture and deterministic replay transport."""

from __future__ import annotations

import json
import logging
from pathlib import Path
import time
from typing import Any, TextIO

from carlog.obd.transport import Transport, TransportError, clean_elm_text

logger = logging.getLogger(__name__)


class ReplayExhaustedError(TransportError):
    """Raised when a ReplayTransport reaches the end of its recorded JSONL stream."""


class RawLoggingTransport(Transport):
    """Decorator Transport that logs every command and response to a .jsonl file."""

    def __init__(self, inner: Transport, log_path: str | Path) -> None:
        self.inner = inner
        self.log_path = Path(log_path)
        self._fp: TextIO | None = None

    def open(self) -> None:
        self.inner.open()
        if self._fp is None:
            self.log_path.parent.mkdir(parents=True, exist_ok=True)
            self._fp = self.log_path.open("a", encoding="utf-8")

    def close(self) -> None:
        try:
            self.inner.close()
        finally:
            if self._fp is not None:
                self._fp.flush()
                self._fp.close()
                self._fp = None

    @property
    def is_open(self) -> bool:
        return self.inner.is_open

    def now(self) -> float:
        return self.inner.now()

    def send_command(self, cmd: str, timeout_s: float | None = None) -> str:
        t = self.inner.now()
        try:
            resp = self.inner.send_command(cmd, timeout_s=timeout_s)
        except TransportError as exc:
            self._write_record(t, cmd, "", error=str(exc))
            raise
        self._write_record(t, cmd, resp)
        return resp

    def _write_record(
        self,
        t: float,
        cmd: str,
        resp: str,
        error: str | None = None,
    ) -> None:
        if self._fp is None:
            return
        entry: dict[str, object] = {"t": round(t, 4), "cmd": cmd.strip(), "resp": resp}
        if error is not None:
            entry["error"] = error
        self._fp.write(json.dumps(entry) + "\n")
        self._fp.flush()


class ReplayTransport(Transport):
    """Replays a recorded .jsonl ELM327 session deterministically without hardware."""

    def __init__(self, log_path: str | Path) -> None:
        self.log_path = Path(log_path)
        self._records: list[dict[str, Any]] = []
        self._cursor = 0
        self._open = False
        self._current_t: float = 0.0
        self.skipped_malformed_lines: int = 0

    def open(self) -> None:
        if not self.log_path.is_file():
            raise TransportError(f"Replay file not found: {self.log_path}")
        records: list[dict[str, Any]] = []
        skipped = 0
        with self.log_path.open("r", encoding="utf-8", errors="replace") as f:
            for line_no, line in enumerate(f, start=1):
                stripped = line.strip()
                if not stripped:
                    continue
                try:
                    parsed = json.loads(stripped)
                except json.JSONDecodeError as exc:
                    skipped += 1
                    logger.warning(
                        "Skipping malformed/truncated JSONL line %d in %s: %s",
                        line_no,
                        self.log_path.name,
                        exc,
                    )
                    continue
                if not isinstance(parsed, dict):
                    skipped += 1
                    logger.warning(
                        "Skipping non-object JSONL line %d in %s",
                        line_no,
                        self.log_path.name,
                    )
                    continue
                records.append(parsed)
        self._records = records
        self.skipped_malformed_lines = skipped
        self._cursor = 0
        if records:
            self._current_t = float(records[0].get("t", time.time()))
        else:
            self._current_t = time.time()
        self._open = True

    def close(self) -> None:
        self._open = False

    @property
    def is_open(self) -> bool:
        return self._open

    @property
    def remaining(self) -> int:
        return max(0, len(self._records) - self._cursor)

    def now(self) -> float:
        return self._current_t

    def send_command(self, cmd: str, timeout_s: float | None = None) -> str:
        if not self._open:
            raise TransportError("ReplayTransport is not open")
        if self._cursor >= len(self._records):
            raise ReplayExhaustedError("End of replay log reached")

        norm_cmd = cmd.strip().upper().replace(" ", "")
        rec = self._records[self._cursor]
        rec_cmd = str(rec.get("cmd", "")).strip().upper().replace(" ", "")

        # Usually 1-to-1 sequential match; allow small lookahead if an optional probe differs
        if rec_cmd != norm_cmd:
            matched_idx: int | None = None
            for look in range(self._cursor + 1, min(len(self._records), self._cursor + 6)):
                cand_cmd = str(self._records[look].get("cmd", "")).strip().upper().replace(" ", "")
                if cand_cmd == norm_cmd:
                    matched_idx = look
                    break
            if matched_idx is not None:
                self._cursor = matched_idx
                rec = self._records[self._cursor]

        self._cursor += 1
        self._current_t = float(rec.get("t", self._current_t))
        if rec.get("error"):
            raise TransportError(str(rec["error"]))
        raw_resp = str(rec.get("resp", ""))
        return clean_elm_text(raw_resp, echoed_cmd=cmd)
