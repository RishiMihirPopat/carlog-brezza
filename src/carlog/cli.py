"""Typer CLI entry point for CarLog."""

from __future__ import annotations

from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from typing import Annotated, Any

from rich.console import Console
import typer
import typer.core

from carlog.analytics import analyze_and_store_trip, recompute_all_trips
from carlog.analytics.health import evaluate_health_trends
from carlog.analytics.maintenance import evaluate_maintenance_schedule
from carlog.analytics.odometer import detect_unlogged_gaps, estimate_odometer_km
from carlog.config import AppConfig, load_config
from carlog.export import EXPORT_QUERIES, export_dataset
from carlog.obd.discovery import load_capabilities, probe_vehicle, save_capabilities
from carlog.obd.dtc import clear_dtcs, read_all_dtcs, read_freeze_frame, read_readiness
from carlog.obd.elm327 import ELM327
from carlog.obd.transport import SerialTransport, TransportError
from carlog.recorder.daemon import RecorderDaemon, replay_jsonl_file
from carlog.reports import (
    render_dtc_table,
    render_fillups_table,
    render_health_report,
    render_maintenance_table,
    render_period_summary,
    render_probe_report,
    render_trip_detail,
    render_trips_table,
)
from carlog.storage.db import open_db
from carlog.storage.repository import Repository, utc_iso


class QuickFillupGroup(typer.core.TyperGroup):
    """Allows `carlog fillup 2000` shorthand alongside `carlog fillup add|pending|list|edit`."""

    def resolve_command(
        self,
        ctx: Any,
        args: list[str],
    ) -> tuple[str | None, Any, list[str]]:
        if args:
            try:
                float(args[0])
                args = ["add", *args]
            except ValueError:
                pass
        return super().resolve_command(ctx, args)


app = typer.Typer(
    name="carlog",
    help="OBD-II trip logger and driving, mileage, and health analytics for a 2016 Vitara Brezza diesel.",
    no_args_is_help=True,
)
fillup_app = typer.Typer(
    cls=QuickFillupGroup,
    help="Log, confirm, or view fuel fill-ups (shorthand: `carlog fillup 2000`).",
    no_args_is_help=True,
)
service_app = typer.Typer(
    help="View maintenance reminders and log completed service items.",
    no_args_is_help=True,
)
app.add_typer(fillup_app, name="fillup")
app.add_typer(service_app, name="service")

console = Console()


@contextmanager
def _open_ctx(
    config_path: Path | None,
    db_override: Path | None = None,
) -> Iterator[tuple[AppConfig, Repository, str]]:
    cfg = load_config(config_path)
    if db_override is not None:
        cfg.storage.db_path = str(db_override)
    conn = open_db(cfg.storage.db_path)
    with Repository(conn) as repo:
        caps = load_capabilities(cfg.storage.capabilities_path)
        vid = repo.ensure_default_vehicle(
            cfg.vehicle,
            vin=(caps or {}).get("vin"),
            capabilities=caps,
        )
        yield cfg, repo, vid


@app.command("probe")
def cmd_probe(
    port: Annotated[str | None, typer.Option("--port", "-p", help="COM port or socket:// URL")] = None,
    out: Annotated[Path | None, typer.Option("--out", help="Output capabilities.json path")] = None,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
) -> None:
    """Phase 0: Scan supported PIDs, multi-PID CAN speed, VIN, DTCs, and Mode 22 candidates."""
    with _open_ctx(config) as (cfg, repo, _vid):
        target_port = port or cfg.adapter.port
        out_path = out or Path(cfg.storage.capabilities_path)

        try:
            with SerialTransport(
                port=target_port,
                baudrate=cfg.adapter.baudrate,
                timeout_s=cfg.adapter.timeout_s,
            ) as transport:
                elm = ELM327(transport)
                report = probe_vehicle(elm)
        except TransportError as exc:
            console.print(f"[bold red]Connection failed on {target_port}:[/bold red] {exc}")
            raise typer.Exit(code=1) from exc

        saved = save_capabilities(report, out_path)
        repo.ensure_default_vehicle(cfg.vehicle, vin=report.vin, capabilities=report.to_dict())
        render_probe_report(console, report)
        console.print(f"[green]Saved capability profile to {saved}[/green]")


@app.command("record")
def cmd_record(
    port: Annotated[str | None, typer.Option("--port", "-p", help="COM port or socket:// URL")] = None,
    duration: Annotated[float | None, typer.Option("--duration", help="Optional max seconds to record")] = None,
    no_reconnect: Annotated[bool, typer.Option("--no-reconnect", help="Exit on adapter disconnect")] = False,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db", help="Override SQLite DB path")] = None,
) -> None:
    """Record OBD-II data continuously until Ctrl+C, auto-splitting trips after 90 s engine-off."""
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        if port is not None:
            cfg.adapter.port = port

        console.print(f"[cyan]Starting CarLog recorder on {cfg.adapter.port} (Ctrl+C to stop)...[/cyan]")
        daemon = RecorderDaemon(
            cfg=cfg,
            repo=repo,
            vehicle_id=vid,
            on_trip_complete=lambda tid: analyze_and_store_trip(tid, cfg, repo),
            on_status=lambda msg: console.print(f"[dim]{msg}[/dim]"),
        )
        done_ids = daemon.run(max_duration_s=duration, reconnect=not no_reconnect)
        console.print(f"[green]Session ended. Trips finalized: {len(done_ids)}[/green]")


@app.command("replay")
def cmd_replay(
    jsonl_file: Annotated[Path, typer.Argument(help="Recorded .jsonl session file to replay")],
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db", help="Override SQLite DB path")] = None,
) -> None:
    """Replay a recorded .jsonl ELM327 session through the full recorder and analytics pipeline."""
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        done_ids = replay_jsonl_file(
            jsonl_path=jsonl_file,
            cfg=cfg,
            repo=repo,
            vehicle_id=vid,
            on_trip_complete=lambda tid: analyze_and_store_trip(tid, cfg, repo),
        )
        console.print(f"[green]Replayed {jsonl_file.name}: {len(done_ids)} trip(s) processed.[/green]")
        for tid in done_ids:
            tr = repo.get_trip(tid)
            if tr:
                render_trip_detail(console, tr, repo.get_trip_events(tid), currency=cfg.fuel.currency)


@app.command("trips")
def cmd_trips(
    last: Annotated[int, typer.Option("--last", "-n", help="Number of recent trips")] = 10,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """List recent trips with distance, mileage, cost, and Eco Score."""
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        trips = repo.list_trips(vid, limit=last)
        render_trips_table(console, trips, currency=cfg.fuel.currency)


@app.command("trip")
def cmd_trip(
    trip_id: Annotated[str, typer.Argument(help="Trip UUID or short prefix")],
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Show full breakdown for a single trip: speed bands, gears, shifts, events, and fuel."""
    with _open_ctx(config, db_override=db) as (cfg, repo, _vid):
        tr = repo.get_trip(trip_id)
        if tr is None:
            console.print(f"[red]No trip matching {trip_id!r}[/red]")
            raise typer.Exit(code=1)
        if tr.get("stats") is None:
            analyze_and_store_trip(str(tr["id"]), cfg, repo)
            tr = repo.get_trip(str(tr["id"])) or tr
        events = repo.get_trip_events(str(tr["id"]))
        render_trip_detail(console, tr, events, currency=cfg.fuel.currency)


@app.command("summary")
def cmd_summary(
    period: Annotated[str, typer.Option("--period", "-p", help="day | week | month")] = "week",
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Show daily, weekly, or monthly roll-up of mileage, city/highway split, and Eco Score."""
    p_norm = period.lower()
    if p_norm not in {"day", "week", "month"}:
        console.print("[red]--period must be 'day', 'week', or 'month'[/red]")
        raise typer.Exit(code=1)
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        trips_desc = repo.list_trips(vid)
        trips_asc = list(reversed(trips_desc))
        gaps = detect_unlogged_gaps(trips_asc)
        confirmed_fillups = repo.list_fillups(vid, status="confirmed")
        render_period_summary(
            console,
            trips_desc,
            period=p_norm,
            fillups=confirmed_fillups,
            unlogged_gaps=gaps,
            currency=cfg.fuel.currency,
        )


@app.command("health")
def cmd_health(
    live: Annotated[bool, typer.Option("--live", help="Also query live readiness & DTCs from adapter")] = False,
    port: Annotated[str | None, typer.Option("--port", "-p")] = None,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Show vehicle health baselines, robust z-score drift alerts, readiness, and DTCs."""
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        readiness = None
        if live:
            target_port = port or cfg.adapter.port
            try:
                with SerialTransport(target_port, cfg.adapter.baudrate, cfg.adapter.timeout_s) as tr:
                    elm = ELM327(tr)
                    elm.initialize()
                    readiness = read_readiness(elm)
                    now_iso = utc_iso()
                    entries = read_all_dtcs(elm)
                    ff = read_freeze_frame(elm) if any(e.kind == "stored" for e in entries) else None
                    for e in entries:
                        repo.upsert_dtc(vid, e.code, e.kind, now_iso, ff if e.kind == "stored" else None)
            except TransportError as exc:
                console.print(f"[yellow]Live adapter query skipped ({exc}); showing stored health data.[/yellow]")

        snapshots = repo.list_health_snapshots(vid)
        summaries, alerts = evaluate_health_trends(snapshots, cfg.health)
        dtcs = repo.list_dtcs(vid)
        render_health_report(
            console,
            summaries,
            alerts,
            dtcs,
            readiness=readiness,
            baseline_window=cfg.health.baseline_window,
        )


@app.command("dtc")
def cmd_dtc(
    live: Annotated[bool, typer.Option("--live", help="Scan adapter live for stored/pending/permanent DTCs")] = False,
    clear: Annotated[bool, typer.Option("--clear", help="Send Mode 04 to clear ECU fault codes")] = False,
    yes: Annotated[bool, typer.Option("--yes", "-y", help="Confirm clearing DTCs without prompt")] = False,
    port: Annotated[str | None, typer.Option("--port", "-p")] = None,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Read logged or live Diagnostic Trouble Codes; clear only with explicit confirmation."""
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        target_port = port or cfg.adapter.port

        if clear:
            if not yes:
                typer.confirm(
                    "Clear all stored fault codes, freeze frame, ECU readiness monitors, "
                    "and PID 0131 distance counter?",
                    abort=True,
                )
            try:
                with SerialTransport(target_port, cfg.adapter.baudrate, cfg.adapter.timeout_s) as tr:
                    elm = ELM327(tr)
                    elm.initialize()
                    ok = clear_dtcs(elm)
            except TransportError as exc:
                console.print(f"[bold red]Failed to connect to {target_port}:[/bold red] {exc}")
                raise typer.Exit(code=1) from exc
            if ok:
                cleared_n = repo.mark_all_dtcs_cleared(vid, utc_iso())
                console.print(f"[green]ECU codes cleared ({cleared_n} active log entries marked cleared).[/green]")
            else:
                console.print("[yellow]Adapter did not acknowledge Mode 04 clear request.[/yellow]")
            return

        if live:
            try:
                with SerialTransport(target_port, cfg.adapter.baudrate, cfg.adapter.timeout_s) as tr:
                    elm = ELM327(tr)
                    elm.initialize()
                    entries = read_all_dtcs(elm)
                    ff = read_freeze_frame(elm) if any(e.kind == "stored" for e in entries) else None
                    now_iso = utc_iso()
                    for e in entries:
                        repo.upsert_dtc(vid, e.code, e.kind, now_iso, ff if e.kind == "stored" else None)
            except TransportError as exc:
                console.print(f"[bold red]Live DTC scan failed on {target_port}:[/bold red] {exc}")
                raise typer.Exit(code=1) from exc

        render_dtc_table(console, repo.list_dtcs(vid))


@app.command("odo")
def cmd_odo(
    km: Annotated[float, typer.Argument(help="Current dashboard odometer reading in km")],
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Record a dashboard odometer reading (needed once at start; tracked via PID 0131 thereafter)."""
    if km <= 0:
        console.print("[red]Odometer reading must be greater than 0.[/red]")
        raise typer.Exit(code=1)
    with _open_ctx(config, db_override=db) as (_cfg, repo, vid):
        latest_trips = repo.list_trips(vid, limit=1)
        ecu_km: float | None = None
        if latest_trips:
            lt = latest_trips[0]
            if lt.get("ecu_dist_end_km") is not None:
                ecu_km = float(lt["ecu_dist_end_km"])
            elif lt.get("ecu_dist_start_km") is not None:
                ecu_km = float(lt["ecu_dist_start_km"]) + float(lt.get("distance_km") or 0.0)

        repo.add_odometer_reading(vid, utc_iso(), odometer_km=km, ecu_distance_km=ecu_km)
        console.print(f"[green]Recorded odometer reading: {km:.1f} km[/green]")


@fillup_app.command("add")
def cmd_fillup_add(
    amount: Annotated[float | None, typer.Argument(help="Total paid (e.g. 2000 for ₹2000 worth)")] = None,
    litres: Annotated[float | None, typer.Option("--litres", "-l", help="Litres filled (computed from amount/price if omitted)")] = None,
    price: Annotated[float | None, typer.Option("--price", "-p", help="Price per litre (defaults to config)")] = None,
    odo: Annotated[float | None, typer.Option("--odo", help="Dashboard odometer km (auto-estimated if omitted)")] = None,
    full: Annotated[bool, typer.Option("--full/--partial", help="Whether tank was filled to auto-cutoff")] = False,
    notes: Annotated[str | None, typer.Option("--notes")] = None,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Quickly log a fill-up (`carlog fillup 2000` or `carlog fillup add --litres 38.2 --full`)."""
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        unit_price = price if price is not None else cfg.fuel.price_per_litre
        if litres is None and amount is None:
            console.print("[red]Provide either total ₹ amount (`carlog fillup 2000`) or `--litres`.[/red]")
            raise typer.Exit(code=1)
        if amount is not None and amount <= 0:
            console.print("[red]Amount paid must be greater than 0.[/red]")
            raise typer.Exit(code=1)
        if litres is not None and litres <= 0:
            console.print("[red]Litres must be greater than 0.[/red]")
            raise typer.Exit(code=1)
        if odo is not None and odo < 0:
            console.print("[red]Odometer km cannot be negative.[/red]")
            raise typer.Exit(code=1)

        if litres is None and amount is not None:
            if unit_price <= 0:
                console.print("[red]Price per litre must be greater than 0.[/red]")
                raise typer.Exit(code=1)
            calc_litres = round(amount / unit_price, 2)
            calc_amount = round(amount, 2)
        elif litres is not None and amount is None:
            if unit_price <= 0:
                console.print("[red]Price per litre must be greater than 0.[/red]")
                raise typer.Exit(code=1)
            calc_litres = round(litres, 2)
            calc_amount = round(litres * unit_price, 2)
        elif litres is not None and amount is not None:
            calc_litres = round(litres, 2)
            calc_amount = round(amount, 2)
            if calc_litres > 0:
                unit_price = round(calc_amount / calc_litres, 2)
        else:
            raise typer.Exit(code=1)

        now_iso = utc_iso()
        if odo is not None:
            odo_val: float | None = odo
            odo_src = "entered"
            repo.add_odometer_reading(vid, now_iso, odometer_km=odo)
        else:
            odo_val, odo_src = estimate_odometer_km(repo, vid, at_iso=now_iso)

        fid = repo.add_fillup(
            vehicle_id=vid,
            t_iso=now_iso,
            litres=calc_litres,
            price_per_litre=unit_price,
            odometer_km=odo_val,
            odometer_source=odo_src,
            amount=calc_amount,
            full_tank=full,
            status="confirmed",
            source="manual",
            notes=notes,
        )
        recompute_all_trips(cfg, repo, vid, consolidate=False)
        odo_msg = f", odo {odo_val:.1f} km ({odo_src})" if odo_val is not None else ""
        console.print(
            f"[green]Logged fill-up {fid[:8]}: {calc_litres:.2f} L @ {unit_price:.2f}/L "
            f"(total {calc_amount:.0f}{odo_msg})[/green]"
        )


@fillup_app.command("list")
def cmd_fillup_list(
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """List all fill-ups and true tank-to-tank mileage."""
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        render_fillups_table(console, repo.list_fillups(vid), currency=cfg.fuel.currency)


@fillup_app.command("pending")
def cmd_fillup_pending(
    accept_all: Annotated[bool, typer.Option("--accept-all", help="Confirm all pending fill-ups non-interactively")] = False,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Review and confirm auto-detected pending fill-ups."""
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        pending = repo.list_fillups(vid, status="pending")
        if not pending:
            console.print("[green]No pending auto-detected fill-ups.[/green]")
            return

        render_fillups_table(console, pending, currency=cfg.fuel.currency)
        changed = False
        for f in pending:
            fid = str(f["id"])
            if accept_all:
                repo.update_fillup(fid, status="confirmed")
                changed = True
                continue
            raw = typer.prompt(
                f"Confirm {fid[:8]} (~{float(f['litres']):.1f} L)? Press Enter to accept, type ₹ amount, or 's' to skip",
                default="",
                show_default=False,
            ).strip()
            if raw.lower() == "s":
                continue
            if raw == "":
                repo.update_fillup(fid, status="confirmed")
                changed = True
            else:
                try:
                    amt = float(raw)
                    if amt <= 0:
                        raise ValueError("amount must be positive")
                    repo.update_fillup(fid, amount=amt, status="confirmed")
                    changed = True
                except ValueError:
                    console.print(f"[yellow]Skipped {fid[:8]} (unrecognized input {raw!r}).[/yellow]")

        if changed:
            recompute_all_trips(cfg, repo, vid, consolidate=False)
            console.print("[green]Confirmed fill-up(s) saved and trip fuel estimates recalibrated.[/green]")


@fillup_app.command("edit")
def cmd_fillup_edit(
    fillup_id: Annotated[str, typer.Argument(help="Fill-up ID or prefix")],
    amount: Annotated[float | None, typer.Option("--amount")] = None,
    litres: Annotated[float | None, typer.Option("--litres")] = None,
    price: Annotated[float | None, typer.Option("--price")] = None,
    odo: Annotated[float | None, typer.Option("--odo")] = None,
    full: Annotated[bool | None, typer.Option("--full/--partial")] = None,
    confirm: Annotated[bool, typer.Option("--confirm", help="Mark fill-up confirmed")] = False,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Edit an existing fill-up entry."""
    if amount is not None and amount <= 0:
        console.print("[red]Amount must be greater than 0.[/red]")
        raise typer.Exit(code=1)
    if litres is not None and litres <= 0:
        console.print("[red]Litres must be greater than 0.[/red]")
        raise typer.Exit(code=1)
    if price is not None and price <= 0:
        console.print("[red]Price per litre must be greater than 0.[/red]")
        raise typer.Exit(code=1)
    if odo is not None and odo < 0:
        console.print("[red]Odometer km cannot be negative.[/red]")
        raise typer.Exit(code=1)
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        updated = repo.update_fillup(
            fillup_id,
            litres=litres,
            amount=amount,
            price_per_litre=price,
            odometer_km=odo,
            odometer_source="entered" if odo is not None else None,
            full_tank=full,
            status="confirmed" if confirm else None,
        )
        if updated is None:
            console.print(f"[red]No fill-up matching {fillup_id!r}[/red]")
            raise typer.Exit(code=1)
        recompute_all_trips(cfg, repo, vid, consolidate=False)
        console.print(f"[green]Updated fill-up {str(updated['id'])[:8]}.[/green]")


@service_app.command("due")
def cmd_service_due(
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Show maintenance schedule and due/overdue items based on estimated odometer."""
    with _open_ctx(config, db_override=db) as (_cfg, repo, vid):
        odo_est, _src = estimate_odometer_km(repo, vid)
        items = evaluate_maintenance_schedule(repo.list_maintenance(vid), current_odo_km=odo_est)
        render_maintenance_table(console, items, current_odo_km=odo_est)


@service_app.command("add")
def cmd_service_add(
    item: Annotated[str, typer.Argument(help="Service item name, e.g. 'Engine oil + oil filter'")],
    km: Annotated[float | None, typer.Option("--km", help="Odometer km when completed")] = None,
    date: Annotated[str | None, typer.Option("--date", help="ISO date (defaults to today)")] = None,
    interval_km: Annotated[float | None, typer.Option("--interval-km")] = None,
    interval_days: Annotated[int | None, typer.Option("--interval-days")] = None,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Log a completed service item (or add a custom maintenance reminder)."""
    with _open_ctx(config, db_override=db) as (_cfg, repo, vid):
        done_at = date or utc_iso()
        done_km = km
        if done_km is None:
            done_km, _ = estimate_odometer_km(repo, vid, at_iso=done_at)
        else:
            repo.add_odometer_reading(vid, done_at, odometer_km=done_km)

        repo.record_maintenance_done(
            vid,
            item=item,
            done_km=done_km,
            done_at=done_at,
            interval_km=interval_km,
            interval_days=interval_days,
        )
        km_txt = f" @ {done_km:.0f} km" if done_km is not None else ""
        console.print(f"[green]Logged maintenance: {item}{km_txt}[/green]")


@app.command("export")
def cmd_export(
    what: Annotated[str, typer.Option("--what", "-w", help="trips | samples | events | health | fillups")] = "trips",
    fmt: Annotated[str, typer.Option("--format", "-f", help="csv | json")] = "csv",
    out: Annotated[Path | None, typer.Option("--out", "-o", help="Output file path")] = None,
    trip_id: Annotated[str | None, typer.Option("--trip", help="Filter samples/events to one trip ID")] = None,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Export trips, samples, behaviour events, health snapshots, or fill-ups to CSV or JSON."""
    if what.lower() not in EXPORT_QUERIES:
        console.print(f"[red]--what must be one of {tuple(EXPORT_QUERIES)}[/red]")
        raise typer.Exit(code=1)
    if fmt.lower() not in {"csv", "json"}:
        console.print("[red]--format must be 'csv' or 'json'[/red]")
        raise typer.Exit(code=1)
    with _open_ctx(config, db_override=db) as (_cfg, repo, _vid):
        out_path = out or Path(f"carlog_{what.lower()}.{fmt.lower()}")
        resolved_tid = None
        if trip_id is not None:
            tr = repo.get_trip(trip_id)
            resolved_tid = str(tr["id"]) if tr else trip_id
        count = export_dataset(repo.conn, what=what, fmt=fmt, out_path=out_path, trip_id=resolved_tid)
        console.print(f"[green]Exported {count} {what} row(s) to {out_path}[/green]")


@app.command("recompute")
def cmd_recompute(
    all_trips: Annotated[bool, typer.Option("--all", help="Recompute all stored trips")] = True,
    trip_id: Annotated[str | None, typer.Option("--trip", help="Recompute a single trip")] = None,
    config: Annotated[Path | None, typer.Option("--config", "-c")] = None,
    db: Annotated[Path | None, typer.Option("--db")] = None,
) -> None:
    """Re-run analytics across trips after adjusting thresholds or adding fill-ups."""
    with _open_ctx(config, db_override=db) as (cfg, repo, vid):
        if trip_id is not None:
            tr = repo.get_trip(trip_id)
            if tr is None:
                console.print(f"[red]No trip matching {trip_id!r}[/red]")
                raise typer.Exit(code=1)
            analyze_and_store_trip(str(tr["id"]), cfg, repo)
            console.print(f"[green]Recomputed trip {str(tr['id'])[:8]}.[/green]")
            return

        if all_trips:
            before_count = len(repo.list_trips(vid))
            n = recompute_all_trips(cfg, repo, vid)
            if before_count > n:
                console.print(
                    f"[green]Combined {before_count - n} trip(s) and recomputed analytics for {n} trip(s).[/green]"
                )
            else:
                console.print(f"[green]Recomputed analytics for {n} trip(s).[/green]")


if __name__ == "__main__":
    app()
