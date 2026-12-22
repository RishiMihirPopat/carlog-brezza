"""CSV and JSON export of trips, raw samples, behaviour events, health snapshots, and fill-ups."""

from __future__ import annotations

import csv
import json
from pathlib import Path
import sqlite3
from typing import Any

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

    sql = EXPORT_QUERIES[key]
    params: tuple[Any, ...] = ()
    if trip_id is not None and key in {"samples", "events"}:
        sql = sql.replace("ORDER BY", "WHERE trip_id = ? ORDER BY")
        params = (trip_id,)

    cur = conn.execute(sql, params)
    col_names = [desc[0] for desc in cur.description]
    rows = [dict(zip(col_names, r, strict=False)) for r in cur.fetchall()]

    target = Path(out_path)
    target.parent.mkdir(parents=True, exist_ok=True)

    if fmt_norm == "json":
        for row in rows:
            for jcol in ("stats_json", "details_json"):
                if jcol in row and isinstance(row[jcol], str):
                    row[jcol] = json.loads(row[jcol])
        target.write_text(json.dumps(rows, indent=2), encoding="utf-8")
    else:
        with target.open("w", encoding="utf-8", newline="") as f:
            writer = csv.DictWriter(f, fieldnames=col_names)
            writer.writeheader()
            writer.writerows(rows)

    return len(rows)
