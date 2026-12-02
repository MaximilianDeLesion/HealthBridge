"""SQLite store. Data types are not hard-coded in the schema (TZ P-5)."""

from __future__ import annotations

import sqlite3
from pathlib import Path

SCHEMA_VERSION = 2

SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (
    key TEXT PRIMARY KEY,
    value TEXT
);

-- Ordinary records of any type: steps, weight, sleep, exercise_session ...
CREATE TABLE IF NOT EXISTS records (
    id INTEGER PRIMARY KEY,
    source TEXT NOT NULL,
    type TEXT NOT NULL,
    rec_id TEXT NOT NULL,
    start TEXT NOT NULL,
    "end" TEXT,
    start_ms INTEGER NOT NULL,
    end_ms INTEGER,
    values_json TEXT NOT NULL DEFAULT '{}',
    device TEXT,
    origin_app TEXT,
    raw_json TEXT,
    content_hash TEXT NOT NULL,
    device_id TEXT,
    batch_id TEXT,
    received_ms INTEGER NOT NULL,
    updated_ms INTEGER NOT NULL,
    deleted_ms INTEGER,  -- soft delete (PROTOCOL.md, «Удаления и сверка»); purge-deleted removes for good
    UNIQUE (source, type, rec_id)
);
CREATE INDEX IF NOT EXISTS records_type_start ON records (type, start_ms);

-- Sample series: heart rate and the like. ref = '' when the series has no parent record.
CREATE TABLE IF NOT EXISTS series (
    id INTEGER PRIMARY KEY,
    source TEXT NOT NULL,
    type TEXT NOT NULL,
    ref TEXT NOT NULL DEFAULT '',
    t TEXT NOT NULL,
    t_ms INTEGER NOT NULL,
    value REAL,
    value_json TEXT,
    unit TEXT,
    device_id TEXT,
    batch_id TEXT,
    received_ms INTEGER NOT NULL,
    deleted_ms INTEGER,  -- hidden with its parent record (ref)
    UNIQUE (source, type, ref, t_ms)
);
CREATE INDEX IF NOT EXISTS series_type_t ON series (type, t_ms);

-- Workouts derived from exercise_session records, with laps and segments.
CREATE TABLE IF NOT EXISTS workouts (
    record_id INTEGER PRIMARY KEY REFERENCES records(id) ON DELETE CASCADE,
    sport TEXT,
    start_ms INTEGER NOT NULL,
    end_ms INTEGER,
    duration_s REAL,
    distance_m REAL,
    avg_hr_bpm REAL,
    max_hr_bpm REAL,
    energy_kcal REAL,
    pace_s_per_100m REAL,
    laps_json TEXT,
    segments_json TEXT
);
CREATE INDEX IF NOT EXISTS workouts_start ON workouts (start_ms);

-- Receiver step log for the phone's debug screen. No health values here (TZ S-7).
CREATE TABLE IF NOT EXISTS sync_log (
    id INTEGER PRIMARY KEY,
    at TEXT NOT NULL,
    at_ms INTEGER NOT NULL,
    step TEXT NOT NULL,
    level TEXT NOT NULL,
    code TEXT NOT NULL,
    message TEXT,
    batch_id TEXT,
    device_id TEXT
);

CREATE TABLE IF NOT EXISTS devices (
    device_id TEXT PRIMARY KEY,
    name TEXT,
    token_sha256 TEXT NOT NULL UNIQUE,
    paired_at TEXT NOT NULL,
    last_seen_at TEXT,
    revoked_at TEXT
);

CREATE TABLE IF NOT EXISTS pair_keys (
    key_sha256 TEXT PRIMARY KEY,
    created_ms INTEGER NOT NULL,
    expires_ms INTEGER NOT NULL,
    used_ms INTEGER,
    device_id TEXT
);

-- Stored responses, so a repeated batch_id returns the same result.
CREATE TABLE IF NOT EXISTS batches (
    batch_id TEXT PRIMARY KEY,
    device_id TEXT,
    received_ms INTEGER NOT NULL,
    response_json TEXT NOT NULL
);
"""


def _configure(conn: sqlite3.Connection) -> None:
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA busy_timeout = 10000")
    conn.execute("PRAGMA foreign_keys = ON")


def connect_rw(path: Path) -> sqlite3.Connection:
    """Writer connection (receiver, CLI). Creates the schema if needed."""
    path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(path), timeout=10, isolation_level=None, check_same_thread=False)
    _configure(conn)
    # Rollback journal, not WAL: the MCP reader may run inside the MSIX container of
    # Claude Desktop, where writes to the -shm file could be redirected.
    conn.execute("PRAGMA journal_mode = DELETE")
    conn.executescript(SCHEMA)
    _migrate(conn)
    conn.execute(
        "INSERT OR REPLACE INTO meta (key, value) VALUES ('schema_version', ?)", (str(SCHEMA_VERSION),)
    )
    return conn


def has_column(conn: sqlite3.Connection, table: str, column: str) -> bool:
    return any(r[1] == column for r in conn.execute(f"PRAGMA table_info({table})"))


def _migrate(conn: sqlite3.Connection) -> None:
    """v1 -> v2: soft-delete columns. Idempotent."""
    for table in ("records", "series"):
        if not has_column(conn, table, "deleted_ms"):
            conn.execute(f"ALTER TABLE {table} ADD COLUMN deleted_ms INTEGER")
    conn.execute("CREATE INDEX IF NOT EXISTS series_ref ON series (source, ref) WHERE ref != ''")


def connect_ro(path: Path) -> sqlite3.Connection:
    """Read-only connection (MCP server)."""
    uri = path.resolve().as_uri() + "?mode=ro"
    conn = sqlite3.connect(uri, uri=True, timeout=10, check_same_thread=False)
    _configure(conn)
    conn.execute("PRAGMA query_only = ON")
    return conn


class Tx:
    """BEGIN IMMEDIATE ... COMMIT/ROLLBACK for autocommit-mode connections.

    rollback=True always rolls back (dry run: everything is checked and counted, nothing stays)."""

    def __init__(self, conn: sqlite3.Connection, rollback: bool = False):
        self.conn = conn
        self.rollback = rollback

    def __enter__(self):
        self.conn.execute("BEGIN IMMEDIATE")
        return self.conn

    def __exit__(self, exc_type, exc, tb):
        if exc_type is None and not self.rollback:
            self.conn.execute("COMMIT")
        else:
            self.conn.execute("ROLLBACK")
        return False


def log(conn: sqlite3.Connection, step: str, level: str, code: str, message: str = "",
        batch_id: str | None = None, device_id: str | None = None) -> None:
    from healthbridge.timeutil import now_iso, now_ms

    conn.execute(
        "INSERT INTO sync_log (at, at_ms, step, level, code, message, batch_id, device_id)"
        " VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        (now_iso(), now_ms(), step, level, code, message, batch_id, device_id),
    )
    # The same line goes to receiver.log («Открыть журнал» in the tray): codes and counters, no health values.
    import logging

    lvl = {"warn": logging.WARNING, "error": logging.ERROR}.get(level, logging.INFO)
    hint = CODE_HINTS.get(code)
    logging.getLogger("healthbridge.journal").log(
        lvl, "%s %s%s%s%s", step, code, f" batch={batch_id[:8]}" if batch_id else "",
        f": {message}" if message else "", f" — {hint}" if hint else "")


# Plain-language hints for the tray log (receiver.log); the phone shows its own Russian texts.
CODE_HINTS = {
    "unauthorized": "телефон не сопряжён или отозван: сопрягите заново («Сопрячь телефон…»)",
    "forbidden_network": "запрос не из локальной сети этого ПК — отклонён",
    "schema": "пакет или часть записей не прошли проверку формата",
    "batch_too_large": "пакет больше лимита: уменьшите размер пакета на телефоне",
    "unsupported_encoding": "тело не JSON или неизвестное сжатие",
    "internal": "внутренняя ошибка приёмника — см. traceback выше",
    "reconcile_refused": "сверка удалений отклонена: чтение на телефоне было неполным",
}
