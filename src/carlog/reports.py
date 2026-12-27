"""Rich terminal tables and formatted reports for trips, period roll-ups, health, and fill-ups."""

from __future__ import annotations

from collections import defaultdict
from collections.abc import Mapping
from datetime import UTC, datetime
from typing import Any

from rich.console import Console
from rich.markup import escape
from rich.panel import Panel
from rich.table import Table

from carlog.analytics.fuel import summarize_fillup_mileage
from carlog.analytics.health import HealthAlert
from carlog.obd.discovery import CapabilitiesReport
from carlog.obd.dtc import ReadinessReport, describe_dtc


def format_duration(seconds: float | None) -> str:
    if not seconds or seconds <= 0:
        return "0m 00s"
    total = round(seconds)
    h, rem = divmod(total, 3600)
    m, s = divmod(rem, 60)
    if h > 0:
        return f"{h}h {m:02d}m"
    return f"{m}m {s:02d}s"


def render_probe_report(console: Console, rep: CapabilitiesReport) -> None:
    lines = [
        f"[bold]Adapter:[/bold] {escape(str(rep.adapter_id))}",
        f"[bold]Protocol:[/bold] {escape(str(rep.protocol))} ({escape(str(rep.protocol_num))})",
        f"[bold]Battery (ATRV):[/bold] {rep.battery_v:.2f} V" if rep.battery_v is not None else "[bold]Battery:[/bold] N/A",
        f"[bold]VIN:[/bold] {escape(rep.vin) if rep.vin else 'Not reported'}",
        f"[bold]Diesel (Compression Ignition):[/bold] {rep.compression_ignition}",
        f"[bold]Check-Engine Light (MIL):[/bold] {'ON' if rep.mil_on else 'OFF'}",
        f"[bold]Single-PID throughput:[/bold] {rep.single_pid_qps:.1f} queries/s",
        (
            f"[bold]Multi-PID CAN packing:[/bold] Supported ({rep.multi_pid_effective_vps:.1f} values/s)"
            if rep.multi_pid_supported
            else "[bold]Multi-PID CAN packing:[/bold] Not supported (using single-PID fallback)"
        ),
        f"[bold]Supported Mode 01 PIDs ({len(rep.supported_mode01_hex)}):[/bold] {escape(', '.join(rep.supported_mode01_hex) or 'None')}",
        f"[bold]Tracked metrics ({len(rep.supported_metrics)}):[/bold] {escape(', '.join(rep.supported_metrics) or 'None')}",
    ]
    if rep.custom_pids:
        custom_names = ", ".join(
            f"{escape(str(c['code']))} ({escape(str(c['name']))})" for c in rep.custom_pids
        )
        lines.append(f"[bold green]Custom Mode 22 PIDs responding:[/bold green] {custom_names}")
    else:
        lines.append("[dim]Custom Mode 22 PIDs: none responded on default candidates[/dim]")

    console.print(Panel("\n".join(lines), title="Phase 0 Capability Scan", border_style="cyan"))


def render_trips_table(console: Console, trips: list[dict[str, Any]], currency: str = "INR") -> None:
    if not trips:
        console.print("[yellow]No trips recorded yet.[/yellow]")
        return

    sym = "₹" if currency.upper() == "INR" else f"{escape(currency)} "
    tbl = Table(title=f"Recent Trips ({len(trips)})")
    tbl.add_column("ID", style="cyan", no_wrap=True)
    tbl.add_column("Started (UTC)", no_wrap=True)
    tbl.add_column("Status", no_wrap=True)
    tbl.add_column("Duration", justify="right", no_wrap=True)
    tbl.add_column("km", justify="right", no_wrap=True)
    tbl.add_column("Type", min_width=7, no_wrap=True)
    tbl.add_column("Fuel", justify="right", no_wrap=True)
    tbl.add_column("km/L", justify="right", no_wrap=True)
    tbl.add_column("Cost", justify="right", no_wrap=True)
    tbl.add_column("Eco", justify="right", no_wrap=True)

    for tr in trips:
        st = tr.get("stats") or {}
        core = st.get("trip") or {}
        beh = st.get("behaviour") or {}
        fuel = st.get("fuel") or {}

        dist = tr.get("distance_km")
        fl = tr.get("fuel_l_est")
        kml = fuel.get("km_per_l")
        cost = fuel.get("cost_est")
        eco = beh.get("eco_score")

        tbl.add_row(
            escape(str(tr["id"])[:8]),
            escape(str(tr["started_at"])[:19].replace("T", " ")),
            escape(str(tr["status"])),
            format_duration(core.get("duration_s")),
            f"{float(dist):.2f}" if dist is not None else "-",
            escape(str(core.get("drive_type") or "-")),
            f"{float(fl):.2f}" if fl is not None else "-",
            f"{float(kml):.1f}" if kml is not None else "-",
            f"{sym}{float(cost):.0f}" if cost is not None else "-",
            f"{float(eco):.0f}" if eco is not None else "-",
        )

    console.print(tbl)


def render_trip_detail(
    console: Console,
    trip: dict[str, Any],
    events: list[dict[str, Any]],
    currency: str = "INR",
) -> None:
    sym = "₹" if currency.upper() == "INR" else f"{escape(currency)} "
    st = trip.get("stats") or {}
    core = st.get("trip") or {}
    beh = st.get("behaviour") or {}
    gears = st.get("gears") or {}
    fuel = st.get("fuel") or {}
    health = st.get("health") or {}

    odo_start = trip.get("odo_start_est")
    odo_str = (
        f"{float(odo_start):.1f} km"
        if odo_start is not None
        else "set once with `carlog odo <km>`"
    )
    distance_km = float(core.get("distance_km") or 0.0)
    avg_speed = float(core.get("avg_speed_kmh") or 0.0)
    avg_moving = float(core.get("avg_moving_speed_kmh") or 0.0)
    max_speed = float(core.get("max_speed_kmh") or 0.0)
    stop_count = int(core.get("stop_count") or 0)
    stops_per_km = float(core.get("stops_per_km") or 0.0)
    avg_rpm = float(core.get("avg_rpm") or 0.0)
    max_rpm = float(core.get("max_rpm") or 0.0)

    header_lines = [
        (
            f"[bold]Trip ID:[/bold] {escape(str(trip['id']))}   "
            f"[bold]Status:[/bold] {escape(str(trip['status']))}   "
            f"[bold]Drive:[/bold] {escape(str(core.get('drive_type') or '-'))}"
        ),
        (
            f"[bold]Started:[/bold] {escape(str(trip['started_at']))}   "
            f"[bold]Ended:[/bold] {escape(str(trip.get('ended_at') or '-'))}"
        ),
        (
            f"[bold]Distance:[/bold] {distance_km:.2f} km   "
            f"[bold]Duration:[/bold] {format_duration(core.get('duration_s'))} "
            f"(moving {format_duration(core.get('moving_s'))}, idle {format_duration(core.get('idle_s'))})"
        ),
        (
            f"[bold]Speed:[/bold] avg {avg_speed:.1f} km/h "
            f"(moving avg {avg_moving:.1f} km/h, max {max_speed:.0f} km/h)   "
            f"[bold]Stops:[/bold] {stop_count} ({stops_per_km:.2f}/km)"
        ),
        (
            f"[bold]RPM:[/bold] avg {avg_rpm:.0f}, max {max_rpm:.0f}   "
            f"[bold]Odometer start (est):[/bold] {odo_str}"
        ),
    ]
    console.print(Panel("\n".join(header_lines), title="Trip Overview", border_style="cyan"))

    # Fuel & Eco summary panel
    kml_str = f"{float(fuel['km_per_l']):.2f} km/L" if fuel.get("km_per_l") is not None else "N/A"
    cpk_str = f"{sym}{float(fuel['cost_per_km']):.2f}/km" if fuel.get("cost_per_km") is not None else "N/A"
    penalties = beh.get("eco_penalties") or {}
    pen_str = (
        ", ".join(f"{escape(str(k))}: -{float(v):.1f}" for k, v in penalties.items())
        if penalties
        else "None (clean drive!)"
    )
    fuel_l = float(fuel.get("fuel_l") or 0.0)
    idle_fuel_l = float(fuel.get("idle_fuel_l") or 0.0)
    cost_est = float(fuel.get("cost_est") or 0.0)
    raw_eco_score = beh.get("eco_score")
    eco_score = float(raw_eco_score) if raw_eco_score is not None else 100.0
    coasting_pct = float(beh.get("coasting_pct") or 0.0)
    fuel_eco_lines = [
        (
            f"[bold]Estimated Fuel:[/bold] {fuel_l:.3f} L "
            f"(idle fuel: {idle_fuel_l:.3f} L)   "
            f"[bold]Method:[/bold] {escape(str(fuel.get('fuel_method') or '-'))}"
        ),
        f"[bold]Mileage:[/bold] {kml_str}   [bold]Est. Cost:[/bold] {sym}{cost_est:.1f} ({cpk_str})",
        (
            f"[bold]Eco Score:[/bold] {eco_score:.1f} / 100   "
            f"[bold]Engine-braking coasting:[/bold] {coasting_pct:.1f}%"
        ),
        f"[bold]Score deductions:[/bold] {pen_str}",
    ]
    console.print(Panel("\n".join(fuel_eco_lines), title="Fuel & Driving Score", border_style="green"))

    # Speed bands + Manual Gear distribution
    bands_pct = core.get("speed_bands_pct") or {}
    if bands_pct:
        bt = Table(title="Speed Bands")
        for band in bands_pct:
            bt.add_column(f"{escape(str(band))} km/h", justify="right")
        bt.add_row(*[f"{float(pct):.1f}%" for pct in bands_pct.values()])
        console.print(bt)

    if gears and gears.get("time_in_gear_pct"):
        gt = Table(title="5-Speed Manual Gear Breakdown")
        gt.add_column("Gear", justify="center")
        gt.add_column("Ratio (km/h / 1k RPM)", justify="right")
        gt.add_column("Time", justify="right")
        gt.add_column("Share", justify="right")
        gt.add_column("Lugging", justify="right")
        ratios = gears.get("ratios_kmh_per_1000rpm") or {}
        t_sec = gears.get("time_in_gear_s") or {}
        t_pct = gears.get("time_in_gear_pct") or {}
        lug_g = gears.get("lugging_by_gear_s") or {}
        for g in ("1", "2", "3", "4", "5"):
            gt.add_row(
                g,
                f"{float(ratios.get(g) or 0.0):.1f}",
                format_duration(t_sec.get(g, 0.0)),
                f"{float(t_pct.get(g) or 0.0):.1f}%",
                f"{float(lug_g[g]):.1f}s" if lug_g.get(g) else "-",
            )
        console.print(gt)
        if gears.get("avg_upshift_rpm") is not None:
            shifts = gears.get("upshifts_by_pair") or {}
            shift_parts = ", ".join(
                f"{escape(str(pair))}: {float(info['avg_rpm']):.0f} rpm (x{info['count']})"
                for pair, info in sorted(shifts.items())
            )
            console.print(
                f"[bold]Average upshift RPM:[/bold] {float(gears['avg_upshift_rpm']):.0f} RPM  ({shift_parts})"
            )

    # Events table
    if events:
        et = Table(title=f"Driving Behaviour Events ({len(events)})")
        et.add_column("Type", style="yellow")
        et.add_column("Duration", justify="right")
        et.add_column("Severity", justify="right")
        et.add_column("Details")
        for ev in events:
            dur = float(ev["t_end"]) - float(ev["t_start"])
            det = ", ".join(
                f"{escape(str(k))}={escape(str(v))}" for k, v in (ev.get("details") or {}).items()
            )
            et.add_row(
                escape(str(ev["type"])),
                f"{dur:.1f}s",
                f"{float(ev['severity']):.2f}",
                det,
            )
        console.print(et)

    if health:
        h_parts = ", ".join(f"{escape(str(k))}={escape(str(v))}" for k, v in health.items())
        console.print(f"[dim]Trip health snapshot: {h_parts}[/dim]")


def render_period_summary(
    console: Console,
    trips: list[dict[str, Any]],
    period: str,
    fillups: list[dict[str, Any]],
    unlogged_gaps: list[dict[str, Any]],
    currency: str = "INR",
) -> None:
    if not trips:
        console.print("[yellow]No trips available to summarize.[/yellow]")
        return

    sym = "₹" if currency.upper() == "INR" else f"{escape(currency)} "
    buckets: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for tr in trips:
        dt = datetime.fromisoformat(str(tr["started_at"]))
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=UTC)
        if period == "day":
            key = dt.strftime("%Y-%m-%d")
        elif period == "month":
            key = dt.strftime("%Y-%m")
        else:
            iso_y, iso_w, _ = dt.isocalendar()
            key = f"{iso_y}-W{iso_w:02d}"
        buckets[key].append(tr)

    tbl = Table(title=f"Roll-Up Summary by {escape(period.capitalize())}")
    tbl.add_column("Period", style="cyan")
    tbl.add_column("Trips", justify="right")
    tbl.add_column("Dist (km)", justify="right")
    tbl.add_column("Fuel (L)", justify="right")
    tbl.add_column("Est km/L", justify="right")
    tbl.add_column("City km/L", justify="right")
    tbl.add_column("Hwy km/L", justify="right")
    tbl.add_column("Idle Fuel", justify="right")
    tbl.add_column(f"Est Cost ({sym.strip()})", justify="right")
    tbl.add_column("Avg Eco", justify="right")

    for key in sorted(buckets.keys(), reverse=True):
        group = buckets[key]
        dist = sum(float(t.get("distance_km") or 0.0) for t in group)
        fuel_l = sum(float(t.get("fuel_l_est") or 0.0) for t in group)
        city_d = sum(
            float(t.get("distance_km") or 0.0)
            for t in group
            if ((t.get("stats") or {}).get("trip") or {}).get("drive_type") == "city"
        )
        city_f = sum(
            float(t.get("fuel_l_est") or 0.0)
            for t in group
            if ((t.get("stats") or {}).get("trip") or {}).get("drive_type") == "city"
        )
        hwy_d = sum(
            float(t.get("distance_km") or 0.0)
            for t in group
            if ((t.get("stats") or {}).get("trip") or {}).get("drive_type") == "highway"
        )
        hwy_f = sum(
            float(t.get("fuel_l_est") or 0.0)
            for t in group
            if ((t.get("stats") or {}).get("trip") or {}).get("drive_type") == "highway"
        )
        idle_f = sum(
            float((((t.get("stats") or {}).get("fuel") or {}).get("idle_fuel_l")) or 0.0)
            for t in group
        )
        cost = sum(
            float((((t.get("stats") or {}).get("fuel") or {}).get("cost_est")) or 0.0)
            for t in group
        )
        ecos = [
            float(((t.get("stats") or {}).get("behaviour") or {})["eco_score"])
            for t in group
            if ((t.get("stats") or {}).get("behaviour") or {}).get("eco_score") is not None
        ]
        avg_eco = (sum(ecos) / len(ecos)) if ecos else None

        tbl.add_row(
            key,
            str(len(group)),
            f"{dist:.1f}",
            f"{fuel_l:.2f}",
            f"{dist / fuel_l:.1f}" if fuel_l >= 0.05 else "-",
            f"{city_d / city_f:.1f}" if city_f >= 0.05 else "-",
            f"{hwy_d / hwy_f:.1f}" if hwy_f >= 0.05 else "-",
            f"{idle_f:.2f} L",
            f"{sym}{cost:.0f}",
            f"{avg_eco:.1f}" if avg_eco is not None else "-",
        )

    console.print(tbl)

    fill_summary = summarize_fillup_mileage(fillups)
    if fill_summary["true_km_per_l"] is not None:
        cpk = fill_summary.get("true_cost_per_km")
        cpk_part = f"  ({sym}{float(cpk):.2f}/km)" if cpk is not None else ""
        console.print(
            f"[bold green]True fill-up mileage:[/bold green] {float(fill_summary['true_km_per_l']):.2f} km/L{cpk_part}"
        )
    if unlogged_gaps:
        total_unlogged = sum(float(g["unlogged_km"]) for g in unlogged_gaps)
        console.print(
            f"[dim]ECU distance counter (PID 0131) also detected {total_unlogged:.1f} km across "
            f"{len(unlogged_gaps)} unlogged drive gap(s).[/dim]"
        )


def render_health_report(
    console: Console,
    metric_summaries: Mapping[str, Mapping[str, Any]],
    alerts: list[HealthAlert],
    dtcs: list[dict[str, Any]],
    readiness: ReadinessReport | None = None,
    baseline_window: int = 30,
) -> None:
    if alerts:
        alert_lines = []
        for a in alerts:
            color = "red" if a.severity == "critical" else "yellow"
            sev_txt = escape(a.severity.upper())
            alert_lines.append(
                f"[bold {color}]\\[{sev_txt}][/bold {color}] {escape(a.message)}"
            )
        console.print(Panel("\n".join(alert_lines), title="Health Drift & Safety Alerts", border_style="red"))
    else:
        console.print(Panel("[green]No health drift or threshold alerts active.[/green]", title="Health Status"))

    if readiness is not None:
        mil_txt = "[bold red]ON[/bold red]" if readiness.mil_on else "[green]OFF[/green]"
        comp = sum(1 for m in readiness.monitors if m.available and m.complete)
        avail = sum(1 for m in readiness.monitors if m.available)
        console.print(
            f"[bold]Check-Engine Light (MIL):[/bold] {mil_txt}   "
            f"[bold]Stored DTC count:[/bold] {readiness.dtc_count}   "
            f"[bold]Readiness monitors complete:[/bold] {comp}/{avail}"
        )

    if metric_summaries:
        ht = Table(title="Vehicle Health Baselines & Trends")
        ht.add_column("Metric")
        ht.add_column("Trips", justify="right")
        ht.add_column("Latest", justify="right")
        ht.add_column(f"{baseline_window}-Trip Baseline", justify="right")
        ht.add_column("Drift (z)", justify="right")
        for info in metric_summaries.values():
            unit = f" {escape(str(info['unit']))}" if info.get("unit") else ""
            base_s = (
                f"{float(info['baseline_median']):.2f}{unit}"
                if info.get("baseline_median") is not None
                else "building (<5)"
            )
            z_s = f"{float(info['robust_z']):+.1f}" if info.get("robust_z") is not None else "-"
            ht.add_row(
                escape(str(info["label"])),
                str(info["count"]),
                f"{float(info['latest']):.2f}{unit}",
                base_s,
                z_s,
            )
        console.print(ht)

    render_dtc_table(console, dtcs)


def render_dtc_table(console: Console, dtcs: list[dict[str, Any]]) -> None:
    if not dtcs:
        console.print("[green]No diagnostic trouble codes (DTCs) recorded.[/green]")
        return
    dt = Table(title="Diagnostic Trouble Codes (DTC Log)")
    dt.add_column("Code", style="bold yellow")
    dt.add_column("Kind")
    dt.add_column("Status")
    dt.add_column("First Seen")
    dt.add_column("Last Seen")
    dt.add_column("Description")
    for row in dtcs:
        status = "cleared" if row.get("cleared_at") else "ACTIVE"
        dt.add_row(
            escape(str(row["code"])),
            escape(str(row["kind"])),
            status,
            escape(str(row["first_seen"])[:19].replace("T", " ")),
            escape(str(row["last_seen"])[:19].replace("T", " ")),
            escape(describe_dtc(str(row["code"]))),
        )
    console.print(dt)


def render_fillups_table(
    console: Console,
    fillups: list[dict[str, Any]],
    currency: str = "INR",
) -> None:
    if not fillups:
        console.print("[yellow]No fill-ups recorded yet.[/yellow]")
        return

    sym = "₹" if currency.upper() == "INR" else f"{escape(currency)} "
    ft = Table(title="Fuel Fill-Up Log")
    ft.add_column("ID", style="cyan")
    ft.add_column("Date (UTC)")
    ft.add_column("Status")
    ft.add_column("Source")
    ft.add_column("Odometer (km)", justify="right")
    ft.add_column("Litres", justify="right")
    ft.add_column("Price/L", justify="right")
    ft.add_column("Amount", justify="right")
    ft.add_column("Full?")

    for f in fillups:
        odo_src = str(f.get("odometer_source") or "e")
        odo = (
            f"{float(f['odometer_km']):.1f} ({escape(odo_src[:1])})"
            if f.get("odometer_km") is not None
            else "-"
        )
        amt = (
            float(f["amount"])
            if f.get("amount") is not None
            else float(f["litres"]) * float(f["price_per_litre"])
        )
        ft.add_row(
            escape(str(f["id"])[:8]),
            escape(str(f["t"])[:19].replace("T", " ")),
            escape(str(f["status"])),
            escape(str(f["source"])),
            odo,
            f"{float(f['litres']):.2f}",
            f"{sym}{float(f['price_per_litre']):.2f}",
            f"{sym}{amt:.0f}",
            "Yes" if f.get("full_tank") else "No",
        )
    console.print(ft)

    confirmed = [f for f in fillups if f.get("status") == "confirmed"]
    summary = summarize_fillup_mileage(confirmed)
    if summary["true_km_per_l"] is not None:
        cpk = summary.get("true_cost_per_km")
        cpk_part = (
            f"  |  [bold]True fuel cost:[/bold] {sym}{float(cpk):.2f}/km"
            if cpk is not None
            else ""
        )
        console.print(
            f"[bold green]True fill-up mileage:[/bold green] {float(summary['true_km_per_l']):.2f} km/L{cpk_part}"
        )


def render_maintenance_table(
    console: Console,
    items: list[dict[str, Any]],
    current_odo_km: float | None,
) -> None:
    odo_txt = f"{current_odo_km:.1f} km" if current_odo_km is not None else "unknown (set with `carlog odo <km>`)"
    mt = Table(title=f"Maintenance Schedule (Estimated Odometer: {odo_txt})")
    mt.add_column("Service Item")
    mt.add_column("Status")
    mt.add_column("Interval")
    mt.add_column("Last Done")
    mt.add_column("Remaining")

    style_map = {
        "overdue": "bold red",
        "due_soon": "yellow",
        "ok": "green",
        "unknown": "dim",
    }
    for it in items:
        iv_parts = []
        if it["interval_km"] is not None:
            iv_parts.append(f"{float(it['interval_km']):.0f} km")
        if it["interval_days"] is not None:
            iv_parts.append(f"{int(it['interval_days'])} d")

        last_parts = []
        if it["last_done_km"] is not None:
            last_parts.append(f"{float(it['last_done_km']):.0f} km")
        if it["last_done_at"]:
            last_parts.append(escape(str(it["last_done_at"])[:10]))

        rem_parts = []
        if it["km_remaining"] is not None:
            rem_parts.append(f"{float(it['km_remaining']):+.0f} km")
        if it["days_remaining"] is not None:
            rem_parts.append(f"{int(it['days_remaining']):+d} d")

        st = str(it["status"])
        style = style_map.get(st, "")
        status_cell = f"[{style}]{escape(st.upper())}[/{style}]" if style else escape(st.upper())
        mt.add_row(
            escape(str(it["item"])),
            status_cell,
            " / ".join(iv_parts) or "-",
            " @ ".join(last_parts) or "not logged",
            " / ".join(rem_parts) or "-",
        )
    console.print(mt)
