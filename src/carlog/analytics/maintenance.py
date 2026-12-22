"""Maintenance interval evaluation using estimated vehicle odometer and calendar days."""

from __future__ import annotations

from datetime import UTC, datetime
from typing import Any


def evaluate_maintenance_schedule(
    items: list[dict[str, Any]],
    current_odo_km: float | None,
    now_dt: datetime | None = None,
) -> list[dict[str, Any]]:
    """Compute remaining km/days and due status ('overdue', 'due_soon', 'ok', 'unknown') per item."""
    ref_now = now_dt or datetime.now(UTC)
    results: list[dict[str, Any]] = []

    for it in items:
        interval_km = float(it["interval_km"]) if it.get("interval_km") is not None else None
        interval_days = int(it["interval_days"]) if it.get("interval_days") is not None else None
        last_km = float(it["last_done_km"]) if it.get("last_done_km") is not None else None
        last_at_str = it.get("last_done_at")

        km_rem: float | None = None
        days_rem: int | None = None

        if interval_km is not None and last_km is not None and current_odo_km is not None:
            km_rem = round((last_km + interval_km) - current_odo_km, 0)

        if interval_days is not None and last_at_str:
            try:
                done_dt = datetime.fromisoformat(str(last_at_str))
                if done_dt.tzinfo is None:
                    done_dt = done_dt.replace(tzinfo=UTC)
                elapsed_days = (ref_now - done_dt).days
                days_rem = interval_days - elapsed_days
            except ValueError:
                days_rem = None

        if km_rem is None and days_rem is None:
            status = "unknown"
        elif (km_rem is not None and km_rem <= 0) or (days_rem is not None and days_rem <= 0):
            status = "overdue"
        elif (km_rem is not None and km_rem <= 1000) or (days_rem is not None and days_rem <= 30):
            status = "due_soon"
        else:
            status = "ok"

        results.append(
            {
                "id": it["id"],
                "item": it["item"],
                "interval_km": interval_km,
                "interval_days": interval_days,
                "last_done_km": last_km,
                "last_done_at": last_at_str,
                "km_remaining": km_rem,
                "days_remaining": days_rem,
                "status": status,
            }
        )

    order = {"overdue": 0, "due_soon": 1, "unknown": 2, "ok": 3}
    results.sort(key=lambda r: (order.get(r["status"], 4), str(r["item"])))
    return results
