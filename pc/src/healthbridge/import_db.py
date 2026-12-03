"""healthbridge import-db <copy of the PC's healthbridge.db>: move the history to the server (S10).

Idempotent: records are matched by their key (source, type, id) — missing ones are added, ones changed later on the PC
(newer updated_ms) are updated, the rest are left alone; series points by (source, type, ref, time). Devices, pairing
keys, batches and the journal are not copied: the phone pairs with the server anew."""

from __future__ import annotations

import sqlite3
from pathlib import Path

from healthbridge.config import Settings
from healthbridge.db import Tx, connect_ro, connect_rw, has_column, log

REC_COLS = ("source", "type", "rec_id", "start", "end", "start_ms", "end_ms", "values_json", "device", "origin_app",
            "raw_json", "content_hash", "device_id", "batch_id", "received_ms", "updated_ms", "deleted_ms")
SER_COLS = ("source", "type", "ref", "t", "t_ms", "value", "value_json", "unit", "device_id", "batch_id",
            "received_ms", "deleted_ms")
WK_COLS = ("sport", "start_ms", "end_ms", "duration_s", "distance_m", "avg_hr_bpm", "max_hr_bpm", "energy_kcal",
           "pace_s_per_100m", "laps_json", "segments_json")
CHUNK = 5000


class ImportDbError(Exception):
    pass


def _q(cols) -> str:
    return ", ".join(f'"{c}"' for c in cols)


def _select(src: sqlite3.Connection, table: str, cols) -> str:
    """Columns missing in an older schema (v1 has no deleted_ms) are read as NULL."""
    return ", ".join(f'"{c}"' if has_column(src, table, c) else f'NULL AS "{c}"' for c in cols)


def open_source(path: Path) -> sqlite3.Connection:
    if not path.is_file():
        raise ImportDbError(f"Файл не найден: {path}")
    try:
        src = connect_ro(path)
        tables = {r[0] for r in src.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    except sqlite3.Error as exc:
        raise ImportDbError(f"Это не база HealthBridge (SQLite не открывается): {type(exc).__name__}") from None
    if not {"records", "series"} <= tables:
        src.close()
        raise ImportDbError("Это не база HealthBridge: нет таблиц records и series")
    return src


def run(settings: Settings, path: Path, *, dry_run: bool = False) -> dict:
    try:
        same_file = path.resolve() == settings.db_path.resolve()
    except OSError:
        same_file = False
    if same_file:
        raise ImportDbError("Это и есть база сервера: укажите копию базы с ПК")
    src = open_source(path)
    dst = connect_rw(settings.db_path)
    try:
        return _copy(src, dst, dry_run)
    finally:
        src.close()
        dst.close()


def _copy(src: sqlite3.Connection, dst: sqlite3.Connection, dry_run: bool) -> dict:
    rec_counts: dict[str, dict[str, int]] = {}
    ser_counts: dict[str, dict[str, int]] = {}
    workouts = 0
    has_workouts = bool(src.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='workouts'").fetchone())
    rec_sql = f"SELECT id, {_select(src, 'records', REC_COLS)} FROM records ORDER BY id"
    ins_rec = f"INSERT INTO records ({_q(REC_COLS)}) VALUES ({', '.join('?' * len(REC_COLS))})"
    upd_rec = (f"UPDATE records SET {', '.join(f'{_q([c])}=?' for c in REC_COLS[3:])} "
               "WHERE source=? AND type=? AND rec_id=?")
    ins_wk = f"INSERT OR REPLACE INTO workouts (record_id, {_q(WK_COLS)}) VALUES (?, {', '.join('?' * len(WK_COLS))})"
    with Tx(dst, rollback=dry_run):
        for row in src.execute(rec_sql):
            vals = tuple(row[c] for c in REC_COLS)
            c = rec_counts.setdefault(row["type"], {"new": 0, "updated": 0, "same": 0})
            cur = dst.execute("SELECT id, content_hash, updated_ms, deleted_ms FROM records"
                              " WHERE source=? AND type=? AND rec_id=?", vals[:3]).fetchone()
            if cur is None:
                new_id = dst.execute(ins_rec, vals).lastrowid
                c["new"] += 1
            elif ((cur["content_hash"] != row["content_hash"] or cur["deleted_ms"] != row["deleted_ms"])
                  and (row["updated_ms"] or 0) > (cur["updated_ms"] or 0)):
                dst.execute(upd_rec, vals[3:] + vals[:3])
                dst.execute("DELETE FROM workouts WHERE record_id=?", (cur["id"],))
                new_id = cur["id"]
                c["updated"] += 1
            else:
                c["same"] += 1
                continue
            if has_workouts:
                wk = src.execute(f"SELECT {_q(WK_COLS)} FROM workouts WHERE record_id=?", (row["id"],)).fetchone()
                if wk is not None:
                    dst.execute(ins_wk, (new_id, *tuple(wk)))
                    workouts += 1

        ser_sql = f"SELECT {_select(src, 'series', SER_COLS)} FROM series ORDER BY id"
        ins_ser = (f"INSERT INTO series ({_q(SER_COLS)}) VALUES ({', '.join('?' * len(SER_COLS))})"
                   " ON CONFLICT(source, type, ref, t_ms) DO NOTHING")
        mark_del = ("UPDATE series SET deleted_ms=? WHERE source=? AND type=? AND ref=? AND t_ms=?"
                    " AND deleted_ms IS NULL")
        cursor = src.execute(ser_sql)
        while True:
            rows = cursor.fetchmany(CHUNK)
            if not rows:
                break
            for r in rows:
                c = ser_counts.setdefault(r["type"], {"new": 0, "same": 0})
                if dst.execute(ins_ser, tuple(r[k] for k in SER_COLS)).rowcount == 1:
                    c["new"] += 1
                else:
                    c["same"] += 1
                    if r["deleted_ms"] is not None:
                        dst.execute(mark_del, (r["deleted_ms"], r["source"], r["type"], r["ref"], r["t_ms"]))
        totals = {k: sum(v[k] for v in rec_counts.values()) for k in ("new", "updated", "same")}
        points_new = sum(v["new"] for v in ser_counts.values())
        log(dst, "import", "info", "import_db_ok" if not dry_run else "import_db_dry_run",
            f"records new={totals['new']} updated={totals['updated']} same={totals['same']};"
            f" points new={points_new}; workouts={workouts}; types={len(rec_counts) + len(ser_counts)}")
    return {"records": dict(sorted(rec_counts.items())), "series": dict(sorted(ser_counts.items())),
            "workouts": workouts, "dry_run": dry_run}
