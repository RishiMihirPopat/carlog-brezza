"""CSV and JSON export of trips, raw samples, behaviour events, health snapshots, and fill-ups."""

from __future__ import annotations

import csv
import json
import os
from pathlib import Path
import sqlite3
import tempfile
from typing import Any

_CSV_FORMULA_PREFIXES = ("=", "+", "-", "@", "\t", "\r")
_CSV_STRIPPED_FORMULA_PREFIXES = ("=", "+", "-", "@")

EXPORT_QUERIES: dict[str, str] = {
    "trips": """
        SELECT t.id, t.vehicle_id, t.started_at, t.ended_at, t.status,
               t.distance_km, t.fuel_l_est, t.fuel_method, t.odo_start_est,
               t.ecu_dist_start_km, t.ecu_dist_end_km, ts.stats_json
        FROM trips t
        LEFT JOIN trip_stats ts ON ts.trip_id = t.id
        ORDER BY t.started_at ASC
    """,
    "samples": """
        SELECT trip_id, t, pid, value
        FROM samples
        ORDER BY t ASC
    """,
    "events": """
        SELECT id, trip_id, t_start, t_end, type, severity, details_json, created_at
        FROM events
        ORDER BY t_start ASC
    """,
    "health": """
        SELECT id, vehicle_id, trip_id, t, metric, value, created_at
        FROM health_snapshots
        ORDER BY t ASC
    """,
    "fillups": """
        SELECT id, vehicle_id, t, odometer_km, odometer_source, litres, amount,
               price_per_litre, full_tank, status, source, notes
        FROM fillups
        ORDER BY t ASC
    """,
}

EXPORT_TRIP_FILTERED_QUERIES: dict[str, str] = {
    "samples": """
        SELECT trip_id, t, pid, value
        FROM samples
        WHERE trip_id = ?
        ORDER BY t ASC
    """,
    "events": """
        SELECT id, trip_id, t_start, t_end, type, severity, details_json, created_at
        FROM events
        WHERE trip_id = ?
        ORDER BY t_start ASC
    """,
}


def sanitize_csv_value(value: Any) -> Any:
    """Neutralize spreadsheet formula injection in string CSV cells without altering numbers."""
    if not isinstance(value, str) or not value:
        return value
    if value.startswith(_CSV_FORMULA_PREFIXES) or value.lstrip(" \t\r\n").startswith(
        _CSV_STRIPPED_FORMULA_PREFIXES
    ):
        return "'" + value
    return value


def export_dataset(
    conn: sqlite3.Connection,
    what: str,
    fmt: str,
    out_path: str | Path,
    trip_id: str | None = None,
) -> int:
    """Export `what` ('trips' | 'samples' | 'events' | 'health' | 'fillups') to CSV or JSON."""
    key = what.lower()
    if key not in EXPORT_QUERIES:
        raise ValueError(f"Unsupported export target {what!r}. Choose from {tuple(EXPORT_QUERIES)}")

    fmt_norm = fmt.lower()
    if fmt_norm not in {"csv", "json"}:
        raise ValueError("Format must be 'csv' or 'json'")

    if trip_id is not None and key in EXPORT_TRIP_FILTERED_QUERIES:
        sql = EXPORT_TRIP_FILTERED_QUERIES[key]
        params: tuple[Any, ...] = (trip_id,)
    else:
        sql = EXPORT_QUERIES[key]
        params = ()

    cur = conn.execute(sql, params)
    col_names = [desc[0] for desc in cur.description]
    rows = [dict(zip(col_names, r, strict=False)) for r in cur.fetchall()]

    target = Path(out_path)
    target.parent.mkdir(parents=True, exist_ok=True)

    fd, tmp_name = tempfile.mkstemp(dir=target.parent, prefix=f".{target.name}.", suffix=".tmp")
    tmp_path = Path(tmp_name)
    try:
        if fmt_norm == "json":
            for row in rows:
                for jcol in ("stats_json", "details_json"):
                    if jcol in row and isinstance(row[jcol], str):
                        row[jcol] = json.loads(row[jcol])
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(rows, f, indent=2)
        else:
            with os.fdopen(fd, "w", encoding="utf-8", newline="") as f:
                writer = csv.DictWriter(f, fieldnames=col_names)
                writer.writeheader()
                for row in rows:
                    writer.writerow({k: sanitize_csv_value(v) for k, v in row.items()})
        os.replace(tmp_path, target)
    except BaseException:
        tmp_path.unlink(missing_ok=True)
        raise

    return len(rows)
