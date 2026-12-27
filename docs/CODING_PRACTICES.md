# CarLog Coding Practices & Engineering Standards

This document defines the engineering standards, architectural boundaries, and quality practices for **CarLog (`carlog-brezza`)**—a dual-stack OBD-II telemetry, driving analytics, and vehicle health repository comprising:

- **Python CLI, Recorder & Analytics (`src/carlog/`, `tests/`, `scripts/`)** targeting Python 3.11+
- **Android Multi-Module Kotlin App (`android/`)** targeting Android 10–15 (`minSdk = 29`, `compileSdk = 35`, `targetSdk = 35`) with Kotlin 2.0, Jetpack Compose, Room, and WorkManager

These guidelines are grounded directly in this repository's architecture and domain requirements (ELM327 / KWP2000 / ISO-TP serial & Bluetooth RFCOMM communication, diesel telemetry analytics, offline-first SQLite/Room persistence, and deterministic `.jsonl` replay).

---

## Table of Contents

1. [Architecture & Module Boundaries](#1-architecture--module-boundaries)
2. [Cross-Platform Parity, Units & Numerical Safety](#2-cross-platform-parity-units--numerical-safety)
3. [OBD-II, ELM327 & KWP2000 Protocol Engineering](#3-obd-ii-elm327--kwp2000-protocol-engineering)
4. [Python Coding Practices](#4-python-coding-practices)
5. [Android & Kotlin Coding Practices](#5-android--kotlin-coding-practices)
6. [Security, Privacy & Release Engineering](#6-security-privacy--release-engineering)
7. [Testing & Verification Strategy](#7-testing--verification-strategy)
8. [Code Review Checklist](#8-code-review-checklist)
9. [Prioritized Hardening Roadmap](#9-prioritized-hardening-roadmap)

---

## 1. Architecture & Module Boundaries

### 1.1 Dependency Direction

Keep dependencies strictly acyclic and oriented toward pure, framework-free domain modules:

```mermaid
flowchart TD
    subgraph Python["Python Stack (src/carlog)"]
        CLI["cli.py / reports.py / export.py"] --> REC["recorder/"]
        CLI --> ANA["analytics/"]
        CLI --> STO["storage/"]
        REC --> OBD["obd/"]
        REC --> STO
        ANA --> CFG["config.py"]
        OBD --> CFG
        STO --> CFG
    end

    subgraph Android["Android Stack (android/)"]
        APP[":app (Compose, Room, FGS, WorkManager)"] --> A_OBD[":core-obd (Pure JVM)"]
        APP --> A_ANA[":core-analytics (Pure JVM)"]
        APP --> A_MOD[":core-model (Pure JVM)"]
        A_OBD --> A_MOD
        A_ANA --> A_MOD
    end
```

### 1.2 Boundary Rules

| Layer | Allowed Dependencies | Forbidden Dependencies / Patterns |
|---|---|---|
| **Python `config.py`** | Python stdlib (`tomllib`, `dataclasses`, `pathlib`) | No `obd`, `storage`, `analytics`, or third-party packages |
| **Python `obd/`** | Stdlib, `pyserial`, `config` | No SQLite, `pandas`, `numpy`, or Rich/Typer UI |
| **Python `storage/`** | Stdlib (`sqlite3`), `config` | No `pandas`/`numpy`; all SQL lives inside `Repository` |
| **Python `analytics/`** | `numpy`, `pandas`, `config`, domain types | Core compute functions should be **pure** (accept data structures, return typed results; do not query `sqlite3.Connection` directly) |
| **Python `cli.py` / `reports.py`** | `typer`, `rich`, orchestration calls | No raw SQL queries, no business-logic aggregation inside renderers |
| **Android `:core-model`, `:core-obd`, `:core-analytics`** | Pure Kotlin/JVM (`kotlinx.serialization`, `kotlinx.coroutines`) | Zero `android.*` or `androidx.*` imports; keep production dependencies minimal (`:core-analytics` should depend on `:core-obd` only via `testImplementation`) |
| **Android `:app`** | Core modules + AndroidX, Compose, Room, WorkManager | No protocol framing or physics formulas duplicated in Activities, Services, or Composables |

### 1.3 Known Boundary Leaks to Eliminate

- **SQL outside `Repository` (Python):** Direct `repo.conn` queries/updates exist in [`src/carlog/recorder/trip.py`](../src/carlog/recorder/trip.py), [`src/carlog/recorder/daemon.py`](../src/carlog/recorder/daemon.py), [`src/carlog/analytics/fillup_detect.py`](../src/carlog/analytics/fillup_detect.py), and [`src/carlog/cli.py`](../src/carlog/cli.py). Route all SQL through explicit `Repository` methods.
- **Analytics inside Rich UI:** [`render_period_summary`](../src/carlog/reports.py) currently performs period bucketing, city/highway km/L aggregation, and Eco Score averaging inline. Move aggregation into `src/carlog/analytics/` and keep `reports.py` strictly for formatting.
- **Test-only module coupling (Android):** [`android/core-analytics/build.gradle.kts`](../android/core-analytics/build.gradle.kts) declares `implementation(project(":core-obd"))` even though `:core-obd` is only imported in `core-analytics/src/test`. Change this to `testImplementation(project(":core-obd"))`.

---

## 2. Cross-Platform Parity, Units & Numerical Safety

CarLog maintains parallel telemetry pipelines in Python and Kotlin. Treating formulas, thresholds, and timestamps inconsistently causes silent drift between desktop replays and phone recordings.

### 2.1 Cross-Platform Parity Rules

1. **Single Behavioral Spec for Shared Metrics:** When changing any trip summary, Eco Score weight, fuel calibration window, gear ratio heuristic, or health alert metric, update **both** `src/carlog/analytics/` and `android/core-analytics/` in the same PR—or document intentional platform-only extensions (e.g., phone GPS/IMU sensors) explicitly.
2. **Track Algorithm Versions Explicitly:** Bump `ALGO_VERSION` (Python [`src/carlog/analytics/__init__.py`](../src/carlog/analytics/__init__.py) and Android `BrezzaTripAnalyticsPipeline`) whenever stored `stats_json` schema or derived metrics change, so historical trips can be deterministically recomputed.
3. **Preserve Parity Across Known Drift Areas:**
   - *Smart-charging alternator voltage:* Android's [`DdisHealthAndDriftAnalyzer.kt`](../android/core-analytics/src/main/kotlin/com/carlog/analytics/DdisHealthAndDriftAnalyzer.kt) correctly uses the 90th percentile (`p90`) to avoid false `< 13.8 V` alerts when the Brezza's smart alternator floats at 12.3–12.8 V, whereas Python's [`health.py`](../src/carlog/analytics/health.py) still uses `median()`. Align both on `p90`.
   - *Fuel calibration unlogged-distance scaling:* Python's [`fuel.py`](../src/carlog/analytics/fuel.py) verifies logged-vs-odometer coverage between fill-ups (rejecting `< 50%` coverage and scaling `< 98%`). Port this guard into Android's [`CarLogRepository.kt`](../android/app/src/main/kotlin/com/carlog/app/data/CarLogRepository.kt) so unlogged drives do not skew `cLoad`/`cIdle`.
   - *Event severity semantics:* Ensure identical event kinds carry identical severity definitions (e.g., `hot_turbo_shutdown` currently stores peak tail load in Python vs cooldown duration in Kotlin).
   - *Live vs. post-trip detectors:* Keep live HUD indicators aligned with post-trip rules (e.g., Android's [`LiveTelemetryAccumulator`](../android/core-analytics/src/main/kotlin/com/carlog/analytics/LiveTelemetryState.kt) must enforce the same `gear >= 3 && rpm >= 1100` neutral-coasting guard as [`ManualDrivetrainAndCruiseAnalyzer.kt`](../android/core-analytics/src/main/kotlin/com/carlog/analytics/ManualDrivetrainAndCruiseAnalyzer.kt)).

### 2.2 Time, Units & Configuration Constants

- **Separate Monotonic Time from Wall-Clock Time:**
  - Use **monotonic timestamps** (`time.monotonic()` in Python; `SystemClock.elapsedRealtimeNanos()` / `SensorEvent.timestamp` in Android) for polling intervals, trip durations, resampling grids, grace timers, and derivative calculations (`dv/dt`).
  - Use **UTC epoch / ISO-8601 UTC (`Z` or `+00:00`)** solely for human-readable timestamps (`started_at`, `ended_at`, `created_at`). Never compare ISO-8601 strings lexicographically—parse them into `datetime` / `Instant` before comparison.
- **Encode Units in Identifiers:** Every physical field and parameter must carry an explicit unit suffix: `_s`, `_ms`, `_km`, `_kmh`, `_ms2`, `_rpm`, `_pct`, `_c`, `_kpa`, `_bar`, `_v`, `_l`, `_lph`, `_g_s`, `_rad_s`.
- **Centralize Domain & Vehicle Constants:** Do not scatter vehicle physics constants (`95.0` vs `97.0` kPa baro fallback, `14.9`/`82.0` pedal stops, `0.96` VE, `140.0` kPa overboost, `20.0` bar rail ripple, `40.0`/`75.0` °C thermal thresholds, Eco Score weights) across multiple analyzers. Place configurable values in `AppConfig` / `BrezzaConfig` and non-configurable physical constants in a dedicated `VehicleConstants` / `constants.py` module.

### 2.3 Numerical & Signal-Processing Safeguards

- **Bound Resampling Grids Against Clock Jumps:** Both [`series.py`](../src/carlog/analytics/series.py) and [`TimeGridResampler.kt`](../android/core-analytics/src/main/kotlin/com/carlog/analytics/TimeGridResampler.kt) compute `n_steps = floor((t_max - t_min) / dt) + 1`. Always enforce a maximum trip duration/step cap (or split/reject outlier timestamps) so a corrupt clock jump cannot cause an Out-Of-Memory crash.
- **Guard `NaN` and `Infinity` Explicitly:**
  - In Kotlin, `Double.NaN.coerceAtLeast(0.0)` returns `Double.NaN` (not `0.0`). Always check `isFinite()` before accumulating distance, fuel, or speed, and ensure edge-filling applies to fallback series such as `gps_speed_kmh` in [`TimeGridResampler.kt`](../android/core-analytics/src/main/kotlin/com/carlog/analytics/TimeGridResampler.kt).
  - Clamp Haversine arguments via `a.coerceIn(0.0, 1.0)` before calling `sqrt(1.0 - a)`.
  - Guard all denominators (`unit_price > 0`, `dt > 0`, `dist_km >= floor`) before division.
- **Do Not Pollute Active Trip Metrics with Engine-Off Grace Buffers:** Exclude `ENDING`-state samples (`rpm == 0` during the 90 s shutdown grace window) from `duration_s`, `avg_speed_kmh`, `idle_pct`, and `"0-40"` speed-band totals (or truncate trailing `rpm == 0` samples upon finalization).
- **Compute Per-Event Severities Locally:** When emitting discrete events (e.g., `rich_smoke_limit`, `turbo_overboost`), compute `severity` from the event's own `[startIdx, endIdx]` slice rather than the trip-global extremum.
- **Re-Orthogonalize Dynamic Reference Frames:** In [`ImuOrientationAligner.kt`](../android/core-analytics/src/main/kotlin/com/carlog/analytics/ImuOrientationAligner.kt), project the forward vector perpendicular to the per-sample gravity vector $\hat{g}_i$ and re-normalize the lateral axis $\hat{l}_i = \hat{g}_i \times \hat{f}_{\perp,i}$ so mid-trip phone tilt does not distort lateral acceleration.
- **Avoid Rounding Before Aggregation:** Never multiply already-rounded intermediate values (such as rounded `cost_per_km * distance_km` in [`fuel.py`](../src/carlog/analytics/fuel.py)); keep full floating-point precision until display/export formatting.

---

## 3. OBD-II, ELM327 & KWP2000 Protocol Engineering

### 3.1 Transport Abstraction & Deterministic Replay

- **Keep Hardware Behind `Transport` / `ObdTransport`:** All ELM327 drivers, pollers, and trip state machines must interact exclusively with the transport interface so every real drive can be captured via `RawLoggingTransport` and replayed deterministically offline.
- **Survive Truncated Raw Logs:** Power loss when turning off the ignition commonly leaves a partial final line in `.jsonl` session logs. Both Python's [`ReplayTransport`](../src/carlog/recorder/rawlog.py) and Kotlin's [`JsonlReplayTransport`](../android/core-obd/src/main/kotlin/com/carlog/obd/ObdTransport.kt) should log a warning and skip/stop cleanly on a malformed trailing JSON line rather than crashing the replay.
- **Open Log Files Only After Connection Succeeds:** Open the session `.jsonl` file *after* `inner.open()` succeeds (and include millisecond or UUID suffixes in filenames) so reconnect retries never create empty files or overwrite earlier logs from the same second.

### 3.2 Framing, Initialization & Fault Tolerance

- **Validate AT Initialization Responses:** Inspect return values from `ATZ`, `ATE0`, `ATL0`, `ATS0`, `ATH0`/`ATH1`, and `ATSP*` rather than discarding them. Raise or log explicit errors when an adapter responds with `?` or `ERROR`.
- **Strict Frame Reassembly & Checksums:**
  - Sort and verify sequence continuity (`SN` 1..15 wrap-around) when reassembling ISO-TP multi-frame responses in [`ObdFrameParser.parsePayloads`](../android/core-obd/src/main/kotlin/com/carlog/obd/Kwp2000ElmDriver.kt).
  - Verify the KWP2000 checksum byte and support 4-byte headers (`fmt == 0x80` with explicit length byte) in `unwrapKwpHeaderIfPresent`.
- **Distinguish Transient Timeouts from Link Loss:** A single PID timeout (`TransportTimeoutError` / `NO DATA`) must **not** tear down a live trip and trigger an `ATZ` reconnect cycle. Track consecutive failure counts (e.g., reconnect only after $N$ consecutive timeouts or an explicit I/O/EOF disconnect).
- **Bound Input Read Buffers:** Enforce a maximum response buffer size (e.g., 4–8 KiB) in `SerialTransport.send_command` and `BluetoothRfcommTransport.sendCommand` so a noisy or misconfigured adapter cannot exhaust memory.
- **Explicit Guardrails on ECU Write/Clear Operations:** Mode `04` (`carlog dtc --clear`) resets ECU readiness monitors **and** clears PID `0131` (distance since DTCs cleared), which CarLog relies on for odometer anchoring. Always require explicit confirmation and warn the user of both side effects.

---

## 4. Python Coding Practices

### 4.1 Language Version, Typing & Data Modeling

- **Target Python 3.11+ Idioms Consistently:**
  - Keep `from __future__ import annotations` at the top of modules.
  - Prefer `list[T]`, `dict[K, V]`, `X | None`, `enum.StrEnum`, `datetime.UTC`, and `typing.Self`.
  - Use `pathlib.Path` with explicit `encoding="utf-8"` for all file I/O.
- **Eliminate `dict[str, Any]` for Domain Contracts:**
  - Untyped nested dicts caused real bugs in this repo (for example, [`compute_distance_correction_factor`](../src/carlog/analytics/odometer.py) looked up `tr["stats"].get("raw_distance_km")` instead of `tr["stats"]["trip"]["raw_distance_km"]`).
  - Represent trip summaries, stats payloads, health snapshots, fill-ups, and capabilities using `@dataclass(frozen=True)` or `TypedDict` schemas so `mypy` catches key and nesting mismatches statically.
- **Safe Generic Helpers & Config Validation:**
  - Replace `__dataclass_fields__` and `# type: ignore` in [`config.py`](../src/carlog/config.py) with `TypeVar` + `dataclasses.fields(cls)`.
  - Warn on unknown TOML keys (catches typos in `config/carlog.toml`) and validate numeric bounds (e.g., `baudrate > 0`, `price_per_litre > 0`, `baseline_window >= 1`).
- **Never Use `assert` for Runtime Validation or Type Narrowing:** `python -O` strips `assert` statements. Use explicit `if value is None: raise ValueError(...)` guards instead (e.g., in [`cli.py`](../src/carlog/cli.py) and [`trip.py`](../src/carlog/recorder/trip.py)).

### 4.2 Error Handling, Logging & Resource Management

- **Use Standard `logging` Everywhere:** Introduce module-level loggers (`logger = logging.getLogger(__name__)`) across `src/carlog/`. Use lazy formatting (`logger.warning("PID %s timed out", pid)`) and reserve `rich.Console` strictly for CLI user output.
- **Never Swallow Exceptions Silently:** Replace bare `except TransportError: pass` or `except OSError: pass` blocks with explicit logging (at `DEBUG` for expected optional-PID misses, `WARNING`/`ERROR` for hardware or persistence failures). Remove unused exception classes like `ELMError` or wire them into `ELM327` parsing failures.
- **Close Resources Deterministically:**
  - Implement `__enter__` / `__exit__` and `close()` on `Repository` and manage DB connections in `cli.py` via `with open_repository(...) as repo:`.
  - Ensure retry helpers (such as [`scripts/deep_probe_brezza.py`](../scripts/deep_probe_brezza.py)) always close failed transports/files before retrying.

### 4.3 Daemon Lifecycle & Concurrency

- **Handle `SIGTERM` and `SIGHUP` Gracefully:** In [`daemon.py`](../src/carlog/recorder/daemon.py), register signal handlers that set a shared `threading.Event` stop flag so `systemd`, `kill`, or laptop shutdown triggers the same clean buffer flush and trip finalization as `Ctrl+C`.
- **Use Interruptible Waits:** Replace blocking `time.sleep(backoff_s)` with `stop_event.wait(timeout=backoff_s)` so shutdown is instantaneous and respects `max_duration_s`.
- **Recover Orphaned Trips on Startup:** On daemon startup, detect any trips left in `status = 'active'` with `ended_at IS NULL` from a prior crash, finalize them as `'interrupted'` using their last recorded sample timestamp, and enqueue analytics.
- **Isolate Post-Trip Analytics Failures:** Wrap post-trip analytics in error isolation (or offload to a worker thread) so an analytics bug never aborts live OBD recording, and avoid mutating global `AppConfig` objects in place inside CLI commands.

### 4.4 SQLite Persistence Practices

- **Connection Pragmas:** Keep `journal_mode = WAL`, `foreign_keys = ON`, and `synchronous = NORMAL` in [`storage/db.py`](../src/carlog/storage/db.py), and **add `PRAGMA busy_timeout = 5000`** so concurrent CLI reads/writes do not fail with `database is locked` while `carlog record` is running.
- **Versioned Schema Migrations:** Never blindly overwrite `schema_version` on startup. Read the current version (or `PRAGMA user_version`), reject databases newer than the running binary, and apply ordered, idempotent migration scripts for older versions.
- **Schema Integrity:** Add `ON DELETE CASCADE` on child foreign keys, `CHECK` constraints on enum columns (`trips.status`, `dtc_log.kind`, `fillups.status`/`source`), and `UNIQUE` constraints where appropriate (`vehicles(name)`).
- **Atomic Multi-Step Writes:** Wrap multi-table updates (such as `analyze_and_store_trip` and `replace_trip_events`) in a single `with self.conn:` transaction and use `executemany` for batch inserts.
- **No Write Locks on Read-Only Commands:** Do not run `UPDATE vehicles` inside `_init_ctx()` on read-only commands (`trips`, `summary`, `health`, `export`). Look up existing vehicle records read-only and only write on initialization/mutation commands.
- **Safe Parameterized Queries:**
  - Never build SQL via `str.replace(...)` ([`export.py`](../src/carlog/export.py)) or f-string `LIMIT {int(limit)}` ([`repository.py`](../src/carlog/storage/repository.py)). Use explicit SQL templates and `?` placeholders.
  - Escape `%` and `_` (using `ESCAPE '\'`) in prefix `LIKE` queries, and raise a clear ambiguity error if a short trip ID prefix matches more than one trip.
- **Avoid $O(N^2)$ Recomputations:** When running `recompute --all`, load shared history (trips, odometer anchors, fill-ups, health baselines) once or incrementally rather than re-querying and re-parsing every trip's JSON inside each iteration.

### 4.5 Packaging, Dependencies & Tooling Configuration

- **Single Source of Truth for Dependencies:** Maintain direct runtime and dev dependencies in [`pyproject.toml`](../pyproject.toml) (and remove unused packages like `obd==0.7.3` from [`requirements.txt`](../requirements.txt)). If keeping a lockfile, generate it cleanly with `uv lock` or `pip-compile` rather than committing an unfiltered `pip freeze` that mixes dev and transitive packages or pins `pandas==3.1.2` silently against a `>=2.2` constraint.
- **Add Automated Formatting, Linting & Type Checking:** Standardize on **Ruff** (lint + format), **mypy** (type checking), and **pytest** in `pyproject.toml`:

```toml
[project.optional-dependencies]
dev = [
    "pytest>=8.0",
    "pytest-cov>=5.0",
    "ruff>=0.9",
    "mypy>=1.14",
    "pandas-stubs>=2.2",
    "types-pyserial>=3.5",
    "ELM327-emulator>=3.0.0",
]

[tool.ruff]
target-version = "py311"
line-length = 100
src = ["src", "tests", "scripts"]

[tool.ruff.lint]
select = ["E", "F", "I", "UP", "B", "SIM", "RUF", "S", "PT", "PERF"]
ignore = ["S101"] # allow assert in tests via per-file-ignores if preferred

[tool.ruff.lint.per-file-ignores]
"tests/**" = ["S101", "S105", "S106"]

[tool.mypy]
python_version = "3.11"
strict = true
warn_unused_ignores = true
disallow_untyped_defs = true

[tool.pytest.ini_options]
testpaths = ["tests"]
addopts = "-ra --strict-markers"
```

- Keep one-off hardware scripts like [`scripts/deep_probe_brezza.py`](../scripts/deep_probe_brezza.py) parameterized via CLI flags (no hardcoded `"COM10"`), strictly read-only when documented as read-only, and safe when `capabilities.json` does not yet exist.

---

## 5. Android & Kotlin Coding Practices

### 5.1 Multi-Module & Gradle Hygiene

- **Keep Core Modules Pure JVM:** Never add Android dependencies to `:core-model`, `:core-obd`, or `:core-analytics`. Enable `explicitApi()` on public core libraries so public surface area is intentional.
- **Use Kotlin 2.0 Compiler DSL Consistently:** Replace deprecated `kotlinOptions { jvmTarget = "17" }` in [`android/app/build.gradle.kts`](../android/app/build.gradle.kts) with `kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }` (or `jvmToolchain(17)` across all modules).
- **Keep Dependency Footprint Lean:** Remove unused plugins (`android-library` in [`android/build.gradle.kts`](../android/build.gradle.kts)), remove unused imports, and avoid pulling the entire `material-icons-extended` artifact when only a handful of vector icons are used (prefer bundled Material core icons or local XML vector drawables).
- **Always Pass Explicit `Locale`:** Never call `.format(...)` without `Locale.US` (for protocol/export/machine strings) or `Locale.getDefault()` / `NumberFormat` (for user-facing UI strings).

### 5.2 Coroutines & Structured Concurrency

1. **Never Call `runBlocking` Inside `suspend` Functions or `Dispatchers.IO`:**
   - [`DriveSessionForegroundService.kt`](../android/app/src/main/kotlin/com/carlog/app/service/DriveSessionForegroundService.kt) and [`BackupExportManager.kt`](../android/app/src/main/kotlin/com/carlog/app/data/BackupExportManager.kt) currently bridge synchronous callbacks into Room via `runBlocking`. Make `TripLifecycleMachine` accept `suspend` callbacks (or return sealed `TripAction` events handled directly by the caller's coroutine).
2. **Never Swallow `CancellationException`:**
   - Do not wrap `suspend` calls in bare `runCatching { ... }` (found in [`Kwp2000ElmDriver.kt`](../android/core-obd/src/main/kotlin/com/carlog/obd/Kwp2000ElmDriver.kt), [`DriveSessionForegroundService.kt`](../android/app/src/main/kotlin/com/carlog/app/service/DriveSessionForegroundService.kt), and [`BackupExportManager.kt`](../android/app/src/main/kotlin/com/carlog/app/data/BackupExportManager.kt)).
   - Either use a helper that rethrows cancellation:
     ```kotlin
     inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
         try {
             Result.success(block())
         } catch (ce: CancellationException) {
             throw ce
         } catch (t: Throwable) {
             Result.failure(t)
         }
     ```
   - And wrap suspending `finally` cleanup (especially `transport.close()`) in `withContext(NonCancellable)` so cancellation never leaks an open `BluetoothSocket`.
3. **Own and Cancel Every `CoroutineScope`:**
   - Cancel `FuelPaymentNotificationListener.scope` in `onDestroy()`.
   - Attach a `CoroutineExceptionHandler` to application/service scopes (`CarLogApp.appScope`, `serviceScope`).
   - Bound `BroadcastReceiver.goAsync()` coroutines in [`NotificationActionReceiver`](../android/app/src/main/kotlin/com/carlog/app/service/NotificationHelper.kt) with `withTimeout(8_000)` and guarantee `pendingResult.finish()` inside `finally`.
4. **No Blocking Sleeps or Uncancellable Socket Connects:**
   - Replace `Thread.sleep(15)` in [`BluetoothRfcommTransport.kt`](../android/app/src/main/kotlin/com/carlog/app/service/BluetoothRfcommTransport.kt) with `delay(15)` and `currentCoroutineContext().ensureActive()`.
   - Make `socket.connect()` cancellable by registering an `invokeOnCancellation` / `runInterruptible` hook that closes the socket on cancel.
5. **Inject `CoroutineDispatcher`s & Offload CPU Work:**
   - Inject `ioDispatcher` and `defaultDispatcher` via constructor defaults (`Dispatchers.IO`, `Dispatchers.Default`) for deterministic `kotlinx-coroutines-test` testing.
   - Move CPU-heavy analytics inside [`CarLogViewModel.kt`](../android/app/src/main/kotlin/com/carlog/app/ui/CarLogViewModel.kt) `combine { ... }` flows off the main thread with `.flowOn(defaultDispatcher)`.
6. **Thread-Safe Shared State & Sensor Buffers:**
   - Use `MutableStateFlow.update { ... }` for atomic updates in [`ConfigStore.kt`](../android/app/src/main/kotlin/com/carlog/app/data/ConfigStore.kt).
   - Replace non-atomic `CopyOnWriteArrayList` `toList(); clear()` in [`PhoneSensorCollector.kt`](../android/app/src/main/kotlin/com/carlog/app/service/PhoneSensorCollector.kt) with a synchronized `ArrayDeque` / `ArrayList` buffer swap (or `ConcurrentLinkedQueue` drained element-by-element) so high-rate IMU samples are neither dropped nor causing $O(N)$ array copies per write.
   - Guard concurrent UPI notification deduplication in [`FuelPaymentNotificationListener.kt`](../android/app/src/main/kotlin/com/carlog/app/service/FuelPaymentNotificationListener.kt) with a `Mutex` (and/or a Room uniqueness key).
   - Protect `BluetoothRfcommTransport` socket/stream fields with a lock or `@Volatile` + single-writer discipline.

### 5.3 Android 14/15 Foreground Services, Bluetooth RFCOMM & Background Work

- **Check Runtime Permissions Before `startForeground()`:** On Android 14+ (API 34+), calling `ServiceCompat.startForeground` with `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` or `FOREGROUND_SERVICE_TYPE_LOCATION` without the corresponding runtime permissions (`BLUETOOTH_CONNECT`, `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`, and `ACCESS_BACKGROUND_LOCATION` when started from the background) throws `SecurityException`. Dynamically compute the FGS type bitmask from currently granted permissions and gracefully prompt the user when permissions are missing.
- **Respect Background FGS Launch Exemptions:** On API 31+, `ACTION_ACL_CONNECTED` is not a guaranteed background-FGS exemption. Rely on `CompanionDeviceManager` (`REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND`) for automatic background starts, remove unused `BOOT_COMPLETED` intent filters from [`AndroidManifest.xml`](../android/app/src/main/AndroidManifest.xml), and surface Companion pairing errors to the user instead of swallowing `onFailure`.
- **Stop Services Safely:** Stop [`DriveSessionForegroundService`](../android/app/src/main/kotlin/com/carlog/app/service/DriveSessionForegroundService.kt) using `context.stopService(intent)` (or a bound binder / local signal) rather than `context.startService(stopIntent)`, which can throw `IllegalStateException` from the background.
- **Keep Drive Sessions Alive & Fresh:**
  - Acquire a bounded `PowerManager.PARTIAL_WAKE_LOCK` (with explicit timeout + release in `finally`/`onDestroy`) while `IN_TRIP` so Doze does not stall RFCOMM polling.
  - Observe `configStore.config` reactively and seed `LiveTelemetryAccumulator` with calibrated fuel coefficients and learned gear ratios from `CarLogRepository`.
  - Reset `_liveTelemetry` to an offline/disconnected state when the service stops or loses connection.
- **Offload Sensor Callbacks from Main Thread:** Register `SensorManager` listeners in [`PhoneSensorCollector.kt`](../android/app/src/main/kotlin/com/carlog/app/service/PhoneSensorCollector.kt) on a dedicated `HandlerThread` (and match sampling rate to actual storage needs, e.g., `SENSOR_DELAY_UI` or explicit microsecond period) instead of firing ~150 callbacks/sec on the main looper.
- **Enforce Raw Log Retention:** Implement a rolling retention policy (e.g., max total size or keep last $N$ raw `.jsonl` sessions in `filesDir/raw/`) and buffer writes rather than calling `flush()` synchronously on every single OBD command.
- **Idempotent `WorkManager` Jobs:** Use `enqueueUniqueWork("trip_analytics_$tripId", ExistingWorkPolicy.KEEP, req)` in [`TripAnalyticsWorker.kt`](../android/app/src/main/kotlin/com/carlog/app/service/TripAnalyticsWorker.kt), return `Result.retry()` on transient failures, and only notify on **newly triggered** health alerts from the completed trip rather than re-notifying historical alerts after every drive.

### 5.4 Jetpack Compose UI & Navigation

- **Lifecycle-Aware Flow Collection:** Always use `.collectAsStateWithLifecycle()` (from `androidx.lifecycle:lifecycle-runtime-compose`) instead of `.collectAsState()` so UI collection pauses when the app is backgrounded.
- **Scope State Collection Tightly:** Do not collect 4 Hz `liveTelemetry` at the root `MainActivity` composable. Collect screen-specific `StateFlow`s inside the screen that renders them so non-live tabs and the `NavigationBar` do not recompose 4 times per second.
- **Hoist State & Avoid Recomposition Traps:**
  - Pass immutable UI state + event lambdas into screens (do not pass `CarLogViewModel` into leaf composables like `TripDetailScreen`, and never invoke `viewModel.observeTrip(tripId)` un-`remember`ed inside composition).
  - Wrap list aggregations/filters (`remember(trips) { ... }`) or compute them in the ViewModel on `Dispatchers.Default`.
  - Defer animated state reads into `Modifier.drawBehind` / `Canvas` draw scopes and `remember` `Stroke`/`Path` allocations to prevent per-frame recomposition and GC churn.
- **Modularize Screens & ViewModels:** Split monolithic UI files (`SecondaryScreens.kt`, `LiveDashboardScreen.kt`, `TripsScreens.kt`) into feature packages (`ui/live/`, `ui/trips/`, `ui/health/`, `ui/fuel/`, `ui/settings/`, `ui/components/`) with focused per-feature ViewModels (or a lean DI/Service-Locator factory).
- **Correct Bottom-Bar Navigation & Deep Links:**
  - Use `popUpTo(navController.graph.findStartDestination().id) { saveState = true }`, `launchSingleTop = true`, and `restoreState = true` when switching bottom-bar tabs.
  - Handle `open_trip_id` in both `onCreate()` and `onNewIntent()` so tapping a trip notification works when the app is already running.
- **Localization, Previews, Accessibility & Validation:**
  - Move user-facing text into `res/values/strings.xml` (avoid hardcoded locale/city assumptions like `"Default Hyderabad Diesel"`).
  - Add `@Preview` functions for gauges, cards, and primary screens (empty, loading, active, alert states).
  - Add `Modifier.semantics { contentDescription = ... }` to custom Canvas gauges, sparklines, and status badges.
  - Set `KeyboardOptions(keyboardType = KeyboardType.Decimal)` on numeric fields and disable save actions when required fields are blank or non-positive (`price > 0`, `amount > 0` or `litres > 0`).

### 5.5 Room Database & Backup/Export

- **Export Schemas & Ship Tested Migrations:**
  - Set `exportSchema = true` in [`CarLogDatabase.kt`](../android/app/src/main/kotlin/com/carlog/app/data/CarLogDatabase.kt), configure KSP `arg("room.schemaLocation", "$projectDir/schemas")`, and commit exported JSON schemas to Git.
  - Provide explicit `AutoMigration` or `Migration(from, to)` for every schema bump and verify them with `MigrationTestHelper`. Never use `fallbackToDestructiveMigration()` in an offline-first telemetry app where local DB history is the user's only copy.
- **Use `@Transaction` / `database.withTransaction`:** Wrap all multi-table mutations (`analyzeAndPersistTrip`, `startTrip`, `addFillup`, `ensureDefaultVehicle`, SQLite imports) in a single transaction.
- **Enforce Referential Integrity & Indexes:** Add `ForeignKey` relations on `HealthSnapshotEntity`, `DtcLogEntity`, `FillupEntity`, `OdometerReadingEntity`, and `MaintenanceEntity`, and add an index on `HealthSnapshotEntity(tripId)` to eliminate full table scans on `WHERE tripId = :tripId`.
- **Keep `@Upsert` Over `OnConflictStrategy.REPLACE`:** Preserve the repo's existing good practice in [`CarLogDaos.kt`](../android/app/src/main/kotlin/com/carlog/app/data/CarLogDaos.kt)—`REPLACE` performs a `DELETE + INSERT` that silently cascades and wipes child `samples`/`gps_points`/`imu_samples`.
- **Safe Backups & Streaming Imports (`BackupExportManager.kt`):**
  - Write export archives to a `.tmp` file and atomically rename on completion; prune stale files in `cacheDir/exports/`.
  - Create consistent SQLite backups using `VACUUM INTO ?` (SQLite 3.27+, available on API 30+ / bundled SQLite) or inside an exclusive read-locked transaction instead of copying an active WAL database file byte-for-byte.
  - Stream `.jsonl` imports line-by-line via `BufferedReader.useLines { ... }` instead of `.readLines()` to avoid OOM on large drives.
  - Validate user-supplied SQLite imports (file size, expected tables/columns, try/catch around corrupt files) and restrict [`file_paths.xml`](../android/app/src/main/res/xml/file_paths.xml) to `cacheDir/exports/` only.

### 5.6 Kotlin Static Analysis & Lint Gates

Configure **Android Lint**, **ktlint** (or Spotless), and **detekt** across all Gradle modules and run them in CI:

```kotlin
// android/app/build.gradle.kts
android {
    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = true
        // Catch API 34/35 FGS permission mismatches, DefaultLocale, and unused resources
        error += setOf("DefaultLocale", "ForegroundServicePermission", "MissingPermission")
    }
}
```

Recommended Gradle CI gate:
```bash
./gradlew ktlintCheck detekt lintRelease test --no-daemon --stacktrace
```

---

## 6. Security, Privacy & Release Engineering

### 6.1 Vehicle & Financial PII Protection

- **Never Commit Vehicle Identifiers or Personal Logs:**
  - Fix [`.gitignore`](../.gitignore) to ignore `config/capabilities.json` (which stores the real vehicle VIN), plus `.mypy_cache/`, `.ruff_cache/`, `.coverage`, and `htmlcov/`.
  - Scrub or replace real VINs, GPS coordinates, and merchant names in any fixtures committed to `tests/fixtures/`.
- **Minimize Financial PII in UPI Notification Parsing:**
  - In [`FuelPaymentNotificationListener.kt`](../android/app/src/main/kotlin/com/carlog/app/service/FuelPaymentNotificationListener.kt), prefer `bigText` over truncated `android.text` (combining both safely).
  - Restrict the post-stop payment window asymmetrically (`0 <= timestampMs - lastEngineStopMs <= stopWindowMs`) rather than `abs(...)`, so unrelated payments made *before* stopping are not captured.
  - Resolve the `NON_FUEL_EXCLUSIONS` conflict with `in.amazon.mShop.android.shopping` (Amazon Pay).
  - Avoid storing raw personal payee names under `STOP_WINDOW_ONLY` mode unless matched against known fuel keywords/merchants, and set `NotificationCompat.VISIBILITY_PRIVATE` on pending fill-up notifications in [`NotificationHelper.kt`](../android/app/src/main/kotlin/com/carlog/app/service/NotificationHelper.kt) so payment details are hidden on the lock screen.
- **Prevent Injection in Exports & Terminal Output:**
  - Implement proper RFC 4180 CSV quoting (quotes, commas, newlines) **and** neutralize spreadsheet formula injection by prefixing values starting with `=`, `+`, `-`, `@`, `\t`, or `\r` with `'` in both Python [`export.py`](../src/carlog/export.py) and Android [`BackupExportManager.kt`](../android/app/src/main/kotlin/com/carlog/app/data/BackupExportManager.kt).
  - Escape dynamic text interpolated into Rich markup tags in [`reports.py`](../src/carlog/reports.py) using `rich.markup.escape(...)`.
- **Harden Exported Android Components:** Ensure [`CarModeBroadcastReceiver`](../android/app/src/main/AndroidManifest.xml) only listens for required system broadcasts, validates `intent.action` strictly, and is not unnecessarily exported to untrusted apps.

### 6.2 Release Signing, R8/ProGuard & CI/CD

- **Never Publish Debug-Signed Release APKs:**
  - [`android/app/build.gradle.kts`](../android/app/build.gradle.kts) and [`.github/workflows/release-apk.yml`](../.github/workflows/release-apk.yml) currently fall back to the ephemeral runner debug keystore when release signing secrets are absent. Because each GitHub Actions runner generates a different debug key, sideloading a new release fails signature verification and forces an uninstall (wiping the user's Room database).
  - Fail release tag workflows fast if release keystore secrets are missing, and keep debug-signed builds strictly for local debug/PR artifacts.
- **Tighten R8 Rules & Archive Mapping Files:**
  - Replace the broad `-keep class com.carlog.model.** { *; }` in [`android/app/proguard-rules.pro`](../android/app/proguard-rules.pro) with targeted `@Serializable` / `@Keep` rules so R8 can shrink unused model code.
  - Upload `android/app/build/outputs/mapping/release/mapping.txt` as a workflow artifact on every release so production crash stack traces can be retraced.
- **Add a Dedicated PR CI Workflow:** Add `.github/workflows/ci.yml` triggered on `pull_request` and `push` to `main` that runs:
  1. **Python job:** `ruff check`, `ruff format --check`, `mypy src/`, `pytest -q` (with coverage).
  2. **Android job:** `./gradlew test lintDebug` (plus `ktlintCheck` and `detekt` once configured).
- **Commit & PR Hygiene:** Keep commits focused and atomic, use descriptive conventional prefixes (`fix:`, `feat:`, `refactor:`, `test:`, `docs:`, `chore:`), and include reproduction steps or replay fixture names for any analytics/protocol bug fix.

---

## 7. Testing & Verification Strategy

### 7.1 Testing Pyramid for CarLog

| Level | Python (`tests/`) | Android (`android/*/src/test` & `androidTest`) | What Must Be Tested |
|---|---|---|---|
| **1. Pure Unit Tests** | `pytest` on `obd/`, `analytics/`, `config.py` | JUnit + Truth on `:core-model`, `:core-obd`, `:core-analytics` | PID bit-decoding, KWP2000/ISO-TP framing & checksums, resampling edge cases, `NaN`/clock-jump guards, fuel OLS bounds, gear clustering, Eco Score, MAD drift alerts, config validation |
| **2. Fault-Injection & State Tests** | Mock `Transport` raising timeouts/EOF/garbage | Fake `ObdTransport` + `kotlinx-coroutines-test` | Transient timeout recovery, `multiPid` fallback, `TripLifecycleMachine` grace-window truncation, cancellation cleanup (`BluetoothSocket.close()`), UPI deduplication race |
| **3. Deterministic Replay & Parity** | `city_drive.jsonl`, `highway_drive.jsonl` | Same `.jsonl` fixtures loaded as test resources | 100% deterministic output across repeated runs; **cross-platform golden assertions** verifying Python and Kotlin agree within tolerance on distance, fuel, Eco Score, gears, and alerts |
| **4. Persistence & Migrations** | Temp SQLite DB (`tmp_path`) | Room in-memory DB + `MigrationTestHelper` | `@Upsert` non-cascade behavior, transaction rollback, schema migrations `v1 → vN`, backup/restore ZIP round-trip, corrupt JSONL/SQLite import handling |
| **5. CLI & UI Verification** | Typer `CliRunner` | Compose UI tests (`compose-ui-test-junit4`) + ViewModel Flow tests | Argument validation (e.g., `--price 0`, bad `--format`), `dtc --clear` confirmation prompt, dialog validation, navigation back-stack, notification deep-link |

### 7.2 Test Hygiene Rules

- **Never Pass Silently When Fixtures Are Missing:** In [`Kwp2000AndReplayTest.kt`](../android/core-obd/src/test/kotlin/com/carlog/obd/Kwp2000AndReplayTest.kt) and [`BrezzaAnalyticsTest.kt`](../android/core-analytics/src/test/kotlin/com/carlog/analytics/BrezzaAnalyticsTest.kt), bundle fixtures via test resources or use `Assume.assumeTrue(...)` / fail loudly rather than returning early with a false-green pass.
- **Keep Working Trees Clean:** Tests must write all temporary outputs (SQLite DBs, logs like `elm.log`, exported CSVs/ZIPs) into `tmp_path` / temporary folders, never into the repository root.
- **Avoid Wall-Clock Sleeps in Unit Tests:** Inject virtual clocks (`TestCoroutineScheduler` in Kotlin; injectable clock/monotonic callable in Python) so state-machine grace windows (90 s), reconnect backoffs, and rate-limited polling run in milliseconds.

---

## 8. Code Review Checklist

Use this checklist before merging any PR:

- [ ] **Boundaries:** No SQL outside `Repository`, no `android.*` in `:core-*`, no analytics logic inside `reports.py` or Composables.
- [ ] **Parity:** Any analytics formula, threshold, or event change is reflected in both Python and Kotlin (or documented as platform-specific), and `ALGO_VERSION` is bumped if stored outputs changed.
- [ ] **Numerical Safety:** Inputs checked for `NaN`/`Inf`, zero denominators, bounded resampling grids, and explicit unit suffixes.
- [ ] **Concurrency & Resources:** No `runBlocking` in `suspend` code; `CancellationException` never swallowed; `NonCancellable` cleanup for sockets; DB connections/files closed cleanly; `collectAsStateWithLifecycle()` used in Compose.
- [ ] **Persistence:** Multi-step writes wrapped in transactions; Room schema exported & migrated (no destructive fallback); SQL parameterized with escaped `LIKE` wildcards.
- [ ] **Android Permissions & Lifecycle:** API 34/35 FGS permissions verified before `startForeground()`; no main-thread sensor spam or heavy ViewModel work.
- [ ] **Security & Privacy:** No VINs, raw logs, or PII committed; CSV formulas neutralized; Rich markup escaped; lock-screen notifications marked `VISIBILITY_PRIVATE`.
- [ ] **Tests & Checks:** Unit + edge-case tests added for every bug fix/feature; all Python and Android tests and linters pass cleanly.

---

## 9. Prioritized Hardening Roadmap

Based on an audit of the current codebase, address existing gaps in the following order:

### P0 — Correctness, Crashes & Privacy Bugs
1. **Fix speedo calibration JSON nesting bug (Python):** Read `tr["stats"]["trip"]["raw_distance_km"]` in [`src/carlog/analytics/odometer.py`](../src/carlog/analytics/odometer.py) and update the mocked test structure in [`tests/test_odometer.py`](../tests/test_odometer.py).
2. **Prevent VIN leak in Git:** Add `config/capabilities.json` to [`.gitignore`](../.gitignore).
3. **Fix Android 14/15 FGS `SecurityException`:** Gate `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` and `FOREGROUND_SERVICE_TYPE_LOCATION` on runtime permissions in [`DriveSessionForegroundService.kt`](../android/app/src/main/kotlin/com/carlog/app/service/DriveSessionForegroundService.kt), and properly request/handle `ACCESS_BACKGROUND_LOCATION`.
4. **Fix `BluetoothSocket` leak on cancellation:** Wrap `transport.close()` in `withContext(NonCancellable)` and stop swallowing `CancellationException` via `runCatching` in [`DriveSessionForegroundService.kt`](../android/app/src/main/kotlin/com/carlog/app/service/DriveSessionForegroundService.kt) and [`Kwp2000ElmDriver.kt`](../android/core-obd/src/main/kotlin/com/carlog/obd/Kwp2000ElmDriver.kt).
5. **Fix `NaN` propagation & clock-jump OOM in resamplers:** Edge-fill `gps_speed_kmh` and guard `isFinite()` in [`TimeGridResampler.kt`](../android/core-analytics/src/main/kotlin/com/carlog/analytics/TimeGridResampler.kt); add max-step bounds in both Kotlin and Python [`series.py`](../src/carlog/analytics/series.py).
6. **Exclude 90 s `ENDING` grace samples from active trip stats (Python):** Prevent engine-off parking samples from inflating `duration_s` and `"0-40"` speed bands in [`trip.py`](../src/carlog/recorder/trip.py) / [`trip_stats.py`](../src/carlog/analytics/trip_stats.py).
7. **Fix division-by-zero on fill-up entry:** Validate `unitPrice > 0` in [`cli.py`](../src/carlog/cli.py), [`CarLogRepository.kt`](../android/app/src/main/kotlin/com/carlog/app/data/CarLogRepository.kt), and `AddFillupDialog` ([`MileageScreen.kt`](../android/app/src/main/kotlin/com/carlog/app/ui/MileageScreen.kt)).
8. **Stop publishing debug-signed release APKs:** Require release signing secrets for tagged releases in [`release-apk.yml`](../.github/workflows/release-apk.yml) so users can upgrade in place without losing local Room data.

### P1 — Reliability, Concurrency & Data Durability
1. **Enable Room schema export & migrations:** Set `exportSchema = true` in [`CarLogDatabase.kt`](../android/app/src/main/kotlin/com/carlog/app/data/CarLogDatabase.kt), add `ForeignKey`s and an index on `HealthSnapshotEntity.tripId`, and wrap multi-step Repository writes in `withTransaction`.
2. **Eliminate `runBlocking` in Android services/imports** and replace `Thread.sleep` in [`BluetoothRfcommTransport.kt`](../android/app/src/main/kotlin/com/carlog/app/service/BluetoothRfcommTransport.kt) with cancellable coroutine I/O.
3. **Fix sensor & notification concurrency:** Move `PhoneSensorCollector` to a `HandlerThread` with atomic buffer swap; cancel `FuelPaymentNotificationListener.scope` in `onDestroy()`; add a `Mutex` for UPI deduplication; fix `bigText`, asymmetric time window, `VISIBILITY_PRIVATE`, and Amazon Pay exclusion.
4. **Harden Python daemon & SQLite:** Add `SIGTERM` handling, `PRAGMA busy_timeout`, orphaned-trip recovery, `Repository` context-manager closing, versioned SQLite migrations, and single-transaction `analyze_and_store_trip`.
5. **Fix OBD protocol edge cases:** Distinguish transient timeouts from link drops in Python `daemon.py`; sort/verify ISO-TP sequence numbers and KWP2000 checksums in `Kwp2000ElmDriver.kt`; handle truncated trailing `.jsonl` lines cleanly.
6. **Fix CSV escaping & SQLite backup safety:** Neutralize CSV formula injection in both stacks; use atomic temp files and `VACUUM INTO` in `BackupExportManager.kt`.

### P2 — Tooling, Cross-Platform Parity & Maintainability
1. **Add PR CI workflow (`.github/workflows/ci.yml`):** Enforce Ruff, mypy, pytest, Android Lint, ktlint, detekt, and Gradle unit tests on every PR.
2. **Reconcile Python & Kotlin analytics parity:** Align alternator `p90` voltage, fuel calibration odometer-coverage scaling, event severities, per-event local min/max, live cruise neutral guard, and cross-platform golden replay tests.
3. **Eliminate $O(N^2)$ recomputes** in both Python [`analytics/__init__.py`](../src/carlog/analytics/__init__.py) and Android [`CarLogRepository.kt`](../android/app/src/main/kotlin/com/carlog/app/data/CarLogRepository.kt).
4. **Improve Compose UI ergonomics & performance:** Switch to `collectAsStateWithLifecycle()`, scope 4 Hz telemetry collection to `LiveDashboardScreen`, fix bottom-bar `popUpTo`/`saveState` and `onNewIntent`, extract `strings.xml` resources, add `@Preview`s and accessibility semantics, and split `SecondaryScreens.kt`.
5. **Clean up Python packaging & typing:** Consolidate dependencies in `pyproject.toml`, remove unused `obd==0.7.3` from `requirements.txt`, add `logging`, and replace `dict[str, Any]` payloads with `TypedDict`/dataclasses.
