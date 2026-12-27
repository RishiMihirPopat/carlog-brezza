# CarLog

A Python OBD-II logger and driving, mileage, and health analytics app tailored for a **2016 Maruti Suzuki Vitara Brezza ZDi+ (1.3 DDiS 200 diesel, 5-speed manual)** using a **Bluetooth Classic ELM327** adapter.

## Features

- **Custom ELM327 Driver & Tiered Poller**: Connects over Windows Bluetooth SPP (`COMx`) or TCP (`socket://localhost:35000`), detects CAN protocol, and packs fast-tier PIDs into multi-PID CAN queries when supported.
- **Automatic Trip Splitting & Raw Replay**: Detects engine start/stop (`RPM > 0`), allows 90 s stops without splitting trips, survives adapter dropouts, and captures raw `.jsonl` sessions for deterministic replay and future Android port testing.
- **Driving Behaviour & Gear Analytics**: Harsh acceleration/braking, lugging (`RPM < 1400` under load), over-revving, long idling, cold-engine high load/RPM, hot-turbo shutdowns, engine-braking coasting, automatic 5-speed manual gear ratio clustering, shift-point analysis, and a transparent Eco Score (0–100).
- **Diesel Mileage & Fill-Up Calibration**: Fallback chain from direct fuel rate (`015E` / Mode `22` injection quantity) to a physics-seeded diesel load×RPM model (`c_load * load * rpm + c_idle`) recalibrated automatically via least squares against your fill-ups (both full-tank and partial/₹-amount fills). Includes PID `0131` ECU distance tracking for automatic odometer estimation and unlogged-distance detection, plus fuel-level jump detection when supported.
- **Vehicle Health & Maintenance**: Stored/pending/permanent DTCs + freeze frame, readiness monitors (`0101`), pre-crank resting battery voltage, cranking voltage dip, alternator charging voltage, coolant warm-up time to 80 °C (thermostat health), turbo boost tracking, warm-idle RPM stability & MAF baseline (EGR/intake health), robust z-score drift alerts against your car's own 30-trip baseline, and km/date service reminders.

## Setup (Windows Laptop)

1. **Create virtual environment and install dependencies**:
   ```powershell
   python -m venv .venv
   .venv\Scripts\pip install -r requirements.txt
   .venv\Scripts\pip install -e .
   ```

2. **Pair your Bluetooth Classic ELM327 adapter on Windows**:
   - Plug the adapter into the Brezza's OBD-II port (driver footwell, above the pedals near the bonnet release) and turn ignition **ON**.
   - Open Windows **Settings → Bluetooth & devices → Add device → Bluetooth**, select `OBDII`, and enter PIN `1234` (or `0000`).
   - Open **More Bluetooth settings → COM Ports** tab (or Device Manager → *Ports (COM & LPT)*) and note the **Outgoing** COM port (e.g. `COM5`).
   - Copy `config\carlog.example.toml` to `config\carlog.toml` and set `port = "COM5"`.

## Command Reference

```powershell
# Phase 0: Scan supported PIDs, multi-PID support, throughput, and Mode 22 candidates
.venv\Scripts\carlog probe --port COM5

# Record trips manually (runs until Ctrl+C; auto-splits trips when engine is off > 90 s)
.venv\Scripts\carlog record --port COM5

# Replay a recorded raw .jsonl session through the full recorder & analytics pipeline
.venv\Scripts\carlog replay tests\fixtures\city_drive.jsonl

# View recent trips and detailed trip breakdown (stats, events, gears, fuel)
.venv\Scripts\carlog trips --last 10
.venv\Scripts\carlog trip <trip-id>

# Weekly or monthly roll-up including eco-score and km/L trends
.venv\Scripts\carlog summary --period week

# Health report (DTCs, readiness, battery/charging/thermostat/turbo trends & drift alerts)
.venv\Scripts\carlog health
.venv\Scripts\carlog dtc
.venv\Scripts\carlog dtc --clear

# Odometer & fill-ups (enter ₹ amount; litres, price, and estimated odometer auto-fill)
.venv\Scripts\carlog odo 61234
.venv\Scripts\carlog fillup add 2000
.venv\Scripts\carlog fillup pending
.venv\Scripts\carlog fillup list

# Maintenance tracking & due reminders
.venv\Scripts\carlog service due
.venv\Scripts\carlog service add "Engine oil + filter" --km 61234

# Export data (trips, samples, events, health, fillups) to CSV or JSON
.venv\Scripts\carlog export --what trips --format csv --out trips.csv

# Re-run analytics after tweaking thresholds in config/carlog.toml
.venv\Scripts\carlog recompute --all
```

## Running Tests

```powershell
.venv\Scripts\python -m pytest -q
```

## Coding Practices & Architecture

See [docs/CODING_PRACTICES.md](docs/CODING_PRACTICES.md) for Python and Android/Kotlin coding standards, module boundaries, OBD-II protocol guidelines, testing strategy, and the prioritized hardening roadmap.
