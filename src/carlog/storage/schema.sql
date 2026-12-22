-- Every entity table uses UUID primary keys + created_at / updated_at for future cloud/Android sync.

CREATE TABLE IF NOT EXISTS schema_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS vehicles (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    vin TEXT,
    fuel TEXT NOT NULL,
    transmission TEXT NOT NULL,
    engine_cc INTEGER NOT NULL,
    tank_litres REAL NOT NULL,
    capabilities_json TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS trips (
    id TEXT PRIMARY KEY,
    vehicle_id TEXT NOT NULL REFERENCES vehicles(id),
    started_at TEXT NOT NULL,
    ended_at TEXT,
    status TEXT NOT NULL,               -- active | complete | interrupted
    distance_km REAL,
    fuel_l_est REAL,
    fuel_method TEXT,
    odo_start_est REAL,
    ecu_dist_start_km REAL,
    ecu_dist_end_km REAL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_trips_vehicle_started ON trips(vehicle_id, started_at);

CREATE TABLE IF NOT EXISTS samples (
    trip_id TEXT NOT NULL REFERENCES trips(id),
    t REAL NOT NULL,
    pid TEXT NOT NULL,
    value REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_samples_trip_t ON samples(trip_id, t);
CREATE INDEX IF NOT EXISTS ix_samples_trip_pid ON samples(trip_id, pid);

CREATE TABLE IF NOT EXISTS events (
    id TEXT PRIMARY KEY,
    trip_id TEXT NOT NULL REFERENCES trips(id),
    t_start REAL NOT NULL,
    t_end REAL NOT NULL,
    type TEXT NOT NULL,
    severity REAL NOT NULL,
    details_json TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_events_trip ON events(trip_id);

CREATE TABLE IF NOT EXISTS trip_stats (
    trip_id TEXT PRIMARY KEY REFERENCES trips(id),
    stats_json TEXT NOT NULL,
    algo_version INTEGER NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS health_snapshots (
    id TEXT PRIMARY KEY,
    vehicle_id TEXT NOT NULL REFERENCES vehicles(id),
    trip_id TEXT REFERENCES trips(id),
    t TEXT NOT NULL,
    metric TEXT NOT NULL,
    value REAL NOT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_health_vehicle_metric_t ON health_snapshots(vehicle_id, metric, t);

CREATE TABLE IF NOT EXISTS dtc_log (
    id TEXT PRIMARY KEY,
    vehicle_id TEXT NOT NULL REFERENCES vehicles(id),
    code TEXT NOT NULL,
    kind TEXT NOT NULL,                 -- stored | pending | permanent
    first_seen TEXT NOT NULL,
    last_seen TEXT NOT NULL,
    cleared_at TEXT,
    freeze_frame_json TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_dtc_vehicle_code ON dtc_log(vehicle_id, code, kind);

CREATE TABLE IF NOT EXISTS fillups (
    id TEXT PRIMARY KEY,
    vehicle_id TEXT NOT NULL REFERENCES vehicles(id),
    t TEXT NOT NULL,
    odometer_km REAL,
    odometer_source TEXT NOT NULL,      -- entered | estimated
    litres REAL NOT NULL,
    amount REAL,
    price_per_litre REAL NOT NULL,
    full_tank INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL,               -- pending | confirmed
    source TEXT NOT NULL,               -- manual | fuel_level | payment
    fuel_level_before REAL,
    fuel_level_after REAL,
    notes TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_fillups_vehicle_t ON fillups(vehicle_id, t);

CREATE TABLE IF NOT EXISTS odometer_readings (
    id TEXT PRIMARY KEY,
    vehicle_id TEXT NOT NULL REFERENCES vehicles(id),
    t TEXT NOT NULL,
    odometer_km REAL NOT NULL,
    ecu_distance_km REAL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_odo_vehicle_t ON odometer_readings(vehicle_id, t);

CREATE TABLE IF NOT EXISTS maintenance (
    id TEXT PRIMARY KEY,
    vehicle_id TEXT NOT NULL REFERENCES vehicles(id),
    item TEXT NOT NULL,
    interval_km REAL,
    interval_days INTEGER,
    last_done_km REAL,
    last_done_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
