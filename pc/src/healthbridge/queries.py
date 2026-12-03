"""Read-only queries behind the MCP tools (TZ P-9..P-11).

Answers are compact dicts with units in field names; every list is capped (P-11).
"""

from __future__ import annotations

import json
import math
import re
import socket
import sqlite3
from datetime import date, timedelta

from healthbridge.config import Settings
from healthbridge.db import has_column
from healthbridge.timeutil import (
    TimeError, day_bounds_ms, ms_to_iso, now_ms, parse_bound, parse_date,
)

DAY_MS = 86_400_000
# PROTOCOL.md, «Дедупликация с Health Connect»: Samsung Health records that came via Health Connect are hidden
# when the SDK delivered the same type; daily sums take one source per day, the SDK first.
SAMSUNG_ORIGINS = ("com.sec.android.app.shealth",)
PREFERRED_SOURCE = "samsung_sdk"
# PROTOCOL.md, «Приоритет SDK»: archive data of a type are hidden from the SDK's earliest data of that type on
EXPORT_SOURCE = "samsung_export"
SAFE_TYPE = re.compile(r"^[A-Za-z][A-Za-z0-9_.\-]{0,63}$")
# (type, json field, day name, period name) averaged in the summaries
AVERAGES = [
    ("resting_heart_rate", "bpm", "resting_hr_bpm", "resting_hr_avg_bpm"),
    ("energy_score", "score", "energy_score", "energy_score_avg"),
    ("stress", "score", "stress_avg", "stress_avg"),
    ("heart_rate_variability", "rmssd_ms", "hrv_rmssd_ms", "hrv_rmssd_avg_ms"),
    ("respiratory_rate", "avg_breaths_per_min", "respiratory_rate_per_min", "respiratory_rate_avg_per_min"),
]
# metric -> candidate (type, field) pairs; for one source and day the first candidate with data wins
DAILY_SUMS = {
    "steps": [("steps", "count")],
    "distance_m": [("activity_summary", "distance_m"), ("distance", "distance_m")],
    "active_energy_kcal": [("activity_summary", "active_energy_kcal"), ("active_calories_burned", "energy_kcal")],
}


class QueryError(ValueError):
    pass


def _r(v, nd: int = 1):
    if v is None:
        return None
    if isinstance(v, float):
        if not math.isfinite(v):
            return None
        v = round(v, nd)
        return int(v) if v.is_integer() else v
    return v


def _compact(d: dict) -> dict:
    return {k: _r(v) for k, v in d.items() if v is not None}


def _local_key(col: str, group_by: str) -> str:
    day = f"date({col}/1000, 'unixepoch', 'localtime')"
    if group_by == "day":
        return day
    if group_by == "week":  # Monday of the ISO week
        return f"date({col}/1000, 'unixepoch', 'localtime', 'weekday 0', '-6 days')"
    if group_by == "month":
        return f"strftime('%Y-%m', {col}/1000, 'unixepoch', 'localtime')"
    raise QueryError("group_by must be 'week' or 'month'")


def _period_of_day(day: str, group_by: str) -> str:
    if group_by == "day":
        return day
    if group_by == "week":
        d = date.fromisoformat(day)
        return (d - timedelta(days=d.weekday())).isoformat()
    return day[:7]


def _num(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)


def swim_summary(swim, laps: list, duration_s) -> dict | None:
    """Totals of a pool swim from its lengths (laps): by stroke; rest = workout time minus length time."""
    swim = swim if isinstance(swim, dict) else None
    if swim is None and not any(isinstance(x, dict) and "stroke" in x for x in laps):
        return None
    pool_m = swim.get("pool_length_m") if swim else None
    by_stroke: dict[str, dict] = {}
    total_d = total_t = 0.0
    timed = 0
    intervals = set()
    for lap in laps:
        st = lap.get("stroke") or "unknown"
        acc = by_stroke.setdefault(st, {"lengths": 0, "distance_m": 0.0, "duration_s": 0.0, "strokes": 0})
        acc["lengths"] += 1
        dist = lap.get("distance_m") if _num(lap.get("distance_m")) else pool_m
        if _num(dist):
            acc["distance_m"] += dist
            total_d += dist
        if _num(lap.get("duration_s")):
            acc["duration_s"] += lap["duration_s"]
            total_t += lap["duration_s"]
            timed += 1
        if _num(lap.get("strokes")):
            acc["strokes"] += lap["strokes"]
        if lap.get("interval") is not None:
            intervals.add(str(lap["interval"]))
    for acc in by_stroke.values():
        if acc["distance_m"] and acc["duration_s"]:
            acc["pace_s_per_100m"] = acc["duration_s"] / acc["distance_m"] * 100
    out = {
        "pool_length_m": pool_m,
        "pool_length": swim.get("pool_length") if swim else None,
        "pool_length_unit": swim.get("pool_length_unit") if swim else None,
        "swim_distance_m": swim.get("distance_m") if swim else None,
        "swim_duration_s": swim.get("duration_s") if swim else None,
        "lengths": len(laps),
        "lengths_distance_m": total_d or None,
        "lengths_duration_s": total_t or None,
        "intervals": len(intervals) or None,
    }
    if timed and timed == len(laps) and _num(duration_s) and duration_s >= total_t:
        out["rest_s"] = duration_s - total_t
    res = _compact(out)
    if by_stroke:
        res["by_stroke"] = {k: _compact(v) for k, v in by_stroke.items()}
    if not laps:
        res["note"] = "no lengths recorded for this swim (only totals)"
    return res


class Queries:
    def __init__(self, conn: sqlite3.Connection, settings: Settings):
        self.conn = conn
        self.settings = settings
        self.max_items = int(settings.mcp.get("max_items") or 200)
        self._sdk_types: list[str] | None = None
        # soft delete (PROTOCOL.md, «Удаления и сверка»); a v1 store without the column has nothing deleted
        self._live = "deleted_ms IS NULL" if has_column(conn, "records", "deleted_ms") else "1=1"
        self._live_s = "deleted_ms IS NULL" if has_column(conn, "series", "deleted_ms") else "1=1"
        self._export_rec = self._export_filter("records", "start_ms", self._live)
        self._live_s = self._live_s + self._export_filter("series", "t_ms", self._live_s).replace("{a}", "")

    def _export_filter(self, table: str, tcol: str, live: str, alias: str = "") -> str:
        """SQL that hides samsung_export rows of a type from the SDK's earliest live row of that type on.
        Types match TYPE_RE on ingest; checked again before they go into the SQL text."""
        if self.conn.execute(f"SELECT 1 FROM {table} WHERE source = ? LIMIT 1", (EXPORT_SOURCE,)).fetchone() is None:
            return ""
        cuts = [(r[0], int(r[1])) for r in self.conn.execute(
            f"SELECT type, MIN({tcol}) FROM {table} WHERE source = ? AND {live} GROUP BY type", (PREFERRED_SOURCE,))
            if r[1] is not None and SAFE_TYPE.match(r[0])]
        if not cuts:
            return ""
        a = "{a}"
        ors = " OR ".join(f"({a}type = '{t}' AND {a}{tcol} >= {ms})" for t, ms in cuts)
        return f" AND NOT ({a}source = '{EXPORT_SOURCE}' AND ({ors}))"

    # --- helpers ----------------------------------------------------------------------------------
    def allowed(self, t: str) -> bool:
        allow = self.settings.mcp.get("allowed_types")
        deny = self.settings.mcp.get("denied_types") or []
        return (allow is None or t in allow) and t not in deny

    def _limit(self, limit) -> int:
        if limit is None:
            return self.max_items
        try:
            n = int(limit)
        except (TypeError, ValueError):
            raise QueryError("limit must be an integer") from None
        return max(1, min(n, self.max_items))

    def _range(self, frm, to, default_days: int | None = None, anchor_ms: int | None = None):
        try:
            lo = parse_bound(frm)
            hi = parse_bound(to, end=True)
        except TimeError as exc:
            raise QueryError(str(exc)) from None
        if default_days is not None:
            if hi is None:
                hi = anchor_ms + 1 if (anchor_ms is not None and lo is None) else now_ms()
            if lo is None:
                lo = hi - default_days * DAY_MS
        if lo is not None and hi is not None and hi < lo:
            raise QueryError("'to' is before 'from'")
        return lo, hi

    def _visible(self, alias: str = "") -> tuple[str, list]:
        """SQL condition (and args) that hides Health Connect copies of Samsung Health records of a type
        the SDK has delivered (PROTOCOL.md, dedup by origin). The store keeps them; only reads filter."""
        if self._sdk_types is None:
            self._sdk_types = [r[0] for r in self.conn.execute(
                "SELECT DISTINCT type FROM records WHERE source = ?", (PREFERRED_SOURCE,))]
        a = f"{alias}." if alias else ""
        live = f"{a}{self._live}" if self._live != "1=1" else "1=1"
        live += self._export_rec.replace("{a}", a)
        if not self._sdk_types:
            return live, []
        o = ",".join("?" * len(SAMSUNG_ORIGINS))
        t = ",".join("?" * len(self._sdk_types))
        return (f"{live} AND NOT ({a}source = 'health_connect' AND COALESCE({a}origin_app, '') IN ({o})"
                f" AND {a}type IN ({t}))", [*SAMSUNG_ORIGINS, *self._sdk_types])

    def _check_type(self, t) -> str:
        if not isinstance(t, str) or not t:
            raise QueryError("type is required; see list_data_types")
        if not self.allowed(t):
            raise QueryError(f"type '{t}' is not allowed by the PC settings (mcp.allowed_types/denied_types)")
        return t

    # --- tools ------------------------------------------------------------------------------------
    def list_data_types(self) -> dict:
        out = []
        vis, va = self._visible()
        for r in self.conn.execute(
            "SELECT type, COUNT(*) n, MIN(start_ms) lo, MAX(COALESCE(end_ms, start_ms)) hi,"
            f" GROUP_CONCAT(DISTINCT source) src FROM records WHERE {vis} GROUP BY type ORDER BY type", va
        ):
            if self.allowed(r["type"]):
                out.append({"type": r["type"], "kind": "records", "count": r["n"], "from": ms_to_iso(r["lo"]),
                            "to": ms_to_iso(r["hi"]), "sources": sorted(r["src"].split(","))})
        for r in self.conn.execute(
            "SELECT type, COUNT(*) n, MIN(t_ms) lo, MAX(t_ms) hi, MAX(unit) unit,"
            f" GROUP_CONCAT(DISTINCT source) src FROM series WHERE {self._live_s} GROUP BY type ORDER BY type"
        ):
            if self.allowed(r["type"]):
                out.append(_compact({"type": r["type"], "kind": "series", "count": r["n"],
                                     "from": ms_to_iso(r["lo"]), "to": ms_to_iso(r["hi"]), "unit": r["unit"],
                                     "sources": sorted(r["src"].split(","))}))
        return {"types": out[: self.max_items], "truncated": len(out) > self.max_items}

    def get_records(self, type, frm=None, to=None, limit=None) -> dict:
        t = self._check_type(type)
        lo, hi = self._range(frm, to)
        n = self._limit(limit)
        vis, va = self._visible()
        sql = f'SELECT id, source, start, "end", values_json, device FROM records WHERE type=? AND {vis}'
        args: list = [t, *va]
        if lo is not None:
            sql += " AND start_ms >= ?"
            args.append(lo)
        if hi is not None:
            sql += " AND start_ms < ?"
            args.append(hi)
        rows = self.conn.execute(sql + " ORDER BY start_ms DESC LIMIT ?", args + [n + 1]).fetchall()
        truncated = len(rows) > n
        rows = list(reversed(rows[:n]))
        out = []
        for r in rows:
            rec = {"id": r["id"], "start": r["start"]}
            if r["end"]:
                rec["end"] = r["end"]
            for k, v in json.loads(r["values_json"]).items():
                if isinstance(v, list):
                    rec[f"{k}_count"] = len(v)
                elif isinstance(v, dict):
                    rec[k] = _compact(v)
                elif k not in rec:
                    rec[k] = _r(v) if isinstance(v, float) else v
            rec["source"] = r["source"]
            if r["device"]:
                rec["device"] = r["device"]
            out.append(rec)
        res = {"type": t, "count": len(out), "truncated": truncated, "records": out}
        if truncated:
            res["note"] = f"only the latest {n} records; narrow from/to to see others"
        return res

    def get_workouts(self, frm=None, to=None, sport=None, limit=None) -> dict:
        if not self.allowed("exercise_session"):
            raise QueryError("workouts (exercise_session) are not allowed by the PC settings")
        lo, hi = self._range(frm, to)
        n = self._limit(limit)
        vis, va = self._visible("r")
        sql = ('SELECT r.id, r.start, r."end", r.device, r.source,'
               " json_extract(r.values_json, '$.swim.pool_length_m') pool_m, w.*"
               f" FROM workouts w JOIN records r ON r.id = w.record_id WHERE {vis}")
        args: list = list(va)
        if lo is not None:
            sql += " AND w.start_ms >= ?"
            args.append(lo)
        if hi is not None:
            sql += " AND w.start_ms < ?"
            args.append(hi)
        if sport:
            sql += " AND w.sport LIKE ?"
            args.append(f"%{sport}%")
        rows = self.conn.execute(sql + " ORDER BY w.start_ms DESC LIMIT ?", args + [n + 1]).fetchall()
        truncated = len(rows) > n
        out = []
        for r in reversed(rows[:n]):
            out.append(_compact({
                "id": r["id"], "sport": r["sport"], "start": r["start"], "end": r["end"],
                "duration_s": r["duration_s"], "distance_m": r["distance_m"], "avg_hr_bpm": r["avg_hr_bpm"],
                "max_hr_bpm": r["max_hr_bpm"], "energy_kcal": r["energy_kcal"],
                "pace_s_per_100m": r["pace_s_per_100m"], "pool_length_m": r["pool_m"],
                "laps_count": len(json.loads(r["laps_json"])) if r["laps_json"] else None,
                "segments_count": len(json.loads(r["segments_json"])) if r["segments_json"] else None,
                "device": r["device"], "source": r["source"],
            }))
        return {"count": len(out), "truncated": truncated, "workouts": out}

    def get_workout(self, id) -> dict:
        if not self.allowed("exercise_session"):
            raise QueryError("workouts (exercise_session) are not allowed by the PC settings")
        sql = ('SELECT r.*, w.sport, w.duration_s, w.distance_m, w.avg_hr_bpm, w.max_hr_bpm, w.energy_kcal,'
               " w.pace_s_per_100m, w.laps_json, w.segments_json FROM records r JOIN workouts w ON w.record_id = r.id")
        sid = str(id).strip()
        vis, va = self._visible("r")
        if sid.isdigit():
            row = self.conn.execute(sql + f" WHERE r.id = ? AND {vis}", (int(sid), *va)).fetchone()
        else:
            row = self.conn.execute(sql + f" WHERE r.rec_id = ? AND {vis} ORDER BY r.id LIMIT 1", (sid, *va)).fetchone()
        if row is None:
            raise QueryError(f"workout {id!r} not found; ids come from get_workouts")
        values = json.loads(row["values_json"])
        values.pop("laps", None)
        values.pop("segments", None)
        swim = values.pop("swim", None)
        res = _compact({
            "id": row["id"], "source": row["source"], "source_id": row["rec_id"], "sport": row["sport"],
            "start": row["start"], "end": row["end"], "duration_s": row["duration_s"],
            "distance_m": row["distance_m"], "avg_hr_bpm": row["avg_hr_bpm"], "max_hr_bpm": row["max_hr_bpm"],
            "energy_kcal": row["energy_kcal"], "pace_s_per_100m": row["pace_s_per_100m"],
            "device": row["device"], "origin_app": row["origin_app"],
        })
        res["values"] = values
        all_items = {}
        for key in ("laps", "segments"):
            raw = row[f"{key}_json"]
            items = json.loads(raw) if raw else []
            for it in items:
                if (isinstance(it, dict) and "pace_s_per_100m" not in it and _num(it.get("duration_s"))
                        and _num(it.get("distance_m")) and it["distance_m"] > 0):
                    it["pace_s_per_100m"] = _r(float(it["duration_s"]) / it["distance_m"] * 100)
            all_items[key] = items
            res[key] = items[: self.max_items]
            if len(items) > self.max_items:
                res[f"{key}_truncated"] = True
        summary = swim_summary(swim, all_items["laps"], row["duration_s"])
        if summary is not None:
            res["swim_summary"] = summary
        ex = None
        if self.allowed("exercise_heart_rate"):
            ex = self.conn.execute(
                "SELECT COUNT(value) n, AVG(value) a, MIN(value) mn, MAX(value) mx FROM series"
                f" WHERE type='exercise_heart_rate' AND source = ? AND ref = ? AND value IS NOT NULL AND {self._live_s}",
                (row["source"], row["rec_id"]),
            ).fetchone()
        if ex is not None and ex["n"]:
            res["heart_rate_series"] = _compact({"type": "exercise_heart_rate", "points": ex["n"],
                                                 "avg_bpm": ex["a"], "min_bpm": ex["mn"], "max_bpm": ex["mx"]})
        elif self.allowed("heart_rate") and row["end_ms"]:
            hr = self.conn.execute(
                "SELECT COUNT(value) n, AVG(value) a, MIN(value) mn, MAX(value) mx FROM series"
                f" WHERE type='heart_rate' AND t_ms >= ? AND t_ms <= ? AND value IS NOT NULL AND {self._live_s}",
                (row["start_ms"], row["end_ms"]),
            ).fetchone()
            if hr["n"]:
                res["heart_rate_series"] = _compact({"points": hr["n"], "avg_bpm": hr["a"], "min_bpm": hr["mn"],
                                                     "max_bpm": hr["mx"]})
        return res

    def get_series(self, type, frm=None, to=None, step_sec=None) -> dict:
        t = self._check_type(type)
        last = self.conn.execute(f"SELECT MAX(t_ms) m FROM series WHERE type=? AND {self._live_s}",
                                 (t,)).fetchone()["m"]
        if last is None:
            known = [r["type"] for r in self.conn.execute(f"SELECT DISTINCT type FROM series WHERE {self._live_s}")]
            raise QueryError(f"no series of type '{t}'; series types: {known}")
        lo, hi = self._range(frm, to, default_days=1, anchor_ms=last)
        span = max(hi - lo, 1000)
        try:
            requested = int(step_sec) if step_sec is not None else 0
        except (TypeError, ValueError):
            raise QueryError("step_sec must be an integer") from None
        min_step = math.ceil(span / 1000 / self.max_items)
        step = max(requested, min_step, 1)
        step_ms = step * 1000
        rows = self.conn.execute(
            "SELECT (t_ms / ?) b, MIN(t_ms) t0, AVG(value) a, MIN(value) mn, MAX(value) mx, COUNT(value) n,"
            " MAX(unit) unit FROM series WHERE type=? AND t_ms >= ? AND t_ms < ? AND value IS NOT NULL"
            f" AND {self._live_s} GROUP BY b ORDER BY b LIMIT ?",
            (step_ms, t, lo, hi, self.max_items + 1),
        ).fetchall()
        unit = next((r["unit"] for r in rows if r["unit"]), None)
        points = [[ms_to_iso(r["b"] * step_ms if step > 1 else r["t0"]), _r(r["a"]), _r(r["mn"]), _r(r["mx"]), r["n"]]
                  for r in rows[: self.max_items]]
        res = {"type": t, "unit": unit, "from": ms_to_iso(lo), "to": ms_to_iso(hi), "step_sec": step,
               "columns": ["t", "avg", "min", "max", "n"], "count": len(points), "points": points}
        if requested and step > requested:
            res["note"] = f"step raised from {requested} to {step} s to keep at most {self.max_items} points"
        return res

    # --- summaries --------------------------------------------------------------------------------
    def _aggregate(self, lo: int, hi: int, group_by: str) -> dict[str, dict]:
        """Per-period metrics keyed by local day/week-monday/month."""
        out: dict[str, dict] = {}

        def put(key, field, value):
            if key is not None and value is not None:
                out.setdefault(key, {})[field] = value

        def q(sql, args):
            return self.conn.execute(sql, args).fetchall()

        ks = _local_key("start_ms", group_by)
        ke = _local_key("end_ms", group_by)
        vis, va = self._visible()
        day = group_by == "day"
        for metric, candidates in DAILY_SUMS.items():
            days: dict[str, list] = {}
            for d, v in self._daily_sums(lo, hi, candidates).items():
                days.setdefault(_period_of_day(d, group_by), []).append(v)
            for k, vals in days.items():
                put(k, metric, sum(vals))
                if metric == "steps" and not day:
                    put(k, "steps_daily_avg", sum(vals) / len(vals))
        if self.allowed("sleep_session"):
            # a night belongs to the day it ends
            for r in q(f"SELECT {ke} k, SUM(end_ms - start_ms) / 1000.0 s,"
                       f" COUNT(DISTINCT {_local_key('end_ms', 'day')}) d,"
                       " AVG(json_extract(values_json, '$.sleep_score')) sc FROM records"
                       f" WHERE type='sleep_session' AND end_ms >= ? AND end_ms < ? AND {vis} GROUP BY k",
                       (lo, hi, *va)):
                put(r["k"], "sleep_s" if day else "sleep_avg_s",
                    r["s"] if day else (r["s"] / r["d"] if r["d"] else None))
                put(r["k"], "sleep_score" if day else "sleep_score_avg", r["sc"])
        for t, fld, day_name, period_name in AVERAGES:
            if not self.allowed(t):
                continue
            for r in q(f"SELECT {ks} k, AVG(json_extract(values_json, '$.{fld}')) a FROM records"
                       f" WHERE type=? AND start_ms >= ? AND start_ms < ? AND {vis} GROUP BY k",
                       (t, lo, hi, *va)):
                put(r["k"], day_name if day else period_name, r["a"])
        weight_types = [t for t in ("weight", "body_composition") if self.allowed(t)]
        if weight_types:
            ph = ",".join("?" * len(weight_types))
            for r in q(f"SELECT {ks} k, AVG(json_extract(values_json, '$.weight_kg')) a FROM records"
                       f" WHERE type IN ({ph}) AND start_ms >= ? AND start_ms < ? AND {vis} GROUP BY k",
                       (*weight_types, lo, hi, *va)):
                put(r["k"], "weight_kg" if day else "weight_avg_kg", r["a"])
        if self.allowed("heart_rate"):
            kt = _local_key("t_ms", group_by)
            for r in q(f"SELECT {kt} k, AVG(value) a, MIN(value) mn, MAX(value) mx FROM series"
                       " WHERE type='heart_rate' AND t_ms >= ? AND t_ms < ? AND value IS NOT NULL"
                       f" AND {self._live_s} GROUP BY k", (lo, hi)):
                put(r["k"], "hr_avg_bpm", r["a"])
                put(r["k"], "hr_min_bpm", r["mn"])
                put(r["k"], "hr_max_bpm", r["mx"])
        if self.allowed("exercise_session"):
            wvis, wva = self._visible("r")
            wk = _local_key("w.start_ms", group_by)
            for r in q(f"SELECT {wk} k, COUNT(*) n, SUM(w.duration_s) d, SUM(w.distance_m) m,"
                       " SUM(w.energy_kcal) e FROM workouts w JOIN records r ON r.id = w.record_id"
                       f" WHERE w.start_ms >= ? AND w.start_ms < ? AND {wvis} GROUP BY k", (lo, hi, *wva)):
                put(r["k"], "workouts", r["n"])
                put(r["k"], "workout_duration_s", r["d"])
                put(r["k"], "workout_distance_m", r["m"])
                put(r["k"], "workout_energy_kcal", r["e"])
        return {k: _compact(v) for k, v in out.items()}

    def _daily_sums(self, lo: int, hi: int, candidates) -> dict[str, float]:
        """Local day -> sum, one source per day: the SDK when it has data that day, else the archive, else the
        other sources."""
        vis, va = self._visible()
        per: dict[str, dict[str, float]] = {}
        for t, field in candidates:
            if not self.allowed(t):
                continue
            for r in self.conn.execute(
                f"SELECT {_local_key('start_ms', 'day')} d, source, SUM(json_extract(values_json, ?)) s"
                f" FROM records WHERE type = ? AND start_ms >= ? AND start_ms < ? AND {vis} GROUP BY d, source",
                (f"$.{field}", t, lo, hi, *va),
            ):
                if r["s"] is not None:
                    per.setdefault(r["d"], {}).setdefault(r["source"], r["s"])
        def pick(src: dict) -> float:
            for s in (PREFERRED_SOURCE, EXPORT_SOURCE):
                if s in src:
                    return src[s]
            return sum(src.values())

        return {d: pick(src) for d, src in per.items()}

    def get_daily_summary(self, date_str=None) -> dict:
        try:
            d = parse_date(date_str) if date_str else date.today()
        except TimeError as exc:
            raise QueryError(str(exc)) from None
        lo, hi = day_bounds_ms(d)
        agg = self._aggregate(lo, hi, "day").get(d.isoformat(), {})
        res: dict = {"date": d.isoformat(), **agg}
        if self.allowed("exercise_session"):
            res["workout_list"] = self.get_workouts(d.isoformat(), d.isoformat())["workouts"]
        other = {}
        vis, va = self._visible()
        for r in self.conn.execute("SELECT type, COUNT(*) n FROM records WHERE start_ms >= ? AND start_ms < ?"
                                   f" AND {vis} GROUP BY type", (lo, hi, *va)):
            if self.allowed(r["type"]):
                other[r["type"]] = r["n"]
        res["record_counts"] = other
        if not agg and not other:
            res["note"] = "no data for this day"
        return res

    def get_period_summary(self, frm=None, to=None, group_by="week") -> dict:
        group_by = (group_by or "week").lower()
        if group_by not in ("week", "month"):
            raise QueryError("group_by must be 'week' or 'month'")
        try:
            d_to = parse_date(to) if to else date.today()
            d_from = parse_date(frm) if frm else d_to - timedelta(days=27 if group_by == "week" else 89)
        except TimeError as exc:
            raise QueryError(str(exc)) from None
        if d_to < d_from:
            raise QueryError("'to' is before 'from'")
        lo = day_bounds_ms(d_from)[0]
        hi = day_bounds_ms(d_to)[1]
        agg = self._aggregate(lo, hi, group_by)
        periods = [{"period": k, **v} for k, v in sorted(agg.items())]
        return {"from": d_from.isoformat(), "to": d_to.isoformat(), "group_by": group_by,
                "count": len(periods[: self.max_items]), "truncated": len(periods) > self.max_items,
                "periods": periods[: self.max_items]}

    def sync_status(self) -> dict:
        counts: dict[str, int] = {}
        for r in self.conn.execute(f"SELECT type, COUNT(*) n FROM records WHERE {self._live} GROUP BY type"):
            if self.allowed(r["type"]):
                counts[r["type"]] = r["n"]
        for r in self.conn.execute(f"SELECT type, COUNT(*) n FROM series WHERE {self._live_s} GROUP BY type"):
            if self.allowed(r["type"]):
                counts[r["type"]] = counts.get(r["type"], 0) + r["n"]
        deleted = 0
        if self._live != "1=1":
            deleted = self.conn.execute("SELECT COUNT(*) n FROM records WHERE deleted_ms IS NOT NULL").fetchone()["n"]
        last = self.conn.execute("SELECT MAX(received_ms) m, COUNT(*) n FROM batches").fetchone()
        imp = self.conn.execute("SELECT at FROM sync_log WHERE code = 'import_ok' ORDER BY id DESC LIMIT 1").fetchone()
        devices = [_compact({"name": r["name"], "last_seen_at": r["last_seen_at"],
                             "revoked": True if r["revoked_at"] else None})
                   for r in self.conn.execute("SELECT name, last_seen_at, revoked_at FROM devices")]
        problems = [dict(r) for r in self.conn.execute(
            "SELECT at, step, code FROM sync_log WHERE level IN ('warn','error') AND at_ms >= ?"
            " ORDER BY id DESC LIMIT 5", (now_ms() - DAY_MS,))]
        return {
            "receiver": receiver_status(self.settings),
            "last_sync_at": ms_to_iso(last["m"]),
            "batches_total": last["n"],
            "last_archive_import_at": imp["at"] if imp else None,
            "counts": counts,
            "deleted_records_hidden": deleted,
            "devices": devices,
            "problems_24h": problems,
        }


def receiver_status(settings: Settings) -> str:
    try:
        state = json.loads((settings.home / "receiver_state.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        state = {}
    host = state.get("host") or "127.0.0.1"
    if host in ("0.0.0.0", "::", ""):
        host = "127.0.0.1"
    port = int(state.get("port") or settings.port)
    try:
        with socket.create_connection((host, port), timeout=1.0):
            return "running"
    except OSError:
        return "not_running"
