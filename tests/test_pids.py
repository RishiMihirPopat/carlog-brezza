"""Unit tests for OBD-II PID decoding formulas, ATRV voltage parsing, and bitmaps."""

from __future__ import annotations

import pytest

from carlog.obd.pids import PID_BY_CODE, parse_atrv_voltage, parse_supported_bitmap


def test_standard_pid_decoders() -> None:
    # 0104 Calculated load: 128 * 100 / 255 = 50.2%
    assert PID_BY_CODE["0104"].decoder(bytes([128])) == pytest.approx(50.2, abs=0.05)

    # 0105 Coolant temp: 125 - 40 = 85 C
    assert PID_BY_CODE["0105"].decoder(bytes([125])) == 85.0
    assert PID_BY_CODE["0105"].decoder(bytes([25])) == -15.0

    # 010B MAP: 185 kPa
    assert PID_BY_CODE["010B"].decoder(bytes([185])) == 185.0

    # 010C RPM: (0x1A * 256 + 0xF8) / 4 = 6904 / 4 = 1726.0 rpm
    assert PID_BY_CODE["010C"].decoder(bytes.fromhex("1AF8")) == 1726.0

    # 010D Speed: 0x50 = 80 km/h
    assert PID_BY_CODE["010D"].decoder(bytes.fromhex("50")) == 80.0

    # 0110 MAF: 0x04B0 = 1200 -> 12.00 g/s
    assert PID_BY_CODE["0110"].decoder(bytes.fromhex("04B0")) == 12.0

    # 0123 Diesel rail pressure: 0x0B86 = 2950 -> 29500 kPa (~295 bar)
    assert PID_BY_CODE["0123"].decoder(bytes.fromhex("0B86")) == 29500.0

    # 012D EGR error: 128 -> 0%, 192 -> +50%
    assert PID_BY_CODE["012D"].decoder(bytes([128])) == 0.0
    assert PID_BY_CODE["012D"].decoder(bytes([192])) == 50.0

    # 012F Fuel level: 255 -> 100%
    assert PID_BY_CODE["012F"].decoder(bytes([255])) == 100.0

    # 0131 Distance since codes cleared: 0x1000 = 4096 km
    assert PID_BY_CODE["0131"].decoder(bytes.fromhex("1000")) == 4096.0

    # 0142 Control module voltage: 14250 -> 14.25 V
    assert PID_BY_CODE["0142"].decoder(bytes.fromhex("37AA")) == 14.25

    # 015E Fuel rate: 100 * 0.05 = 5.0 L/h
    assert PID_BY_CODE["015E"].decoder(bytes.fromhex("0064")) == 5.0

    # 01A6 Odometer: 612345 / 10 = 61234.5 km
    assert PID_BY_CODE["01A6"].decoder((612345).to_bytes(4, "big")) == 61234.5


def test_parse_atrv_voltage() -> None:
    assert parse_atrv_voltage("12.6V") == 12.6
    assert parse_atrv_voltage("14.18v\n") == 14.18
    assert parse_atrv_voltage("NO DATA") is None
    assert parse_atrv_voltage("?") is None


def test_parse_supported_bitmap() -> None:
    # Bit 31 (0x80000000) -> PID 0x01; Bit 0 (0x00000001) -> PID 0x20
    # 0xBE1FA813 is a standard SAE example bitmap:
    # Byte 0 = 0xBE = 1011_1110 -> PIDs 01, 03, 04, 05, 06, 07
    # Byte 3 = 0x13 = 0001_0011 -> PIDs 1C, 1F, 20
    supported = parse_supported_bitmap(0x00, bytes.fromhex("BE1FA813"))
    assert {0x01, 0x03, 0x04, 0x05, 0x06, 0x07, 0x0C, 0x0D, 0x1F, 0x20}.issubset(supported)
    assert 0x02 not in supported

    # Base 0x20 with MSB + LSB set -> 0x21 and 0x40
    sup_20 = parse_supported_bitmap(0x20, bytes.fromhex("80000001"))
    assert sup_20 == {0x21, 0x40}
