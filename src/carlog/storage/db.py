"""SQLite database connection setup (WAL mode, foreign keys) and schema initialization."""

from __future__ import annotations

from pathlib import Path
import sqlite3

SCHEMA_VERSION = "1"


def open_db(db_path: str | Path) -> sqlite3.Connection:
    """Open or create the CarLog SQLite database with WAL journaling and schema applied."""
    path_str = str(db_path)
    if path_str != ":memory:":
        p = Path(path_str)
        p.parent.mkdir(parents=True, exist_ok=True)

    conn = sqlite3.connect(path_str)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON;")
    if path_str != ":memory:":
        conn.execute("PRAGMA journal_mode = WAL;")
        conn.execute("PRAGMA synchronous = NORMAL;")

    init_schema(conn)
    return conn


def init_schema(conn: sqlite3.Connection) -> None:
    schema_file = Path(__file__).resolve().parent / "schema.sql"
    sql = schema_file.read_text(encoding="utf-8")
    conn.executescript(sql)
    conn.execute(
        "INSERT OR REPLACE INTO schema_meta(key, value) VALUES ('schema_version', ?)",
        (SCHEMA_VERSION,),
    )
    conn.commit()
