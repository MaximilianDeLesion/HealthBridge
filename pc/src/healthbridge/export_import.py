"""Import of the Samsung Health «Download personal data» archive (TZ A-5, PROTOCOL.md «Источник samsung_export»).

The archive is a folder (or a zip of it) with one CSV per stream, `<stream>.<stamp>.csv`, and per-record JSON
series under `jsons/<stream>/<first char>/<name>`. Rows become protocol records and series points with
source `samsung_export` and go through the same validation and keys as POST /v1/records (ingest_batch),
so a repeated import adds no duplicates. Nothing here logs or prints health values.
"""

from __future__ import annotations

import csv
import io
import json
import math
import re
import uuid
import zipfile
from collections import defaultdict
from dataclasses import dataclass, field
from datetime import date, datetime, time, timedelta, timezone
from pathlib import Path, PurePosixPath
from typing import Callable, Iterable, Iterator

from healthbridge.db import log
from healthbridge.ingest import ingest_batch

SOURCE = "samsung_export"
DEVICE_ID = "samsung_export"
CSV_RE = re.compile(r"^(com\.samsung\.[A-Za-z0-9_.]+?)\.(\d{10,})\.csv$")
OFFSET_RE = re.compile(r"^UTC([+-])(\d{2}):?(\d{2})$")
FLUSH_RECORDS = 2000
FLUSH_POINTS = 20000

STRESS = "com.samsung.shealth.stress"
HRV = "com.samsung.health.hrv"
RESPIRATORY = "com.samsung.health.respiratory_rate"
HEART_RATE = "com.samsung.shealth.tracker.heart_rate"
SPO2 = "com.samsung.shealth.tracker.oxygen_saturation"
SKIN_TEMP = "com.samsung.health.skin_temperature"
SLEEP = "com.samsung.shealth.sleep"
SLEEP_STAGE = "com.samsung.health.sleep_stage"
EXERCISE = "com.samsung.shealth.exercise"
STEP_TREND = "com.samsung.shealth.step_daily_trend"
WEIGHT = "com.samsung.health.weight"
BLOOD_PRESSURE = "com.samsung.shealth.blood_pressure"
DEVICE_PROFILE = "com.samsung.health.device_profile"
VITALITY = "com.samsung.shealth.vitality_score"

SLEEP_STAGES = {40001: "awake", 40002: "light", 40003: "deep", 40004: "rem"}
ALL_DEVICES = -2  # step_daily_trend.source_type: every device merged without double counting
# Samsung exercise codes with a confident name; others become exercise_<code>
SPORTS = {1001: "walking", 1002: "running", 11007: "cycling", 13001: "hiking", 14001: "swimming"}


class ExportError(Exception):
    """The path is not a Samsung Health export (message in Russian for the console)."""


# --- archive access -------------------------------------------------------------------------------------
class Archive:
    """A Samsung Health export folder or a zip of it. Streams: name -> CSV path inside the archive."""

    def __init__(self, path: Path):
        self.path = Path(path)
        self._zip: zipfile.ZipFile | None = None
        if self.path.is_file():
            try:
                self._zip = zipfile.ZipFile(self.path)
            except zipfile.BadZipFile:
                raise ExportError(f"{self.path}: не zip-архив и не папка") from None
            names = [n for n in self._zip.namelist() if not n.endswith("/")]
            self._files = {n: n for n in names}
        elif self.path.is_dir():
            self._files = {p.relative_to(self.path).as_posix(): p for p in self.path.rglob("*") if p.is_file()}
        else:
            raise ExportError(f"{self.path}: нет такой папки или файла")
        self.root, self.streams = self._locate()

    def _locate(self) -> tuple[str, dict[str, str]]:
        by_dir: dict[str, dict[str, tuple[str, str]]] = defaultdict(dict)
        for rel in self._files:
            p = PurePosixPath(rel)
            m = CSV_RE.match(p.name)
            if not m:
                continue
            d = str(p.parent) if str(p.parent) != "." else ""
            stream, stamp = m.group(1), m.group(2)
            prev = by_dir[d].get(stream)
            if prev is None or stamp > prev[0]:
                by_dir[d][stream] = (stamp, rel)
        if not by_dir:
            raise ExportError(f"{self.path}: не найдено файлов com.samsung.*.csv — это не архив «Загрузить личные данные»")
        # several exports in one folder: the newest (largest stamp in the folder name or files)
        root = max(by_dir, key=lambda d: (max(s for s, _ in by_dir[d].values()), len(by_dir[d])))
        self.other_roots = len(by_dir) - 1
        return root, {k: v[1] for k, v in by_dir[root].items()}

    def open_text(self, rel: str) -> io.TextIOBase:
        if self._zip is not None:
            return io.TextIOWrapper(self._zip.open(self._files[rel]), encoding="utf-8-sig", newline="")
        return open(self._files[rel], encoding="utf-8-sig", newline="")

    def read_json(self, stream: str, name: str):
        """Payload named in a CSV cell: jsons/<stream>/<first char>/<name> (or without the letter folder)."""
        name = name.strip()
        if not name or "/" in name or "\\" in name or name.startswith("."):
            return None
        base = f"{self.root}/" if self.root else ""
        for rel in (f"{base}jsons/{stream}/{name[0]}/{name}", f"{base}jsons/{stream}/{name}"):
            if rel in self._files:
                try:
                    with self.open_text(rel) as fh:
                        return json.load(fh)
                except (OSError, ValueError, UnicodeDecodeError):
                    return None
        return None

    def rows(self, stream: str) -> Iterator[dict]:
        """Rows of a stream as dicts of non-empty strings; column prefixes stripped where unambiguous."""
        rel = self.streams.get(stream)
        if rel is None:
            return
        with self.open_text(rel) as fh:
            reader = csv.reader(fh)
            header = _header_row(reader)
            short = [h.rsplit(".", 1)[-1] if h.startswith("com.samsung") else h for h in header]
            names = [s if short.count(s) == 1 else full for s, full in zip(short, header)]
            for row in reader:
                if not any(row):
                    continue
                yield {n: v.strip() for n, v in zip(names, row) if n and v is not None and v.strip() != ""}

    def columns(self, stream: str) -> list[str]:
        rel = self.streams.get(stream)
        if rel is None:
            return []
        with self.open_text(rel) as fh:
            header = _header_row(csv.reader(fh))
        return [h.rsplit(".", 1)[-1] if h.startswith("com.samsung") else h for h in header if h]

    def close(self):
        if self._zip is not None:
            self._zip.close()


def _header_row(reader) -> list[str]:
    """Skip the metadata line (`<stream>,<number>,<number>`) when there is one; return the header."""
    first = next(reader, None) or []
    if 2 <= len(first) <= 4 and first[0].startswith("com.samsung.") and first[1].strip().isdigit():
        return next(reader, None) or []
    return first


# --- value helpers --------------------------------------------------------------------------------------
def num(row: dict, *names) -> float | None:
    for n in names:
        v = row.get(n)
        if v is None or isinstance(v, bool):
            continue
        try:
            f = float(v)
        except (TypeError, ValueError):
            continue
        if math.isfinite(f):
            return f
    return None


def pos(row: dict, *names) -> float | None:
    v = num(row, *names)
    return v if v is not None and v > 0 else None


def tz_of(row: dict):
    m = OFFSET_RE.match(row.get("time_offset", "").strip())
    if not m:
        return None
    sign = -1 if m.group(1) == "-" else 1
    return timezone(sign * timedelta(hours=int(m.group(2)), minutes=int(m.group(3))))


def _aware(utc: datetime, tz) -> datetime:
    return utc.astimezone(tz) if tz is not None else utc.astimezone()  # PC zone for that instant (DST-aware)


def csv_time(value: str | None, tz) -> datetime | None:
    """CSV time: UTC 'YYYY-MM-DD HH:MM:SS.fff' (or epoch ms) -> aware datetime in the row's offset."""
    if not value:
        return None
    s = value.strip()
    if s.isdigit():
        return ms_time(int(s), tz)
    try:
        dt = datetime.fromisoformat(s.replace(" ", "T", 1))
    except ValueError:
        return None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return _aware(dt, tz)


def ms_time(ms, tz) -> datetime | None:
    try:
        ms = int(float(ms))
    except (TypeError, ValueError):
        return None
    if ms <= 0:
        return None
    return _aware(datetime.fromtimestamp(ms / 1000, tz=timezone.utc), tz)


def iso(dt: datetime) -> str:
    return dt.isoformat(timespec="milliseconds")


def _day(raw: str) -> date | None:
    """day_time: the local day as 'YYYY-MM-DD 00:00:00.000' (or epoch ms of that midnight in UTC)."""
    raw = (raw or "").strip()
    if raw.isdigit():
        return datetime.fromtimestamp(int(raw) / 1000, tz=timezone.utc).date()
    try:
        return date.fromisoformat(raw[:10])
    except ValueError:
        return None


def bins_of(payload) -> list[dict]:
    if isinstance(payload, dict):
        payload = next((v for v in payload.values() if isinstance(v, list)), None)
    return [b for b in payload or [] if isinstance(b, dict)]


def bin_time(b: dict, tz) -> datetime | None:
    return ms_time(b.get("start_time", b.get("time")), tz)


def _compact(d: dict) -> dict:
    return {k: (round(v, 3) if isinstance(v, float) else v) for k, v in d.items() if v is not None}


# --- conversion -----------------------------------------------------------------------------------------
@dataclass
class Out:
    """Collected records and series points of one stream (flushed into the store in chunks)."""

    records: list = field(default_factory=list)
    series: dict = field(default_factory=lambda: defaultdict(list))  # (type, ref, unit) -> points
    n_points: int = 0
    seen: set = field(default_factory=set)  # (type, ref, ms) already taken in this stream

    def point(self, stype: str, ref: str, unit: str, t: datetime | None, v: float | None):
        """The archive repeats a moment now and then (overlapping bins) with another value: the first one is
        kept, so a repeated import changes nothing."""
        if t is None or v is None:
            return
        key = (stype, ref, int(t.timestamp() * 1000))
        if key in self.seen:
            return
        self.seen.add(key)
        self.series[(stype, ref, unit)].append([iso(t), v])
        self.n_points += 1


class Converter:
    def __init__(self, archive: Archive):
        self.a = archive
        self.devices = {}
        for r in archive.rows(DEVICE_PROFILE):
            if r.get("deviceuuid") and (r.get("name") or r.get("model")):
                self.devices[r["deviceuuid"]] = r.get("name") or r.get("model")

    def record(self, stream: str, rtype: str, row: dict, start: datetime | None, end: datetime | None,
               values: dict, rid: str | None = None) -> dict | None:
        if start is None:
            return None
        rec = {"source": SOURCE, "type": rtype, "id": rid or row.get("datauuid") or f"{stream}@{int(start.timestamp() * 1000)}",
               "start": iso(start), "values": _compact(values)}
        if end is not None and end >= start:
            rec["end"] = iso(end)
        dev = self.devices.get(row.get("deviceuuid", ""))
        if dev:
            rec["device"] = dev[:256]
        if row.get("pkg_name"):
            rec["origin_app"] = row["pkg_name"][:256]
        return rec

    def _times(self, row):
        tz = tz_of(row)
        return tz, csv_time(row.get("start_time"), tz), csv_time(row.get("end_time"), tz)

    # each method yields Out chunks for its stream
    def stress(self, out: Out):
        for row in self.a.rows(STRESS):
            tz, start, end = self._times(row)
            rec = self.record(STRESS, "stress", row, start, end, {
                "score": num(row, "score"), "score_min": num(row, "min"), "score_max": num(row, "max")})
            if rec is None:
                continue
            for b in bins_of(self.a.read_json(STRESS, row.get("binning_data", ""))):
                out.point("stress_bins", rec["id"], "score", bin_time(b, tz), num(b, "score"))
            if rec["values"]:
                out.records.append(rec)
            yield out

    def hrv(self, out: Out):
        for row in self.a.rows(HRV):
            tz, start, end = self._times(row)
            bins = bins_of(self.a.read_json(HRV, row.get("binning_data", "")))
            rm = [v for v in (pos(b, "rmssd") for b in bins) if v is not None]
            sd = [v for v in (pos(b, "sdnn") for b in bins) if v is not None]
            values = {"rmssd_ms": sum(rm) / len(rm) if rm else pos(row, "rmssd"),
                      "sdnn_ms": sum(sd) / len(sd) if sd else pos(row, "sdnn"),
                      "bins": len(bins) or None}
            rec = self.record(HRV, "heart_rate_variability", row, start, end, values)
            if rec is None or (values["rmssd_ms"] is None and values["sdnn_ms"] is None):
                continue
            for b in bins:
                t = bin_time(b, tz)
                out.point("hrv_rmssd", rec["id"], "ms", t, pos(b, "rmssd"))
                out.point("hrv_sdnn", rec["id"], "ms", t, pos(b, "sdnn"))
            out.records.append(rec)
            yield out

    def respiratory(self, out: Out):
        for row in self.a.rows(RESPIRATORY):
            tz, start, end = self._times(row)
            rec = self.record(RESPIRATORY, "respiratory_rate", row, start, end, {
                "avg_breaths_per_min": pos(row, "average", "respiratory_rate"),
                "lower_breaths_per_min": pos(row, "lower_limit"), "upper_breaths_per_min": pos(row, "upper_limit")})
            if rec is None:
                continue
            for b in bins_of(self.a.read_json(RESPIRATORY, row.get("binning_data", ""))):
                out.point("respiratory_rate_bins", rec["id"], "breaths_per_min", bin_time(b, tz),
                          pos(b, "respiratory_rate", "average", "value"))
            if rec["values"]:
                out.records.append(rec)
            yield out

    def resting_hr(self, out: Out, stream: str):
        for row in self.a.rows(stream):
            tz, start, end = self._times(row)
            if start is None:
                start = csv_time(row.get("day_time") or row.get("create_time"), tz)
            bpm = pos(row, "resting_heart_rate", "heart_rate", "bpm", "value")
            rec = self.record(stream, "resting_heart_rate", row, start, None, {"bpm": bpm})
            if rec is not None and bpm is not None:
                out.records.append(rec)
            yield out

    def vitality(self, out: Out):
        """Energy score per day; its sleeping heart rate is Samsung's resting heart rate."""
        for row in self.a.rows(VITALITY):
            d = _day(row.get("day_time", ""))
            if d is None:
                continue
            start = datetime.combine(d, time.min).astimezone()
            rid = f"daily:{d.isoformat()}"
            shr = pos(row, "shr_value")
            rec = self.record(VITALITY, "energy_score", row, start, None, {
                "score": num(row, "total_score"), "sleeping_hr_bpm": shr,
                "sleeping_hrv_ms": pos(row, "shrv_value")}, rid=rid)
            if rec is not None and rec["values"]:
                out.records.append(rec)
            if shr is not None:
                rhr = self.record(VITALITY, "resting_heart_rate", row, start, None,
                                  {"bpm": shr, "basis": "sleeping_heart_rate"}, rid=rid)
                if rhr is not None:
                    out.records.append(rhr)
            yield out

    def heart_rate(self, out: Out):
        for row in self.a.rows(HEART_RATE):
            tz, start, _ = self._times(row)
            name = row.get("binning_data")
            if name:
                for b in bins_of(self.a.read_json(HEART_RATE, name)):
                    out.point("heart_rate", "", "bpm", bin_time(b, tz), pos(b, "heart_rate"))
            else:
                out.point("heart_rate", "", "bpm", start, pos(row, "heart_rate"))
            yield out

    def spo2(self, out: Out):
        for row in self.a.rows(SPO2):
            _, start, _ = self._times(row)
            out.point("oxygen_saturation", "", "pct", start, pos(row, "spo2"))
            yield out

    def skin_temp(self, out: Out):
        for row in self.a.rows(SKIN_TEMP):
            tz, start, _ = self._times(row)
            bins = bins_of(self.a.read_json(SKIN_TEMP, row.get("binning_data", "")))
            for b in bins:
                out.point("skin_temperature", "", "c", bin_time(b, tz), num(b, "mean", "temperature"))
            if not bins:
                out.point("skin_temperature", "", "c", start, num(row, "mean", "temperature"))
            yield out

    def sleep(self, out: Out):
        stages: dict[str, list] = defaultdict(list)
        for s in self.a.rows(SLEEP_STAGE):
            tz = tz_of(s)
            st = SLEEP_STAGES.get(int(num(s, "stage") or 0))
            a, b = csv_time(s.get("start_time"), tz), csv_time(s.get("end_time"), tz)
            if s.get("sleep_id") and st and a and b and b > a:
                stages[s["sleep_id"]].append((a, b, st))
        for row in self.a.rows(SLEEP):
            tz, start, end = self._times(row)
            if start is None or end is None or end <= start:
                continue
            values: dict = {"duration_s": (end - start).total_seconds(),
                            "sleep_score": pos(row, "sleep_score")}
            own = sorted(set(stages.get(row.get("datauuid", ""), [])))
            if own:
                for st in SLEEP_STAGES.values():
                    values[f"{st}_s"] = sum((b - a).total_seconds() for a, b, s in own if s == st)
                values["stages"] = [{"start": iso(a), "end": iso(b), "stage": s} for a, b, s in own]
            rec = self.record(SLEEP, "sleep_session", row, start, end, values)
            if rec is not None:
                out.records.append(rec)
            yield out

    def exercise(self, out: Out):
        for row in self.a.rows(EXERCISE):
            tz, start, end = self._times(row)
            code = num(row, "exercise_type")
            code = int(code) if code is not None else None
            dur = pos(row, "duration")
            values = {
                "sport": SPORTS.get(code, f"exercise_{code}") if code is not None else None,
                "exercise_type": code,
                "duration_s": dur / 1000 if dur is not None else None,
                "distance_m": pos(row, "distance"), "energy_kcal": pos(row, "calorie"),
                "avg_hr_bpm": pos(row, "mean_heart_rate"), "max_hr_bpm": pos(row, "max_heart_rate"),
                "min_hr_bpm": pos(row, "min_heart_rate"),
                "avg_speed_m_s": pos(row, "mean_speed"), "max_speed_m_s": pos(row, "max_speed"),
                "altitude_gain_m": pos(row, "altitude_gain"), "altitude_loss_m": pos(row, "altitude_loss"),
                "vo2max_ml_kg_min": pos(row, "vo2_max", "vo2max"),
            }
            rec = self.record(EXERCISE, "exercise_session", row, start, end, values)
            if rec is not None:
                out.records.append(rec)
            yield out

    def steps(self, out: Out):
        days: dict[date, tuple[str, dict]] = {}
        for row in self.a.rows(STEP_TREND):
            if num(row, "source_type") != ALL_DEVICES:
                continue
            d = _day(row.get("day_time", ""))
            if d is None:
                continue
            upd = row.get("update_time", "")
            if d not in days or upd >= days[d][0]:
                days[d] = (upd, row)
        for d, (_, row) in sorted(days.items()):
            start = datetime.combine(d, time.min).astimezone()
            end = datetime.combine(d + timedelta(days=1), time.min).astimezone()
            rec = self.record(STEP_TREND, "steps", row, start, end,
                              {"count": num(row, "count"), "energy_kcal": pos(row, "calorie")},
                              rid=f"daily:{d.isoformat()}")
            if rec is not None and rec["values"].get("count") is not None:
                out.records.append(rec)
            yield out

    def weight(self, out: Out):
        for row in self.a.rows(WEIGHT):
            _, start, _ = self._times(row)
            values = {"weight_kg": pos(row, "weight"), "height_cm": pos(row, "height"),
                      "body_fat_pct": pos(row, "body_fat"), "body_fat_mass_kg": pos(row, "body_fat_mass"),
                      "skeletal_muscle_mass_kg": pos(row, "skeletal_muscle_mass"),
                      "muscle_mass_kg": pos(row, "muscle_mass"), "fat_free_mass_kg": pos(row, "fat_free_mass"),
                      "total_body_water_kg": pos(row, "total_body_water"),
                      "bmr_kcal": pos(row, "basal_metabolic_rate")}
            rec = self.record(WEIGHT, "body_composition", row, start, None, values)
            if rec is not None and rec["values"]:
                out.records.append(rec)
            yield out

    def blood_pressure(self, out: Out):
        for row in self.a.rows(BLOOD_PRESSURE):
            _, start, _ = self._times(row)
            values = {"systolic_mmhg": pos(row, "systolic"), "diastolic_mmhg": pos(row, "diastolic"),
                      "mean_mmhg": pos(row, "mean"), "pulse_bpm": pos(row, "pulse")}
            rec = self.record(BLOOD_PRESSURE, "blood_pressure", row, start, None, values)
            if rec is not None and values["systolic_mmhg"] is not None:
                out.records.append(rec)
            yield out

    def plan(self) -> list[tuple[str, Callable[[Out], Iterable]]]:
        """(stream, converter) for every supported stream the archive has, the four new types first."""
        steps = [(STRESS, self.stress), (HRV, self.hrv), (RESPIRATORY, self.respiratory)]
        for s in sorted(self.a.streams):
            if "resting_heart_rate" in s:
                steps.append((s, lambda out, s=s: self.resting_hr(out, s)))
        steps.append((VITALITY, self.vitality))
        steps += [(HEART_RATE, self.heart_rate), (SPO2, self.spo2), (SKIN_TEMP, self.skin_temp),
                  (SLEEP, self.sleep), (EXERCISE, self.exercise), (STEP_TREND, self.steps),
                  (WEIGHT, self.weight), (BLOOD_PRESSURE, self.blood_pressure)]
        return [(s, fn) for s, fn in steps if s in self.a.streams]


SUPPORTED = (STRESS, HRV, RESPIRATORY, HEART_RATE, SPO2, SKIN_TEMP, SLEEP, SLEEP_STAGE, EXERCISE, STEP_TREND,
             WEIGHT, BLOOD_PRESSURE, DEVICE_PROFILE, VITALITY)
# what the user asked the archive for (PLAN S6): type -> Russian label
KEY_TYPES = {"stress": "стресс", "heart_rate_variability": "HRV", "respiratory_rate": "частота дыхания",
             "resting_heart_rate": "пульс покоя"}


# --- import ---------------------------------------------------------------------------------------------
def _flush(conn, out: Out, totals: dict, errors: list, dry_run: bool):
    if not out.records and not out.n_points:
        return
    body = {"batch_id": f"import-{uuid.uuid4()}", "device_id": DEVICE_ID, "records": out.records,
            "series": [{"type": t, "source": SOURCE, "ref": ref or None, "unit": unit, "points": pts}
                       for (t, ref, unit), pts in out.series.items()]}
    res = ingest_batch(conn, body, DEVICE_ID, max_records=len(out.records) + 1, max_points=out.n_points + 1,
                       dry_run=dry_run, remember=False)
    for t, c in res["by_type"].items():
        acc = totals.setdefault(t, {"accepted": 0, "duplicates": 0, "rejected": 0})
        for k in acc:
            acc[k] += c[k]
    errors.extend(res["errors"][: max(0, 20 - len(errors))])
    out.records.clear()
    out.series.clear()
    out.n_points = 0


def run_import(conn, path: Path, *, dry_run: bool = False, progress: Callable[[str], None] | None = None) -> dict:
    """Import an export folder or zip into the store. Returns counts by type and stream (no values)."""
    archive = Archive(path)
    try:
        conv = Converter(archive)
        totals: dict[str, dict] = {}
        errors: list = []
        used = []
        for stream, fn in conv.plan():
            out = Out()
            for _ in fn(out):
                if len(out.records) >= FLUSH_RECORDS or out.n_points >= FLUSH_POINTS:
                    _flush(conn, out, totals, errors, dry_run)
            _flush(conn, out, totals, errors, dry_run)
            used.append(stream)
            if progress:
                progress(stream)
        skipped = sorted(s for s in archive.streams if s not in used and s not in SUPPORTED)
        result = {"root": archive.root or ".", "other_exports": archive.other_roots, "streams_total": len(archive.streams),
                  "streams_used": used, "streams_skipped": skipped, "by_type": dict(sorted(totals.items())),
                  "errors": errors, "dry_run": dry_run,
                  "missing": [t for t in KEY_TYPES if t not in totals]}
        result["time_check"] = time_check(conn) if not dry_run else None
    except Exception as exc:
        log(conn, "import", "error", "import_failed", f"{type(exc).__name__}", device_id=DEVICE_ID)
        raise
    finally:
        archive.close()
    msg = " ".join(f"{t}:{c['accepted']}/{c['duplicates']}/{c['rejected']}" for t, c in result["by_type"].items())
    if not dry_run:
        log(conn, "import", "warn" if any(c["rejected"] for c in totals.values()) else "info", "import_ok",
            f"streams={len(used)} types={msg}"[:1000], device_id=DEVICE_ID)
    return result


def time_check(conn) -> dict:
    """Records the SDK and the archive both have (same id): how many start at the same moment (±2 s).

    Checks the reading of CSV times (UTC + time_offset) against the SDK without showing any value."""
    rows = conn.execute(
        "SELECT e.type, COUNT(*) n, SUM(ABS(e.start_ms - s.start_ms) <= 2000) same FROM records e"
        " JOIN records s ON s.source='samsung_sdk' AND s.type=e.type AND s.rec_id=e.rec_id"
        " WHERE e.source=? GROUP BY e.type", (SOURCE,)).fetchall()
    return {r["type"]: {"matched": r["n"], "same_start": r["same"] or 0} for r in rows}


def survey(path: Path) -> dict:
    """Streams of the archive: name, rows, columns. No values."""
    archive = Archive(path)
    try:
        out = []
        for s in sorted(archive.streams):
            n = sum(1 for _ in archive.rows(s))
            out.append({"stream": s, "rows": n, "columns": archive.columns(s),
                        "imported": s in SUPPORTED or "resting_heart_rate" in s})
        return {"root": archive.root or ".", "other_exports": archive.other_roots, "streams": out}
    finally:
        archive.close()
