"""Serial and socket transport for ELM327 adapters."""

from __future__ import annotations

from abc import ABC, abstractmethod
import time
from typing import Protocol, Self, cast

import serial


class _SerialPort(Protocol):
    is_open: bool

    @property
    def in_waiting(self) -> int: ...
    def reset_input_buffer(self) -> None: ...
    def write(self, data: bytes) -> int | None: ...
    def flush(self) -> None: ...
    def read(self, size: int = 1) -> bytes: ...
    def close(self) -> None: ...


class TransportError(Exception):
    """Base exception for adapter transport errors."""


class TransportTimeoutError(TransportError):
    """Raised when the ELM327 does not return a '>' prompt before timeout."""


class Transport(ABC):
    """Abstract byte/command transport to an ELM327-compatible adapter."""

    @abstractmethod
    def open(self) -> None:
        """Open the underlying connection."""

    @abstractmethod
    def close(self) -> None:
        """Close the underlying connection."""

    @property
    @abstractmethod
    def is_open(self) -> bool:
        """Return True if transport is currently open."""

    @abstractmethod
    def send_command(self, cmd: str, timeout_s: float | None = None) -> str:
        """Send an AT or OBD hex command and read response up to '>' prompt."""

    def now(self) -> float:
        """Return current epoch timestamp (overridden by ReplayTransport)."""
        return time.time()

    def __enter__(self) -> Self:
        if not self.is_open:
            self.open()
        return self

    def __exit__(self, exc_type: object, exc: object, tb: object) -> None:
        self.close()


class SerialTransport(Transport):
    """pyserial transport supporting COM ports and socket:// URLs."""

    def __init__(
        self,
        port: str,
        baudrate: int = 38400,
        timeout_s: float = 2.0,
    ) -> None:
        self.port = port
        self.baudrate = baudrate
        self.timeout_s = timeout_s
        self._ser: _SerialPort | None = None

    def open(self) -> None:
        if self._ser is not None and self._ser.is_open:
            return
        try:
            self._ser = cast(
                _SerialPort,
                serial.serial_for_url(
                    self.port,
                    baudrate=self.baudrate,
                    timeout=0.05,
                    write_timeout=self.timeout_s,
                ),
            )
        except (serial.SerialException, OSError) as exc:
            raise TransportError(f"Failed to open {self.port}: {exc}") from exc

    def close(self) -> None:
        if self._ser is not None:
            try:
                self._ser.close()
            except (serial.SerialException, OSError):
                pass
            finally:
                self._ser = None

    @property
    def is_open(self) -> bool:
        return self._ser is not None and bool(self._ser.is_open)

    MAX_RESPONSE_BYTES = 16_384

    def send_command(self, cmd: str, timeout_s: float | None = None) -> str:
        if self._ser is None or not self._ser.is_open:
            raise TransportError("Transport is not open")

        effective_timeout = self.timeout_s if timeout_s is None else timeout_s
        try:
            payload = (cmd.strip() + "\r").encode("ascii")
        except UnicodeEncodeError as exc:
            raise TransportError(f"Non-ASCII command rejected: {cmd!r}") from exc

        try:
            if self._ser.in_waiting:
                self._ser.reset_input_buffer()
            self._ser.write(payload)
            self._ser.flush()
        except (serial.SerialException, OSError) as exc:
            self.close()
            raise TransportError(f"Write failed on {self.port}: {exc}") from exc

        buf = bytearray()
        deadline = time.monotonic() + effective_timeout
        try:
            while time.monotonic() < deadline:
                waiting = self._ser.in_waiting
                remaining_cap = self.MAX_RESPONSE_BYTES - len(buf)
                if remaining_cap <= 0:
                    raise TransportError(
                        f"Response exceeded {self.MAX_RESPONSE_BYTES} bytes on {self.port} for {cmd!r}"
                    )
                read_n = min(waiting if waiting > 0 else 1, remaining_cap)
                chunk = self._ser.read(read_n)
                if chunk:
                    buf.extend(chunk)
                    if b">" in chunk:
                        break
        except (serial.SerialException, OSError) as exc:
            self.close()
            raise TransportError(f"Read failed on {self.port}: {exc}") from exc

        if b">" not in buf:
            raise TransportTimeoutError(
                f"Timed out after {effective_timeout:.1f}s waiting for '>' on command {cmd!r}"
            )

        return clean_elm_text(buf.decode("ascii", errors="ignore"), echoed_cmd=cmd)


def clean_elm_text(raw: str, echoed_cmd: str | None = None) -> str:
    """Normalize raw ELM327 text by stripping nulls, prompt, and optional command echo."""
    cleaned = raw.replace("\x00", "").replace("\r\n", "\n").replace("\r", "\n")
    if ">" in cleaned:
        cleaned = cleaned.split(">", 1)[0]
    lines = [line.strip() for line in cleaned.split("\n") if line.strip()]
    if echoed_cmd and lines:
        norm_cmd = echoed_cmd.strip().upper().replace(" ", "")
        first_norm = lines[0].upper().replace(" ", "")
        if first_norm == norm_cmd:
            lines = lines[1:]
    return "\n".join(lines)
