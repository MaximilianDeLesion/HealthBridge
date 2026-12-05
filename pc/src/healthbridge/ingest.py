"""Batch validation and idempotent storage (docs/PROTOCOL.md, POST /v1/records)."""

from __future__ import annotations

import hashlib
import json
import math
import re
import sqlite3

from healthbridge.db import Tx, log
from healthbridge.timeutil import TimeError, now_ms, parse_iso, to_ms

# hb_watch: watch battery from the HealthBridge watch app via the phone (PROTOCOL.md, «Заряд часов», S8)
SOURCES = ("health_connect", "samsung_sdk", "samsung_export", "hb_watch")
TYPE_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_.\-]{0,63}$")
MAX_ERRORS = 100
WORKOUT_TYPE = "exercise_session"
MAX_DELETED = 5000
MAX_PRESENT_IDS = 20000
# PROTOCOL.md, «Удаления и сверка»: an empty `ids` against this many live records looks like a broken read
RECONCILE_EMPTY_GUARD = 5


class BatchError(Exception):
    """Batch-level failure -> HTTP error response."""

    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message


class ItemError(ValueError):
    pass


def _canon(obj) -> str:
    return json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def _opt_str(v, name: str, max_len: int = 256):
    if v is None:
        return None
    if not isinstance(v, str):
        raise ItemError(f"{name} must be a string")
    return v[:max_len]


def _type(v) -> str:
    if not isinstance(v, str) or not TYPE_RE.match(v):
        raise ItemError("type must match [A-Za-z][A-Za-z0-9_.-]{0,63}")
    return v


def _source(v) -> str:
    if v not in SOURCES:
        raise ItemError("unknown source")
    return v


def _time(v, name: str):
    try:
        return parse_iso(v)
    except TimeError as exc:
        raise ItemError(f"{name}: {exc}") from None


def validate_record(r) -> dict:
    if not isinstance(r, dict):
        raise ItemError("record must be an object")
    source = _source(r.get("source"))
    rtype = _type(r.get("type"))
    rid = r.get("id")
    if isinstance(rid, bool) or not isinstance(rid, (str, int)) or str(rid) == "":
        raise ItemError("id must be a non-empty string")
    rid = str(rid)
    if len(rid) > 256:
        raise ItemError("id longer than 256")
    start = _time(r.get("start"), "start")
    end = None
    if r.get("end") is not None:
        end = _time(r.get("end"), "end")
        if end < start:
            raise ItemError("end before start")
    values = r.get("values", {})
    if values is None:
        values = {}
    if not isinstance(values, dict):
        raise ItemError("values must be an object")
    raw = r.get("raw")
    if raw is not None and not isinstance(raw, dict):
        raise ItemError("raw must be an object")
    if rtype == WORKOUT_TYPE:
        for k in ("laps", "segments"):
            if values.get(k) is not None:
                if not isinstance(values[k], list):
                    raise ItemError(f"values.{k} must be an array")
                if not all(isinstance(x, dict) for x in values[k]):
                    raise ItemError(f"values.{k} items must be objects")
        if values.get("swim") is not None and not isinstance(values["swim"], dict):
            raise ItemError("values.swim must be an object")
    norm = {
        "source": source,
        "type": rtype,
        "id": rid,
        "start": r["start"],
        "end": r.get("end"),
        "start_ms": to_ms(start),
        "end_ms": to_ms(end) if end else None,
        "values": values,
        "device": _opt_str(r.get("device"), "device"),
        "origin_app": _opt_str(r.get("origin_app"), "origin_app"),
        "raw": raw,
    }
    try:
        values_json = _canon(values)
        raw_json = _canon(raw) if raw is not None else None
    except (TypeError, ValueError):
        raise ItemError("values/raw are not valid JSON") from None
    norm["values_json"] = values_json
    norm["raw_json"] = raw_json
    norm["hash"] = hashlib.sha256(
        _canon([norm["start_ms"], norm["end_ms"], values_json, norm["device"], norm["origin_app"], raw_json]).encode()
    ).hexdigest()
    return norm


def _num(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)


def _f(values: dict, *names):
    for n in names:
        v = values.get(n)
        if _num(v):
            return float(v)
    return None


def workout_row(norm: dict) -> dict:
    v = norm["values"]
    sport = v.get("sport") if isinstance(v.get("sport"), str) else None
    duration = _f(v, "duration_s", "active_duration_s")
    if duration is None and norm["end_ms"] is not None:
        duration = (norm["end_ms"] - norm["start_ms"]) / 1000
    distance = _f(v, "distance_m")
    swim = v.get("swim") if isinstance(v.get("swim"), dict) else {}
    if distance is None:
        distance = _f(swim, "distance_m")
    pace = _f(v, "pace_s_per_100m")
    if pace is None and sport and "swim" in sport and distance and duration:
        pace = round(duration / distance * 100, 1)
    laps = v.get("laps") if isinstance(v.get("laps"), list) else None
    segs = v.get("segments") if isinstance(v.get("segments"), list) else None
    return {
        "sport": sport,
        "start_ms": norm["start_ms"],
        "end_ms": norm["end_ms"],
        "duration_s": duration,
        "distance_m": distance,
        "avg_hr_bpm": _f(v, "avg_hr_bpm"),
        "max_hr_bpm": _f(v, "max_hr_bpm"),
        "energy_kcal": _f(v, "energy_kcal"),
        "pace_s_per_100m": pace,
        "laps_json": _canon(laps) if laps is not None else None,
        "segments_json": _canon(segs) if segs is not None else None,
    }


def _upsert_record(conn: sqlite3.Connection, n: dict, device_id: str, batch_id: str, ts: int) -> str:
    row = conn.execute(
        "SELECT id, content_hash, deleted_ms FROM records WHERE source=? AND type=? AND rec_id=?",
        (n["source"], n["type"], n["id"]),
    ).fetchone()
    if row is not None and row["content_hash"] == n["hash"] and row["deleted_ms"] is None:
        return "duplicate"
    if row is None:
        cur = conn.execute(
            'INSERT INTO records (source, type, rec_id, start, "end", start_ms, end_ms, values_json, device,'
            " origin_app, raw_json, content_hash, device_id, batch_id, received_ms, updated_ms)"
            " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (n["source"], n["type"], n["id"], n["start"], n["end"], n["start_ms"], n["end_ms"], n["values_json"],
             n["device"], n["origin_app"], n["raw_json"], n["hash"], device_id, batch_id, ts, ts),
        )
        pk = cur.lastrowid
        result = "inserted"
    else:
        pk = row["id"]
        conn.execute(
            'UPDATE records SET start=?, "end"=?, start_ms=?, end_ms=?, values_json=?, device=?, origin_app=?,'
            " raw_json=?, content_hash=?, device_id=?, batch_id=?, updated_ms=?, deleted_ms=NULL WHERE id=?",
            (n["start"], n["end"], n["start_ms"], n["end_ms"], n["values_json"], n["device"], n["origin_app"],
             n["raw_json"], n["hash"], device_id, batch_id, ts, pk),
        )
        if row["deleted_ms"] is not None:  # the record came back: show its series again
            conn.execute("UPDATE series SET deleted_ms=NULL WHERE source=? AND ref=?", (n["source"], n["id"]))
        result = "updated"
    if n["type"] == WORKOUT_TYPE:
        w = workout_row(n)
        conn.execute(
            "INSERT OR REPLACE INTO workouts (record_id, sport, start_ms, end_ms, duration_s, distance_m,"
            " avg_hr_bpm, max_hr_bpm, energy_kcal, pace_s_per_100m, laps_json, segments_json)"
            " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            (pk, w["sport"], w["start_ms"], w["end_ms"], w["duration_s"], w["distance_m"], w["avg_hr_bpm"],
             w["max_hr_bpm"], w["energy_kcal"], w["pace_s_per_100m"], w["laps_json"], w["segments_json"]),
        )
    return result


def _upsert_point(conn, source, stype, ref, unit, t_str, t_ms, value, value_json, device_id, batch_id, ts) -> str:
    row = conn.execute(
        "SELECT id, value, value_json, unit, deleted_ms FROM series WHERE source=? AND type=? AND ref=? AND t_ms=?",
        (source, stype, ref, t_ms),
    ).fetchone()
    if (row is not None and row["value"] == value and row["value_json"] == value_json and row["unit"] == unit
            and row["deleted_ms"] is None):
        return "duplicate"
    if row is None:
        conn.execute(
            "INSERT INTO series (source, type, ref, t, t_ms, value, value_json, unit, device_id, batch_id,"
            " received_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            (source, stype, ref, t_str, t_ms, value, value_json, unit, device_id, batch_id, ts),
        )
        return "inserted"
    conn.execute(
        "UPDATE series SET t=?, value=?, value_json=?, unit=?, device_id=?, batch_id=?, received_ms=?,"
        " deleted_ms=NULL WHERE id=?",
        (t_str, value, value_json, unit, device_id, batch_id, ts, row["id"]),
    )
    return "updated"


def _mark_deleted(conn: sqlite3.Connection, rows, source: str, ts: int) -> int:
    """Soft-delete records (and the series whose ref is their id). rows: (records.id, rec_id)."""
    n = 0
    for pk, rec_id in rows:
        conn.execute("UPDATE records SET deleted_ms=? WHERE id=? AND deleted_ms IS NULL", (ts, pk))
        conn.execute("UPDATE series SET deleted_ms=? WHERE source=? AND ref=? AND deleted_ms IS NULL",
                     (ts, source, rec_id))
        n += 1
    return n


def delete_by_key(conn: sqlite3.Connection, source: str, rtype: str, rid: str, ts: int) -> int:
    """Delete `rid` and the other sessions of the same SDK point (`rid#2`...). Returns records marked."""
    rows = conn.execute(
        "SELECT id, rec_id FROM records WHERE source=? AND type=? AND deleted_ms IS NULL"
        " AND (rec_id = ? OR substr(rec_id, 1, ?) = ?)",
        (source, rtype, rid, len(rid) + 1, rid + "#"),
    ).fetchall()
    return _mark_deleted(conn, [(r["id"], r["rec_id"]) for r in rows], source, ts)


def reconcile(conn: sqlite3.Connection, source: str, rtype: str, lo_ms: int, hi_ms: int, ids: set[str],
              ts: int) -> int:
    """Records of source/type with start in [lo, hi) that are not in `ids` are soft-deleted."""
    rows = conn.execute(
        "SELECT id, rec_id FROM records WHERE source=? AND type=? AND start_ms >= ? AND start_ms < ?"
        " AND deleted_ms IS NULL", (source, rtype, lo_ms, hi_ms),
    ).fetchall()
    if not ids and len(rows) >= RECONCILE_EMPTY_GUARD:
        raise ItemError(f"empty ids against {len(rows)} records in the window")
    return _mark_deleted(conn, [(r["id"], r["rec_id"]) for r in rows if r["rec_id"] not in ids], source, ts)


def _rid(v) -> str:
    if isinstance(v, bool) or not isinstance(v, (str, int)) or str(v) == "" or len(str(v)) > 256:
        raise ItemError("id must be a non-empty string up to 256 chars")
    return str(v)


def check_batch(body, max_records: int, max_points: int) -> tuple[str, list, list]:
    """Batch-level checks. Returns (batch_id, records, series) or raises BatchError."""
    if not isinstance(body, dict):
        raise BatchError(422, "schema", "batch must be a JSON object")
    batch_id = body.get("batch_id")
    if not isinstance(batch_id, str) or not batch_id or len(batch_id) > 128:
        raise BatchError(422, "schema", "batch_id must be a non-empty string")
    if not isinstance(body.get("device_id"), str) or not body["device_id"]:
        raise BatchError(422, "schema", "device_id must be a non-empty string")
    if body.get("sent_at") is not None:
        try:
            parse_iso(body["sent_at"])
        except TimeError as exc:
            raise BatchError(422, "schema", f"sent_at: {exc}") from None
    records = body.get("records") or []
    series = body.get("series") or []
    if not isinstance(records, list) or not isinstance(series, list):
        raise BatchError(422, "schema", "records and series must be arrays")
    if len(records) > max_records:
        raise BatchError(413, "batch_too_large", f"records={len(records)} > limit {max_records}")
    points = sum(len(s["points"]) for s in series if isinstance(s, dict) and isinstance(s.get("points"), list))
    if points > max_points:
        raise BatchError(413, "batch_too_large", f"points={points} > limit {max_points}")
    deleted = body.get("deleted") or []
    present = body.get("present") or []
    if not isinstance(deleted, list) or not isinstance(present, list):
        raise BatchError(422, "schema", "deleted and present must be arrays")
    if len(deleted) > MAX_DELETED:
        raise BatchError(413, "batch_too_large", f"deleted={len(deleted)} > limit {MAX_DELETED}")
    for p in present:
        if isinstance(p, dict) and isinstance(p.get("ids"), list) and len(p["ids"]) > MAX_PRESENT_IDS:
            raise BatchError(413, "batch_too_large", f"present ids={len(p['ids'])} > limit {MAX_PRESENT_IDS}")
    return batch_id, records, series


def ingest_batch(conn: sqlite3.Connection, body, device_id: str, *, max_records: int = 500,
                 max_points: int = 20000, dry_run: bool = False, remember: bool = True) -> dict:
    """Validate and store one batch. Idempotent by batch_id.

    dry_run=True (POST /v1/dry-run): the same checks and counts in a transaction that is rolled back —
    nothing is stored, not even the batch_id; the response gets "dry_run": true.
    remember=False (archive import, PROTOCOL.md «Источник samsung_export»): the batch_id is neither looked up
    nor stored and no journal line is written — the caller writes one line for the whole import."""
    batch_id, records, series = check_batch(body, max_records, max_points)

    stored = None
    if remember:
        stored = conn.execute("SELECT response_json FROM batches WHERE batch_id=?", (batch_id,)).fetchone()
    if stored is not None:
        if dry_run:
            log(conn, "dry_run", "info", "dry_run_ok", "batch_id already received, stored result returned",
                batch_id, device_id)
            return {**json.loads(stored["response_json"]), "dry_run": True}
        log(conn, "receive", "info", "batch_repeat", "same batch_id, stored result returned", batch_id, device_id)
        return json.loads(stored["response_json"])

    ts = now_ms()
    by_type: dict[str, dict] = {}
    errors: list[dict] = []
    totals = {"accepted": 0, "duplicates": 0, "rejected": 0}
    updated = 0

    def count(t: str, what: str, n: int = 1):
        st = by_type.setdefault(t, {"accepted": 0, "duplicates": 0, "rejected": 0})
        st[what] += n
        totals[what] += n

    def err(index: int, key: str | None, message: str):
        if len(errors) < MAX_ERRORS:
            errors.append({"index": index, "key": key, "code": "schema", "message": message})

    with Tx(conn, rollback=dry_run):
        for i, r in enumerate(records):
            rtype = r.get("type") if isinstance(r, dict) and isinstance(r.get("type"), str) else "unknown"
            try:
                n = validate_record(r)
            except ItemError as exc:
                key = None
                if isinstance(r, dict):
                    key = f"{r.get('source')}/{r.get('type')}/{r.get('id')}"
                count(rtype[:64], "rejected")
                err(i, key, str(exc))
                continue
            res = _upsert_record(conn, n, device_id, batch_id, ts)
            if res == "duplicate":
                count(n["type"], "duplicates")
            else:
                updated += res == "updated"
                count(n["type"], "accepted")

        for si, s in enumerate(series):
            stype = s.get("type") if isinstance(s, dict) and isinstance(s.get("type"), str) else "unknown"
            n_points = len(s["points"]) if isinstance(s, dict) and isinstance(s.get("points"), list) else 1
            try:
                if not isinstance(s, dict):
                    raise ItemError("series must be an object")
                stype = _type(s.get("type"))
                source = _source(s.get("source"))
                ref = s.get("ref")
                if ref is None:
                    ref = ""
                elif isinstance(ref, (str, int)) and not isinstance(ref, bool):
                    ref = str(ref)[:256]
                else:
                    raise ItemError("ref must be a string or null")
                unit = _opt_str(s.get("unit"), "unit", 32)
                if not isinstance(s.get("points"), list):
                    raise ItemError("points must be an array")
            except ItemError as exc:
                count(stype[:64], "rejected", n_points)
                err(si, f"series[{si}]", str(exc))
                continue
            for pi, p in enumerate(s["points"]):
                key = f"{source}/{stype}@{p[0] if isinstance(p, list) and p else '?'}"
                try:
                    if not isinstance(p, list) or len(p) < 2:
                        raise ItemError("point must be [time, value]")
                    t = _time(p[0], "time")
                    v = p[1]
                    if _num(v):
                        value, value_json = float(v), None
                    elif isinstance(v, (dict, list)):
                        value, value_json = None, _canon(v)
                    else:
                        raise ItemError("point value must be a finite number or an object")
                except ItemError as exc:
                    count(stype, "rejected")
                    err(pi, key, str(exc))
                    continue
                res = _upsert_point(conn, source, stype, ref, unit, p[0], to_ms(t), value, value_json,
                                    device_id, batch_id, ts)
                if res == "duplicate":
                    count(stype, "duplicates")
                else:
                    updated += res == "updated"
                    count(stype, "accepted")

        by_key = by_present = n_unknown = n_present = n_refused = 0
        for di, d in enumerate(body.get("deleted") or []):
            try:
                if not isinstance(d, dict):
                    raise ItemError("deleted item must be an object")
                src, dtype, did = _source(d.get("source")), _type(d.get("type")), _rid(d.get("id"))
            except ItemError as exc:
                err(di, f"deleted[{di}]", str(exc))
                continue
            k = delete_by_key(conn, src, dtype, did, ts)
            by_key += k
            n_unknown += k == 0
        for pi, p in enumerate(body.get("present") or []):
            try:
                if not isinstance(p, dict):
                    raise ItemError("present item must be an object")
                src, ptype = _source(p.get("source")), _type(p.get("type"))
                lo, hi = _time(p.get("from"), "from"), _time(p.get("to"), "to")
                if hi < lo:
                    raise ItemError("to before from")
                if not isinstance(p.get("ids"), list):
                    raise ItemError("ids must be an array")
                ids = {_rid(x) for x in p["ids"]}
                by_present += reconcile(conn, src, ptype, to_ms(lo), to_ms(hi), ids, ts)
                n_present += 1
            except ItemError as exc:
                n_refused += 1
                if len(errors) < MAX_ERRORS:
                    code = "reconcile_refused" if "empty ids" in str(exc) else "schema"
                    errors.append({"index": pi, "key": f"present[{pi}]", "code": code, "message": str(exc)})
                continue

        n_deleted = by_key + by_present
        response = {"batch_id": batch_id, **totals, "deleted": n_deleted, "deleted_by_key": by_key,
                    "deleted_by_present": by_present, "deleted_unknown": n_unknown, "present": n_present,
                    "present_refused": n_refused, "by_type": by_type, "errors": errors}
        if not remember:
            return {**response, "dry_run": True} if dry_run else response
        conn.execute(
            "INSERT INTO batches (batch_id, device_id, received_ms, response_json) VALUES (?,?,?,?)",
            (batch_id, device_id, ts, _canon(response)),
        )
        types_msg = ",".join(f"{t}:{c['accepted']}/{c['duplicates']}/{c['rejected']}" for t, c in by_type.items())
        n_del_items = len(body.get("deleted") or [])
        n_present_items = len(body.get("present") or [])
        del_msg = ""
        if n_del_items or n_present_items:
            del_msg = (f" deleted_items={n_del_items} deleted={n_deleted} (by_key={by_key} by_present={by_present})"
                       f" deleted_unknown={n_unknown} present={n_present}/{n_present_items} present_refused={n_refused}")
        log(conn, "receive", "warn" if totals["rejected"] or n_refused else "info", "batch_ok",
            (f"accepted={totals['accepted']} duplicates={totals['duplicates']} rejected={totals['rejected']}"
             f" updated={updated}{del_msg} types={types_msg}")[:1000],
            batch_id, device_id)
    if dry_run:  # the log line above was rolled back together with the data
        log(conn, "dry_run", "warn" if totals["rejected"] or n_refused else "info", "dry_run_ok",
            (f"nothing stored: accepted={totals['accepted']} duplicates={totals['duplicates']}"
             f" rejected={totals['rejected']}{del_msg} types={types_msg}")[:1000], batch_id, device_id)
        return {**response, "dry_run": True}
    return response


def deleted_summary(conn: sqlite3.Connection, before_ms: int) -> dict:
    """What purge_deleted would remove: soft-deleted records by type and hidden series points."""
    by_type = {r["type"]: r["n"] for r in conn.execute(
        "SELECT type, COUNT(*) n FROM records WHERE deleted_ms IS NOT NULL AND deleted_ms < ? GROUP BY type"
        " ORDER BY type", (before_ms,))}
    points = conn.execute("SELECT COUNT(*) n FROM series WHERE deleted_ms IS NOT NULL AND deleted_ms < ?",
                          (before_ms,)).fetchone()["n"]
    return {"records": by_type, "points": points}


def purge_deleted(conn: sqlite3.Connection, before_ms: int) -> dict:
    """Remove for good what was soft-deleted before `before_ms` (workouts rows go with their records)."""
    with Tx(conn):
        summary = deleted_summary(conn, before_ms)
        conn.execute("DELETE FROM series WHERE deleted_ms IS NOT NULL AND deleted_ms < ?", (before_ms,))
        conn.execute("DELETE FROM records WHERE deleted_ms IS NOT NULL AND deleted_ms < ?", (before_ms,))
        log(conn, "purge", "info", "deleted_purged",
            f"records={sum(summary['records'].values())} points={summary['points']}")
    return summary
