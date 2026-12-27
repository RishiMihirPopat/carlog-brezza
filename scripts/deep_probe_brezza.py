"""Deep read-only OBD-II & KWP2000 discovery + live telemetry capture for the 2016 Brezza."""

from __future__ import annotations

import argparse
from datetime import UTC, datetime
import json
from pathlib import Path
import sys
import time

from carlog.analytics import analyze_and_store_trip
from carlog.config import load_config
from carlog.obd.discovery import load_capabilities
from carlog.obd.elm327 import ELM327
from carlog.obd.poller import TieredPoller
from carlog.obd.transport import SerialTransport, TransportError
from carlog.recorder.rawlog import RawLoggingTransport
from carlog.storage.db import open_db
from carlog.storage.repository import Repository, utc_iso


def open_with_retry(
    port: str,
    raw_jsonl: Path,
    baudrate: int = 38400,
    retries: int = 4,
) -> RawLoggingTransport:
    last_err: Exception | None = None
    for attempt in range(1, retries + 1):
        print(f"[{attempt}/{retries}] Opening {port}...", flush=True)
        tr = RawLoggingTransport(SerialTransport(port, baudrate=baudrate, timeout_s=3.5), raw_jsonl)
        try:
            tr.open()
            return tr
        except TransportError as exc:
            last_err = exc
            time.sleep(1.5)
    raise SystemExit(f"Could not open {port} after {retries} attempts: {last_err}")


def safe_cmd(tr: RawLoggingTransport, cmd: str, timeout_s: float = 3.0) -> str:
    try:
        resp = tr.send_command(cmd, timeout_s=timeout_s)
        print(f"  {cmd:<12} -> {resp!r}", flush=True)
        return resp
    except TransportError as exc:
        print(f"  {cmd:<12} -> TIMEOUT/ERR ({exc})", flush=True)
        return f"ERR: {exc}"


def main(argv: list[str] | None = None) -> int:
    cfg = load_config()
    parser = argparse.ArgumentParser(description="Deep read-only KWP2000 probe for 2016 Vitara Brezza.")
    parser.add_argument(
        "--port",
        "-p",
        default=cfg.adapter.port,
        help=f"Serial port or socket:// URL (default from config: {cfg.adapter.port})",
    )
    parser.add_argument(
        "--baudrate",
        type=int,
        default=cfg.adapter.baudrate,
        help=f"Adapter baudrate (default: {cfg.adapter.baudrate})",
    )
    parser.add_argument(
        "--capture-seconds",
        type=float,
        default=12.0,
        help="Live benchmark capture duration in seconds (default: 12.0)",
    )
    args = parser.parse_args(argv)

    stamp = datetime.now(UTC).strftime("%Y%m%d_%H%M%S")
    raw_dir = Path(cfg.storage.raw_log_dir)
    raw_dir.mkdir(parents=True, exist_ok=True)
    probe_jsonl = raw_dir / f"brezza_deep_probe_{stamp}.jsonl"
    probe_summary_path = raw_dir / "brezza_deep_probe_latest.json"

    results: dict[str, object] = {"timestamp_utc": utc_iso(), "port": args.port}

    tr = open_with_retry(args.port, probe_jsonl, baudrate=args.baudrate, retries=4)
    try:
        print("\n=== 1. ELM327 Adapter Identification & KWP2000 Init ===", flush=True)
        adapter_info: dict[str, str] = {}
        for cmd in ("ATZ", "ATE0", "ATL0", "ATS1", "ATI", "AT@1", "ATRV", "ATSP5"):
            adapter_info[cmd] = safe_cmd(tr, cmd, timeout_s=4.0)

        print("\n=== 2. KWP2000 Header & Physical ECU Address Inspection (ATH1) ===", flush=True)
        safe_cmd(tr, "ATH1")
        hdr_0100 = safe_cmd(tr, "0100", timeout_s=6.0)
        hdr_010c = safe_cmd(tr, "010C", timeout_s=3.0)
        proto_dp = safe_cmd(tr, "ATDP")
        proto_dpn = safe_cmd(tr, "ATDPN")
        kwp_kw = safe_cmd(tr, "ATKW")  # KWP2000 key bytes
        adapter_info.update(
            {
                "ATH1_0100": hdr_0100,
                "ATH1_010C": hdr_010c,
                "ATDP": proto_dp,
                "ATDPN": proto_dpn,
                "ATKW": kwp_kw,
            }
        )
        results["adapter_and_bus"] = adapter_info

        # Switch back to compact framing (ATH0, ATS0) for clean fast queries
        safe_cmd(tr, "ATH0")
        safe_cmd(tr, "ATS0")

        print("\n=== 3. Full Mode 01 Bitmaps & All Supported + Extra Candidate PIDs ===", flush=True)
        mode01_raw: dict[str, str] = {}
        for bmp in ("0100", "0120", "0140", "0160", "0180"):
            resp = safe_cmd(tr, bmp, timeout_s=3.0)
            mode01_raw[bmp] = resp
            if "NO DATA" in resp or resp.startswith("ERR"):
                break

        # Query all 19 bitmap-advertised PIDs + high-value optional diesel candidates
        check_pids = (
            "0101", "0104", "0105", "010B", "010C", "010D", "010F", "0110",
            "0111", "011C", "011F", "0121", "0123", "012C", "012D", "012F",
            "0131", "0133", "0141", "0142", "0146", "0149", "014A", "015C", "015E", "01A6",
        )
        for code in check_pids:
            mode01_raw[code] = safe_cmd(tr, code, timeout_s=2.5)
        results["mode01_raw"] = mode01_raw

        print("\n=== 4. Mode 09 (VIN / Calibration ID / ECU Name) & Modes 03/07 DTCs ===", flush=True)
        diag_raw: dict[str, str] = {}
        for cmd in ("0900", "0902", "0904", "0906", "090A", "03", "07"):
            diag_raw[cmd] = safe_cmd(tr, cmd, timeout_s=3.5)
        results["mode09_and_dtcs"] = diag_raw

        print("\n=== 5. Read-Only KWP2000 ECU ID (1A) & Local Data Blocks (21) ===", flush=True)
        # Extract ECU physical address from ATH1_0100 if present (e.g. '86 F1 10 41 00 ...' -> ECU=10, Tester=F1)
        ecu_addr = "10"
        tokens = hdr_0100.replace("\n", " ").split()
        if len(tokens) >= 3 and len(tokens[1]) == 2 and len(tokens[2]) == 2:
            ecu_addr = tokens[2]
        print(f"  Detected KWP2000 Engine ECU address: 0x{ecu_addr}", flush=True)

        kwp_ext: dict[str, str] = {}
        # Physical addressing header to Engine ECU: 81 <ECU> F1 (or 82 for 2-byte request; ELM auto-formats length with C1/81)
        safe_cmd(tr, f"ATSH 81 {ecu_addr} F1")
        for id_code in ("1A80", "1A90", "1A91", "1A92", "1A94", "1A97"):
            r = safe_cmd(tr, id_code, timeout_s=2.5)
            kwp_ext[id_code] = r
            if id_code == "1A80" and ("NO DATA" in r or r.startswith("ERR")):
                # Also try functional header C1 33 F1 once
                safe_cmd(tr, "ATSH C1 33 F1")
                r2 = safe_cmd(tr, "1A80", timeout_s=2.5)
                kwp_ext["1A80_func"] = r2
                if "NO DATA" in r2 or r2.startswith("ERR"):
                    break

        # Test whether KWP Service 21 (ReadDataByLocalIdentifier) responds in default session
        safe_cmd(tr, f"ATSH 81 {ecu_addr} F1")
        r21_test = safe_cmd(tr, "2101", timeout_s=2.5)
        kwp_ext["2101"] = r21_test
        # Positive response starts with '61'; 7F2112 means service 21 IS supported, sub-ID 01 not supported!
        if r21_test.startswith("61") or "7F2112" in r21_test.replace(" ", ""):
            for lid in (
                "2100", "2102", "2103", "2104", "2108", "210A", "210C",
                "2110", "2112", "2114", "2120", "2130", "2131", "2132", "2140", "2180", "21A0",
            ):
                kwp_ext[lid] = safe_cmd(tr, lid, timeout_s=2.0)

        results["kwp2000_extended"] = kwp_ext

        # Restore functional OBD header C1 33 F1 (via ATSP5 + standard defaults) and test adaptive timing
        safe_cmd(tr, "ATD")
        safe_cmd(tr, "ATE0")
        safe_cmd(tr, "ATL0")
        safe_cmd(tr, "ATS0")
        safe_cmd(tr, "ATH0")
        safe_cmd(tr, "ATSP5")
        safe_cmd(tr, "ATAT2")  # Aggressive adaptive timing for faster KWP turnaround

        print("\n=== 6. Speed Benchmark with Adaptive Timing (ATAT2) & Live Capture ===", flush=True)
        elm = ELM327(tr)
        caps = load_capabilities(cfg.storage.capabilities_path)
        if caps and caps.get("supported_mode01_hex"):
            supported = {int(c[2:], 16) for c in caps["supported_mode01_hex"] if len(c) == 4}
        else:
            supported = elm.discover_supported_mode01()

        conn = open_db(cfg.storage.db_path)
        with Repository(conn) as repo:
            vid = repo.ensure_default_vehicle(cfg.vehicle, capabilities=caps)
            poller = TieredPoller(elm=elm, supported_mode01=supported, multi_pid=False)

            tid = repo.start_trip(vid, started_at=utc_iso())
            t0 = time.perf_counter()
            cycles = 0
            all_pts: list[tuple[float, str, float]] = []
            while (time.perf_counter() - t0) < max(1.0, float(args.capture_seconds)):
                pts = poller.poll_cycle()
                cycles += 1
                for p in pts:
                    all_pts.append((p.t, p.pid, p.value))
            elapsed = time.perf_counter() - t0

            repo.insert_samples(tid, all_pts, commit=True)
            repo.finish_trip(tid, ended_at=utc_iso(), status="complete")
            stats = analyze_and_store_trip(tid, cfg, repo)

        hz = round(cycles / max(1e-6, elapsed), 2)
        vps = round(len(all_pts) / max(1e-6, elapsed), 2)
        print(
            f"  Recorded {len(all_pts)} live sensor values across {cycles} cycles in {elapsed:.1f}s "
            f"({hz} fast cycles/s, {vps} values/s) -> trip {tid[:8]}",
            flush=True,
        )
        results["live_capture"] = {
            "trip_id": tid,
            "cycles": cycles,
            "samples_count": len(all_pts),
            "elapsed_s": round(elapsed, 2),
            "fast_cycle_hz": hz,
            "values_per_sec": vps,
            "trip_stats": stats,
        }
    finally:
        tr.close()

    probe_summary_path.write_text(json.dumps(results, indent=2), encoding="utf-8")
    print(f"\nSaved full probe dump to {probe_summary_path} and raw log to {probe_jsonl}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
