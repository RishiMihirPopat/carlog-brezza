"""SQLite database connection setup (WAL mode, foreign keys, busy_timeout) and versioned migrations."""

from __future__ import annotations

from collections.abc import Callable
from pathlib import Path
import sqlite3

CURRENT_SCHEMA_VERSION = 1
SCHEMA_VERSION = str(CURRENT_SCHEMA_VERSION)

# Ordered forward migrations: target_version -> migration callable(conn)
MIGRATIONS: dict[int, Callable[[sqlite3.Connection], None]] = {}


def open_db(db_path: str | Path, busy_timeout_ms: int = 5000) -> sqlite3.Connection:
    """Open or create the CarLog SQLite database with WAL journaling, busy_timeout, and schema."""
    path_str = str(db_path)
    if path_str != ":memory:":
        p = Path(path_str)
        p.parent.mkdir(parents=True, exist_ok=True)

    conn = sqlite3.connect(path_str, timeout=max(1.0, busy_timeout_ms / 1000.0))
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON;")
    conn.execute(f"PRAGMA busy_timeout = {int(busy_timeout_ms)};")
    if path_str != ":memory:":
        conn.execute("PRAGMA journal_mode = WAL;")
        conn.execute("PRAGMA synchronous = NORMAL;")

    init_schema(conn)
    return conn


def get_schema_version(conn: sqlite3.Connection) -> int | None:
    """Return the stored integer schema_version, or None if the database is uninitialized."""
    table_exists = conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'schema_meta'"
    ).fetchone()
    if table_exists is None:
        return None
    row = conn.execute(
        "SELECT value FROM schema_meta WHERE key = 'schema_version'"
    ).fetchone()
    if row is None:
        return None
    try:
        return int(str(row["value"]).strip())
    except ValueError as exc:
        raise RuntimeError(f"Invalid schema_version in database: {row['value']!r}") from exc


def init_schema(conn: sqlite3.Connection) -> None:
    existing_version = get_schema_version(conn)
    if existing_version is not None and existing_version > CURRENT_SCHEMA_VERSION:
        raise RuntimeError(
            f"Database schema version {existing_version} is newer than supported "
            f"version {CURRENT_SCHEMA_VERSION}. Please upgrade CarLog."
        )

    schema_file = Path(__file__).resolve().parent / "schema.sql"
    sql = schema_file.read_text(encoding="utf-8")

    if existing_version is None:
        conn.executescript(sql)
        conn.execute(
            "INSERT OR REPLACE INTO schema_meta(key, value) VALUES ('schema_version', ?)",
            (SCHEMA_VERSION,),
        )
        conn.commit()
        return

    # Apply any incremental forward migrations atomically
    version = existing_version
    while version < CURRENT_SCHEMA_VERSION:
        next_version = version + 1
        migrator = MIGRATIONS.get(next_version)
        if migrator is None:
            raise RuntimeError(
                f"Missing SQLite migration from version {version} to {next_version}"
            )
        try:
            migrator(conn)
            conn.execute(
                "INSERT OR REPLACE INTO schema_meta(key, value) VALUES ('schema_version', ?)",
                (str(next_version),),
            )
            conn.commit()
        except BaseException:
            conn.rollback()
            raise
        version = next_version

    # Ensure idempotent tables/indexes exist without modifying schema_version
    conn.executescript(sql)
