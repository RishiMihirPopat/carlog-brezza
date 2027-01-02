"""Typed read/write repository over SQLite (stdlib-only so the recorder stays lightweight)."""

from __future__ import annotations

from collections.abc import Iterator, Sequence
from contextlib import contextmanager
from datetime import UTC, datetime
import json
import sqlite3
from typing import Any, Self
import uuid

from carlog.config import VehicleConfig

DEFAULT_BREZZA_MAINTENANCE: tuple[tuple[str, float | None, int | None], ...] = (
    ("Engine oil + oil filter", 10000.0, 365),
    ("Air filter clean / replace", 20000.0, 730),
    ("Diesel fuel filter", 20000.0, 730),
    ("Engine coolant", 40000.0, 730),
    ("Brake & clutch fluid", 40000.0, 730),
    ("EGR & intake inspection (1.3 DDiS)", 50000.0, None),
)


def utc_iso(ts: float | None = None) -> str:
    if ts is None:
        return datetime.now(UTC).isoformat()
    return datetime.fromtimestamp(ts, tz=UTC).isoformat()


def new_id() -> str:
    return str(uuid.uuid4())


def _escape_like_prefix(prefix: str) -> str:
    escaped = prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    return f"{escaped}%"


class Repository:
    """Data access layer for vehicles, trips, samples, events, health, fill-ups, and maintenance."""

    def __init__(self, conn: sqlite3.Connection) -> None:
        self.conn = conn
        self._tx_depth = 0

    def close(self) -> None:
        self.conn.close()

    def __enter__(self) -> Self:
        return self

    def __exit__(self, exc_type: object, exc: object, tb: object) -> None:
        self.close()

    @contextmanager
    def transaction(self) -> Iterator[None]:
        """Group multiple repository writes into a single atomic SQLite transaction."""
        if self._tx_depth == 0:
            self._tx_depth += 1
            try:
                yield
                self.conn.commit()
            except BaseException:
                self.conn.rollback()
                raise
            finally:
                self._tx_depth -= 1
        else:
            self._tx_depth += 1
            try:
                yield
            finally:
                self._tx_depth -= 1

    def _maybe_commit(self) -> None:
        if self._tx_depth == 0:
            self.conn.commit()

    # --- Vehicles ---

    def ensure_default_vehicle(
        self,
        cfg: VehicleConfig,
        vin: str | None = None,
        capabilities: dict[str, Any] | None = None,
    ) -> str:
        with self.transaction():
            row = self.conn.execute(
                "SELECT id, vin, capabilities_json FROM vehicles WHERE name = ? LIMIT 1",
                (cfg.name,),
            ).fetchone()
            now = utc_iso()
            cap_json = json.dumps(capabilities) if capabilities is not None else None

            if row is not None:
                vid = str(row["id"])
                new_vin = vin or row["vin"]
                new_cap = cap_json if cap_json is not None else row["capabilities_json"]
                self.conn.execute(
                    """
                    UPDATE vehicles
                    SET vin = ?, fuel = ?, transmission = ?, engine_cc = ?, tank_litres = ?,
                        capabilities_json = ?, updated_at = ?
                    WHERE id = ?
                    """,
                    (
                        new_vin,
                        cfg.fuel,
                        cfg.transmission,
                        cfg.engine_cc,
                        cfg.tank_litres,
                        new_cap,
                        now,
                        vid,
                    ),
                )
                self.seed_default_maintenance(vid)
                return vid

            vid = new_id()
            self.conn.execute(
                """
                INSERT INTO vehicles(
                    id, name, vin, fuel, transmission, engine_cc, tank_litres,
                    capabilities_json, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    vid,
                    cfg.name,
                    vin,
                    cfg.fuel,
                    cfg.transmission,
                    cfg.engine_cc,
                    cfg.tank_litres,
                    cap_json,
                    now,
                    now,
                ),
            )
            self.seed_default_maintenance(vid)
            return vid

    def get_vehicle(self, vehicle_id: str) -> dict[str, Any] | None:
        row = self.conn.execute("SELECT * FROM vehicles WHERE id = ?", (vehicle_id,)).fetchone()
        return dict(row) if row else None

    # --- Trips & Samples ---

    def start_trip(
        self,
        vehicle_id: str,
        started_at: str,
        odo_start_est: float | None = None,
        ecu_dist_start_km: float | None = None,
    ) -> str:
        tid = new_id()
        now = utc_iso()
        self.conn.execute(
            """
            INSERT INTO trips(
                id, vehicle_id, started_at, ended_at, status, distance_km,
                fuel_l_est, fuel_method, odo_start_est, ecu_dist_start_km,
                ecu_dist_end_km, created_at, updated_at
            ) VALUES (?, ?, ?, NULL, 'active', NULL, NULL, NULL, ?, ?, NULL, ?, ?)
            """,
            (tid, vehicle_id, started_at, odo_start_est, ecu_dist_start_km, now, now),
        )
        self._maybe_commit()
        return tid

    def insert_samples(
        self,
        trip_id: str,
        rows: Sequence[tuple[float, str, float]],
        commit: bool = True,
    ) -> None:
        if not rows:
            return
        self.conn.executemany(
            "INSERT INTO samples(trip_id, t, pid, value) VALUES (?, ?, ?, ?)",
            [(trip_id, t, pid, val) for t, pid, val in rows],
        )
        if commit:
            self._maybe_commit()

    def set_trip_ecu_distance(
        self,
        trip_id: str,
        *,
        start_km: float | None = None,
        end_km: float | None = None,
    ) -> None:
        if start_km is None and end_km is None:
            return
        now = utc_iso()
        self.conn.execute(
            """
            UPDATE trips
            SET ecu_dist_start_km = COALESCE(ecu_dist_start_km, ?),
                ecu_dist_end_km = COALESCE(?, ecu_dist_end_km),
                updated_at = ?
            WHERE id = ?
            """,
            (start_km, end_km, now, trip_id),
        )
        self._maybe_commit()

    def get_latest_trip(self, vehicle_id: str) -> dict[str, Any] | None:
        row = self.conn.execute(
            """
            SELECT * FROM trips
            WHERE vehicle_id = ?
            ORDER BY started_at DESC
            LIMIT 1
            """,
            (vehicle_id,),
        ).fetchone()
        return dict(row) if row is not None else None

    def reopen_trip(self, trip_id: str) -> None:
        now = utc_iso()
        self.conn.execute(
            """
            UPDATE trips
            SET ended_at = NULL, status = 'active', updated_at = ?
            WHERE id = ?
            """,
            (now, trip_id),
        )
        self._maybe_commit()

    def get_trip_max_sample_time(self, trip_id: str) -> float | None:
        row = self.conn.execute(
            "SELECT MAX(t) AS max_t FROM samples WHERE trip_id = ?",
            (trip_id,),
        ).fetchone()
        if row is None or row["max_t"] is None:
            return None
        return float(row["max_t"])

    def merge_trips(
        self,
        target_trip_id: str,
        source_trip_id: str,
        *,
        ended_at: str | None,
        status: str,
    ) -> None:
        """Atomically merge `source_trip_id` into `target_trip_id` while respecting SQLite FKs."""
        now = utc_iso()
        with self.transaction():
            src_row = self.conn.execute(
                "SELECT ecu_dist_start_km, ecu_dist_end_km FROM trips WHERE id = ?",
                (source_trip_id,),
            ).fetchone()
            src_ecu_start = src_row["ecu_dist_start_km"] if src_row is not None else None
            src_ecu_end = src_row["ecu_dist_end_km"] if src_row is not None else None

            self.conn.execute(
                "UPDATE samples SET trip_id = ? WHERE trip_id = ?",
                (target_trip_id, source_trip_id),
            )

            existing_metrics = {
                str(r["metric"])
                for r in self.conn.execute(
                    "SELECT metric FROM health_snapshots WHERE trip_id = ?",
                    (target_trip_id,),
                ).fetchall()
            }
            src_snaps = self.conn.execute(
                "SELECT id, metric FROM health_snapshots WHERE trip_id = ?",
                (source_trip_id,),
            ).fetchall()
            for snap in src_snaps:
                metric = str(snap["metric"])
                if metric in {"resting_battery_v", "crank_min_v"} and metric not in existing_metrics:
                    self.conn.execute(
                        "UPDATE health_snapshots SET trip_id = ?, updated_at = ? WHERE id = ?",
                        (target_trip_id, now, str(snap["id"])),
                    )
                    existing_metrics.add(metric)

            # schema.sql has PRAGMA foreign_keys = ON without ON DELETE CASCADE
            self.conn.execute("DELETE FROM health_snapshots WHERE trip_id = ?", (source_trip_id,))
            self.conn.execute("DELETE FROM events WHERE trip_id = ?", (source_trip_id,))
            self.conn.execute("DELETE FROM trip_stats WHERE trip_id = ?", (source_trip_id,))

            self.conn.execute(
                """
                UPDATE trips
                SET ended_at = ?,
                    status = ?,
                    ecu_dist_start_km = COALESCE(ecu_dist_start_km, ?),
                    ecu_dist_end_km = COALESCE(?, ecu_dist_end_km),
                    updated_at = ?
                WHERE id = ?
                """,
                (ended_at, status, src_ecu_start, src_ecu_end, now, target_trip_id),
            )
            self.conn.execute("DELETE FROM trips WHERE id = ?", (source_trip_id,))

    def finish_trip(
        self,
        trip_id: str,
        ended_at: str,
        status: str = "complete",
        ecu_dist_end_km: float | None = None,
    ) -> None:
        now = utc_iso()
        self.conn.execute(
            """
            UPDATE trips
            SET ended_at = ?, status = ?, ecu_dist_end_km = COALESCE(?, ecu_dist_end_km),
                updated_at = ?
            WHERE id = ?
            """,
            (ended_at, status, ecu_dist_end_km, now, trip_id),
        )
        self._maybe_commit()

    def recover_orphaned_trips(self, vehicle_id: str) -> list[str]:
        """Finalize any trips left in status='active' from a prior crash as 'interrupted'."""
        rows = self.conn.execute(
            """
            SELECT t.id, t.started_at, MAX(s.t) AS last_sample_t
            FROM trips t
            LEFT JOIN samples s ON s.trip_id = t.id
            WHERE t.vehicle_id = ? AND t.status = 'active' AND t.ended_at IS NULL
            GROUP BY t.id
            ORDER BY t.started_at ASC
            """,
            (vehicle_id,),
        ).fetchall()
        if not rows:
            return []
        recovered: list[str] = []
        now = utc_iso()
        with self.transaction():
            for row in rows:
                tid = str(row["id"])
                last_t = row["last_sample_t"]
                ended_at = utc_iso(float(last_t)) if last_t is not None else str(row["started_at"])
                self.conn.execute(
                    """
                    UPDATE trips
                    SET ended_at = ?, status = 'interrupted', updated_at = ?
                    WHERE id = ?
                    """,
                    (ended_at, now, tid),
                )
                recovered.append(tid)
        return recovered

    def update_trip_summary(
        self,
        trip_id: str,
        distance_km: float,
        fuel_l_est: float,
        fuel_method: str,
        odo_start_est: float | None = None,
    ) -> None:
        now = utc_iso()
        self.conn.execute(
            """
            UPDATE trips
            SET distance_km = ?, fuel_l_est = ?, fuel_method = ?,
                odo_start_est = COALESCE(?, odo_start_est), updated_at = ?
            WHERE id = ?
            """,
            (distance_km, fuel_l_est, fuel_method, odo_start_est, now, trip_id),
        )
        self._maybe_commit()

    def list_trips(
        self,
        vehicle_id: str | None = None,
        limit: int | None = None,
        status: str | None = None,
    ) -> list[dict[str, Any]]:
        clauses: list[str] = []
        params: list[Any] = []
        if vehicle_id is not None:
            clauses.append("t.vehicle_id = ?")
            params.append(vehicle_id)
        if status is not None:
            clauses.append("t.status = ?")
            params.append(status)
        where = ("WHERE " + " AND ".join(clauses)) if clauses else ""
        lim_clause = ""
        if limit is not None:
            lim_clause = "LIMIT ?"
            params.append(max(0, int(limit)))
        sql = f"""
            SELECT t.*, ts.stats_json
            FROM trips t
            LEFT JOIN trip_stats ts ON ts.trip_id = t.id
            {where}
            ORDER BY t.started_at DESC
            {lim_clause}
        """
        rows = self.conn.execute(sql, params).fetchall()
        out: list[dict[str, Any]] = []
        for r in rows:
            d = dict(r)
            d["stats"] = json.loads(d["stats_json"]) if d.get("stats_json") else None
            out.append(d)
        return out

    def get_trip(self, trip_id_or_prefix: str) -> dict[str, Any] | None:
        row = self.conn.execute(
            """
            SELECT t.*, ts.stats_json
            FROM trips t
            LEFT JOIN trip_stats ts ON ts.trip_id = t.id
            WHERE t.id = ? OR t.id LIKE ? ESCAPE '\\'
            ORDER BY t.started_at DESC
            LIMIT 1
            """,
            (trip_id_or_prefix, _escape_like_prefix(trip_id_or_prefix)),
        ).fetchone()
        if row is None:
            return None
        d = dict(row)
        d["stats"] = json.loads(d["stats_json"]) if d.get("stats_json") else None
        return d

    def get_trip_samples(self, trip_id: str) -> list[tuple[float, str, float]]:
        rows = self.conn.execute(
            "SELECT t, pid, value FROM samples WHERE trip_id = ? ORDER BY t ASC",
            (trip_id,),
        ).fetchall()
        return [(float(r["t"]), str(r["pid"]), float(r["value"])) for r in rows]

    def get_trip_metric_values(self, trip_id: str, pid: str) -> list[float]:
        rows = self.conn.execute(
            "SELECT value FROM samples WHERE trip_id = ? AND pid = ? ORDER BY t ASC",
            (trip_id, pid),
        ).fetchall()
        return [float(r["value"]) for r in rows]

    # --- Events & Trip Stats ---

    def replace_trip_events(self, trip_id: str, events: Sequence[dict[str, Any]]) -> None:
        now = utc_iso()
        with self.transaction():
            self.conn.execute("DELETE FROM events WHERE trip_id = ?", (trip_id,))
            if events:
                self.conn.executemany(
                    """
                    INSERT INTO events(
                        id, trip_id, t_start, t_end, type, severity, details_json,
                        created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    [
                        (
                            ev.get("id") or new_id(),
                            trip_id,
                            float(ev["t_start"]),
                            float(ev["t_end"]),
                            str(ev["type"]),
                            float(ev.get("severity", 0.0)),
                            json.dumps(ev.get("details") or {}),
                            now,
                            now,
                        )
                        for ev in events
                    ],
                )

    def get_trip_events(self, trip_id: str) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT * FROM events WHERE trip_id = ? ORDER BY t_start ASC",
            (trip_id,),
        ).fetchall()
        out: list[dict[str, Any]] = []
        for r in rows:
            d = dict(r)
            d["details"] = json.loads(d["details_json"]) if d.get("details_json") else {}
            out.append(d)
        return out

    def save_trip_stats(
        self,
        trip_id: str,
        stats: dict[str, Any],
        algo_version: int = 1,
    ) -> None:
        now = utc_iso()
        self.conn.execute(
            """
            INSERT OR REPLACE INTO trip_stats(trip_id, stats_json, algo_version, updated_at)
            VALUES (?, ?, ?, ?)
            """,
            (trip_id, json.dumps(stats), algo_version, now),
        )
        self._maybe_commit()

    def get_trip_stats(self, trip_id: str) -> dict[str, Any] | None:
        row = self.conn.execute(
            "SELECT stats_json FROM trip_stats WHERE trip_id = ?",
            (trip_id,),
        ).fetchone()
        return json.loads(row["stats_json"]) if row else None

    # --- Health Snapshots & DTCs ---

    def replace_trip_health_snapshots(
        self,
        vehicle_id: str,
        trip_id: str,
        t_iso: str,
        metrics: dict[str, float],
    ) -> None:
        now = utc_iso()
        with self.transaction():
            self.conn.execute("DELETE FROM health_snapshots WHERE trip_id = ?", (trip_id,))
            if metrics:
                self.conn.executemany(
                    """
                    INSERT INTO health_snapshots(
                        id, vehicle_id, trip_id, t, metric, value, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    [
                        (new_id(), vehicle_id, trip_id, t_iso, metric, float(val), now, now)
                        for metric, val in metrics.items()
                    ],
                )

    def add_health_snapshot(
        self,
        vehicle_id: str,
        t_iso: str,
        metric: str,
        value: float,
        trip_id: str | None = None,
    ) -> str:
        sid = new_id()
        now = utc_iso()
        self.conn.execute(
            """
            INSERT INTO health_snapshots(
                id, vehicle_id, trip_id, t, metric, value, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (sid, vehicle_id, trip_id, t_iso, metric, float(value), now, now),
        )
        self._maybe_commit()
        return sid

    def list_health_snapshots(
        self,
        vehicle_id: str,
        metric: str | None = None,
        limit: int | None = None,
    ) -> list[dict[str, Any]]:
        params: list[Any] = [vehicle_id]
        metric_clause = ""
        if metric is not None:
            metric_clause = "AND metric = ?"
            params.append(metric)
        lim_clause = ""
        if limit is not None:
            lim_clause = "LIMIT ?"
            params.append(max(0, int(limit)))
        rows = self.conn.execute(
            f"""
            SELECT * FROM health_snapshots
            WHERE vehicle_id = ? {metric_clause}
            ORDER BY t ASC
            {lim_clause}
            """,
            params,
        ).fetchall()
        return [dict(r) for r in rows]

    def get_trip_health_snapshots(self, trip_id: str) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT * FROM health_snapshots WHERE trip_id = ? ORDER BY t ASC",
            (trip_id,),
        ).fetchall()
        return [dict(r) for r in rows]

    def upsert_dtc(
        self,
        vehicle_id: str,
        code: str,
        kind: str,
        seen_at: str,
        freeze_frame: dict[str, Any] | None = None,
    ) -> bool:
        """Record an active DTC. Returns True if this is a newly seen active code."""
        existing = self.conn.execute(
            """
            SELECT id, freeze_frame_json FROM dtc_log
            WHERE vehicle_id = ? AND code = ? AND kind = ? AND cleared_at IS NULL
            LIMIT 1
            """,
            (vehicle_id, code, kind),
        ).fetchone()
        now = utc_iso()
        ff_json = json.dumps(freeze_frame) if freeze_frame else None
        if existing is not None:
            self.conn.execute(
                """
                UPDATE dtc_log
                SET last_seen = ?, freeze_frame_json = COALESCE(?, freeze_frame_json),
                    updated_at = ?
                WHERE id = ?
                """,
                (seen_at, ff_json, now, existing["id"]),
            )
            self._maybe_commit()
            return False

        self.conn.execute(
            """
            INSERT INTO dtc_log(
                id, vehicle_id, code, kind, first_seen, last_seen,
                cleared_at, freeze_frame_json, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?, ?)
            """,
            (new_id(), vehicle_id, code, kind, seen_at, seen_at, ff_json, now, now),
        )
        self._maybe_commit()
        return True

    def mark_all_dtcs_cleared(self, vehicle_id: str, cleared_at: str) -> int:
        now = utc_iso()
        cur = self.conn.execute(
            """
            UPDATE dtc_log
            SET cleared_at = ?, updated_at = ?
            WHERE vehicle_id = ? AND cleared_at IS NULL
            """,
            (cleared_at, now, vehicle_id),
        )
        self._maybe_commit()
        return cur.rowcount

    def list_dtcs(self, vehicle_id: str, active_only: bool = False) -> list[dict[str, Any]]:
        clause = "AND cleared_at IS NULL" if active_only else ""
        rows = self.conn.execute(
            f"""
            SELECT * FROM dtc_log
            WHERE vehicle_id = ? {clause}
            ORDER BY last_seen DESC
            """,
            (vehicle_id,),
        ).fetchall()
        out: list[dict[str, Any]] = []
        for r in rows:
            d = dict(r)
            d["freeze_frame"] = (
                json.loads(d["freeze_frame_json"]) if d.get("freeze_frame_json") else None
            )
            out.append(d)
        return out

    # --- Odometer & Fill-ups ---

    def add_odometer_reading(
        self,
        vehicle_id: str,
        t_iso: str,
        odometer_km: float,
        ecu_distance_km: float | None = None,
    ) -> str:
        oid = new_id()
        now = utc_iso()
        self.conn.execute(
            """
            INSERT INTO odometer_readings(
                id, vehicle_id, t, odometer_km, ecu_distance_km, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            """,
            (oid, vehicle_id, t_iso, float(odometer_km), ecu_distance_km, now, now),
        )
        self._maybe_commit()
        return oid

    def list_odometer_readings(self, vehicle_id: str) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT * FROM odometer_readings WHERE vehicle_id = ? ORDER BY t ASC",
            (vehicle_id,),
        ).fetchall()
        return [dict(r) for r in rows]

    def add_fillup(
        self,
        vehicle_id: str,
        t_iso: str,
        litres: float,
        price_per_litre: float,
        odometer_km: float | None = None,
        odometer_source: str = "estimated",
        amount: float | None = None,
        full_tank: bool = False,
        status: str = "confirmed",
        source: str = "manual",
        fuel_level_before: float | None = None,
        fuel_level_after: float | None = None,
        notes: str | None = None,
    ) -> str:
        fid = new_id()
        now = utc_iso()
        calc_amount = amount if amount is not None else round(litres * price_per_litre, 2)
        self.conn.execute(
            """
            INSERT INTO fillups(
                id, vehicle_id, t, odometer_km, odometer_source, litres, amount,
                price_per_litre, full_tank, status, source, fuel_level_before,
                fuel_level_after, notes, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                fid,
                vehicle_id,
                t_iso,
                odometer_km,
                odometer_source,
                float(litres),
                calc_amount,
                float(price_per_litre),
                1 if full_tank else 0,
                status,
                source,
                fuel_level_before,
                fuel_level_after,
                notes,
                now,
                now,
            ),
        )
        self._maybe_commit()
        return fid

    def update_fillup(
        self,
        fillup_id_or_prefix: str,
        *,
        litres: float | None = None,
        amount: float | None = None,
        price_per_litre: float | None = None,
        odometer_km: float | None = None,
        odometer_source: str | None = None,
        full_tank: bool | None = None,
        status: str | None = None,
        notes: str | None = None,
    ) -> dict[str, Any] | None:
        row = self.conn.execute(
            "SELECT * FROM fillups WHERE id = ? OR id LIKE ? ESCAPE '\\' ORDER BY t DESC LIMIT 1",
            (fillup_id_or_prefix, _escape_like_prefix(fillup_id_or_prefix)),
        ).fetchone()
        if row is None:
            return None
        cur = dict(row)
        new_price = price_per_litre if price_per_litre is not None else float(cur["price_per_litre"])
        if litres is not None:
            new_litres = litres
            new_amount = amount if amount is not None else round(new_litres * new_price, 2)
        elif amount is not None:
            new_amount = amount
            new_litres = round(new_amount / new_price, 2) if new_price > 0 else float(cur["litres"])
        else:
            new_litres = float(cur["litres"])
            new_amount = float(cur["amount"]) if cur["amount"] is not None else round(new_litres * new_price, 2)

        new_odo = odometer_km if odometer_km is not None else cur["odometer_km"]
        new_odo_src = odometer_source if odometer_source is not None else cur["odometer_source"]
        new_full = (1 if full_tank else 0) if full_tank is not None else int(cur["full_tank"])
        new_status = status if status is not None else cur["status"]
        new_notes = notes if notes is not None else cur["notes"]
        now = utc_iso()

        self.conn.execute(
            """
            UPDATE fillups
            SET litres = ?, amount = ?, price_per_litre = ?, odometer_km = ?,
                odometer_source = ?, full_tank = ?, status = ?, notes = ?, updated_at = ?
            WHERE id = ?
            """,
            (
                new_litres,
                new_amount,
                new_price,
                new_odo,
                new_odo_src,
                new_full,
                new_status,
                new_notes,
                now,
                cur["id"],
            ),
        )
        self._maybe_commit()
        updated = self.conn.execute("SELECT * FROM fillups WHERE id = ?", (cur["id"],)).fetchone()
        return dict(updated) if updated else None

    def list_fillups(
        self,
        vehicle_id: str,
        status: str | None = None,
    ) -> list[dict[str, Any]]:
        params: list[Any] = [vehicle_id]
        clause = ""
        if status is not None:
            clause = "AND status = ?"
            params.append(status)
        rows = self.conn.execute(
            f"SELECT * FROM fillups WHERE vehicle_id = ? {clause} ORDER BY t ASC",
            params,
        ).fetchall()
        return [dict(r) for r in rows]

    # --- Maintenance ---

    def seed_default_maintenance(self, vehicle_id: str) -> None:
        row = self.conn.execute(
            "SELECT COUNT(*) AS c FROM maintenance WHERE vehicle_id = ?",
            (vehicle_id,),
        ).fetchone()
        count = int(row["c"]) if row is not None else 0
        if count > 0:
            return
        now = utc_iso()
        with self.transaction():
            self.conn.executemany(
                """
                INSERT INTO maintenance(
                    id, vehicle_id, item, interval_km, interval_days,
                    last_done_km, last_done_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, NULL, NULL, ?, ?)
                """,
                [
                    (new_id(), vehicle_id, item, interval_km, interval_days, now, now)
                    for item, interval_km, interval_days in DEFAULT_BREZZA_MAINTENANCE
                ],
            )

    def list_maintenance(self, vehicle_id: str) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT * FROM maintenance WHERE vehicle_id = ? ORDER BY item ASC",
            (vehicle_id,),
        ).fetchall()
        return [dict(r) for r in rows]

    def record_maintenance_done(
        self,
        vehicle_id: str,
        item: str,
        done_km: float | None,
        done_at: str,
        interval_km: float | None = None,
        interval_days: int | None = None,
    ) -> str:
        existing = self.conn.execute(
            "SELECT id, interval_km, interval_days FROM maintenance WHERE vehicle_id = ? AND LOWER(item) = LOWER(?) LIMIT 1",
            (vehicle_id, item.strip()),
        ).fetchone()
        now = utc_iso()
        if existing is not None:
            mid = str(existing["id"])
            self.conn.execute(
                """
                UPDATE maintenance
                SET last_done_km = ?, last_done_at = ?,
                    interval_km = COALESCE(?, interval_km),
                    interval_days = COALESCE(?, interval_days),
                    updated_at = ?
                WHERE id = ?
                """,
                (done_km, done_at, interval_km, interval_days, now, mid),
            )
            self._maybe_commit()
            return mid

        mid = new_id()
        self.conn.execute(
            """
            INSERT INTO maintenance(
                id, vehicle_id, item, interval_km, interval_days,
                last_done_km, last_done_at, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                mid,
                vehicle_id,
                item.strip(),
                interval_km,
                interval_days,
                done_km,
                done_at,
                now,
                now,
            ),
        )
        self._maybe_commit()
        return mid
