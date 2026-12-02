"""Phone simulator for the HealthBridge receiver (stdlib only).

Pairs by a `healthbridge://pair?...` URI (or host/port/fingerprint + key), pins the certificate
fingerprint, and sends deterministic demo data as the phone does (docs/PROTOCOL.md). The data is fake.
Profiles:
  sdk  (default) — Samsung Health Data SDK shape: pool swims with lengths (SwimmingLog), a run with its
       heart-rate log, sleep with stages and score, daily steps / activity summary / Energy score,
       body composition; heart rate, SpO2 and skin temperature series.
  hc   — Health Connect shape (S2 demo): workouts with laps and segments, hourly steps, sleep, resting heart
       rate, weight, an unknown type, heart-rate series.
  both — sdk + hc, as if Samsung Health data also came via Health Connect (to see the dedup by origin).

    python tools/fake_phone.py --pair-uri "healthbridge://pair?h=...&p=8765&fp=...&k=...&n=PC"
    python tools/fake_phone.py --pair-uri ... --repeat 2 --new-batch-id --profile both
    python tools/fake_phone.py --pair-uri ... --repeat 1 --delete-last-workout --reconcile
Deletions (PROTOCOL.md, «Удаления и сверка»): --delete-last-workout sends `deleted` for the newest workout,
--reconcile sends `present` for workouts without the oldest one, so the PC hides both.

Queue (PROTOCOL.md, «Очередь и повторы», S5) — the phone's outbox, to check that batches survive a switched-off PC
and arrive without duplicates (pair first with a normal run, it keeps the token in --state):
    python tools/fake_phone.py --pair-uri ... --queue %TEMP%/hb_queue --enqueue   # PC off: batches wait
    python tools/fake_phone.py --pair-uri ... --queue %TEMP%/hb_queue             # PC on: the queue is sent
--dry-run sends the demo batches to POST /v1/dry-run instead: the PC checks and counts, stores nothing.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import http.client
import json
import random
import ssl
import sys
import tempfile
import time as _time
import uuid
from datetime import datetime, time, timedelta
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

GZIP_THRESHOLD = 64 * 1024
SOURCE = "health_connect"
DEVICE = "Galaxy Watch (fake)"
ORIGIN = "com.sec.android.app.shealth"
SDK_SOURCE = "samsung_sdk"
SDK_DEVICE = "Galaxy Watch Ultra (fake)"
PROFILES = ("sdk", "hc", "both")


class PinError(Exception):
    pass


class HttpError(Exception):
    def __init__(self, status: int, body: dict):
        super().__init__(f"HTTP {status}: {body}")
        self.status, self.body = status, body


def parse_pair_uri(uri: str) -> dict:
    u = urlsplit(uri)
    if u.scheme != "healthbridge" or u.netloc != "pair":
        raise ValueError("not a healthbridge://pair URI")
    q = {k: v[0] for k, v in parse_qs(u.query).items()}
    return {"host": q["h"], "port": int(q["p"]), "fp": q["fp"].lower(), "key": q["k"], "name": q.get("n")}


class Phone:
    def __init__(self, host: str, port: int, fp: str, token: str | None = None, timeout: float = 30):
        self.host, self.port, self.fp, self.token, self.timeout = host, port, fp.lower(), token, timeout
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE  # trust comes from the pinned fingerprint only
        self.ctx = ctx

    def request(self, method: str, path: str, body=None, *, auth: bool = True, raw: bytes | None = None,
                headers: dict | None = None) -> tuple[int, dict]:
        conn = http.client.HTTPSConnection(self.host, self.port, context=self.ctx, timeout=self.timeout)
        try:
            conn.connect()
            der = conn.sock.getpeercert(binary_form=True)
            got = hashlib.sha256(der).hexdigest()
            if got != self.fp:
                raise PinError(f"certificate fingerprint mismatch: {got[:16]}... != {self.fp[:16]}...")
            h = {"Accept": "application/json"}
            data = raw
            if body is not None:
                data = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
                h["Content-Type"] = "application/json; charset=utf-8"
                if len(data) > GZIP_THRESHOLD:
                    data = gzip.compress(data)
                    h["Content-Encoding"] = "gzip"
            if auth and self.token:
                h["Authorization"] = f"Bearer {self.token}"
            h.update(headers or {})
            conn.request(method, path, body=data, headers=h)
            resp = conn.getresponse()
            text = resp.read().decode("utf-8")
            try:
                payload = json.loads(text) if text else {}
            except ValueError:
                payload = {"raw": text}
            return resp.status, payload
        finally:
            conn.close()

    def call(self, method: str, path: str, body=None, **kw) -> dict:
        status, payload = self.request(method, path, body, **kw)
        if status != 200:
            raise HttpError(status, payload)
        return payload

    def hello(self) -> dict:
        return self.call("GET", "/v1/hello")

    def pair(self, key: str, device_id: str, device_name: str = "Galaxy Z Fold (fake)") -> str:
        res = self.call("POST", "/v1/pair", {"pair_key": key, "device_id": device_id, "device_name": device_name},
                        auth=False)
        self.token = res["device_token"]
        return self.token

    def send(self, batch: dict) -> dict:
        return self.call("POST", "/v1/records", batch)

    def dry_run(self, batch: dict) -> dict:
        return self.call("POST", "/v1/dry-run", batch)

    def status(self) -> dict:
        return self.call("GET", "/v1/status")

    def log(self, since: str = "") -> dict:
        return self.call("GET", f"/v1/log?since={since}")


# --- demo data -----------------------------------------------------------------------------------
def _iso(dt: datetime) -> str:
    return dt.isoformat(timespec="seconds")


def demo_data(device_id: str, days: int = 3, today=None, seed: int = 7, profile: str = "hc", hc: bool = True):
    """Deterministic fake data for the last `days` days -> (records batch, series batch).

    profile "hc" is the S2 demo (Health Connect shape); "sdk" and "both" see sdk_demo_data()."""
    if profile != "hc" and hc:
        return sdk_demo_data(device_id, days, today, seed, with_hc=profile == "both")
    rnd = random.Random(seed)
    tz = datetime.now().astimezone().tzinfo
    today = today or datetime.now(tz).date()
    records: list[dict] = []
    points: list[list] = []

    def rec(rtype, rid, start, end, values, raw=None):
        r = {"source": SOURCE, "type": rtype, "id": rid, "start": _iso(start), "values": values,
             "device": DEVICE, "origin_app": ORIGIN, "raw": raw or {}}
        if end is not None:
            r["end"] = _iso(end)
        records.append(r)

    for d in range(days - 1, -1, -1):
        day = today - timedelta(days=d)
        base = datetime.combine(day, time(0, 0), tzinfo=tz)
        tag = day.isoformat()
        for h in range(7, 22):
            s = base + timedelta(hours=h)
            rec("steps", f"demo-{tag}-steps-{h:02d}", s, s + timedelta(hours=1), {"count": rnd.randint(150, 1400)})
        rec("distance", f"demo-{tag}-distance", base + timedelta(hours=7), base + timedelta(hours=22),
            {"distance_m": rnd.randint(4000, 9000)})
        rec("active_calories_burned", f"demo-{tag}-active-kcal", base + timedelta(hours=7),
            base + timedelta(hours=22), {"energy_kcal": rnd.randint(300, 700)})
        s_start = base - timedelta(minutes=rnd.randint(20, 90))
        s_end = base + timedelta(hours=7, minutes=rnd.randint(0, 40))
        rec("sleep_session", f"demo-{tag}-sleep", s_start, s_end,
            {"duration_s": int((s_end - s_start).total_seconds()), "deep_s": 4800, "rem_s": 5400, "light_s": 12000})
        rec("resting_heart_rate", f"demo-{tag}-rhr", base + timedelta(hours=8), None, {"bpm": rnd.randint(52, 60)})
        rec("weight", f"demo-{tag}-weight", base + timedelta(hours=7, minutes=50), None,
            {"weight_kg": round(78 + rnd.uniform(-0.6, 0.6), 1)})
        rec("mindfulness_session", f"demo-{tag}-mind", base + timedelta(hours=21), base + timedelta(hours=21, minutes=10),
            {"duration_s": 600})  # a type the receiver does not know: stored as is
        # heart rate once a minute
        for m in range(0, 24 * 60):
            hr = 58 + 10 * (7 <= m // 60 < 22) + rnd.randint(-4, 4)
            points.append([_iso(base + timedelta(minutes=m)), hr])
        # workouts
        if d % 2 == 0:
            ws = base + timedelta(hours=18, minutes=5)
            laps = []
            t = ws
            for i in range(30):
                dur = rnd.randint(52, 62)
                laps.append({"start": _iso(t), "end": _iso(t + timedelta(seconds=dur)), "distance_m": 50,
                             "duration_s": dur, "stroke": "freestyle", "strokes": rnd.randint(28, 36)})
                t += timedelta(seconds=dur + 10)
            rec("exercise_session", f"demo-{tag}-swim", ws, t,
                {"sport": "swimming_pool", "pool_length_m": 25, "distance_m": 1500, "avg_hr_bpm": 128,
                 "max_hr_bpm": 151, "energy_kcal": 410, "laps": laps,
                 "segments": [{"start": laps[0]["start"], "end": laps[9]["end"], "distance_m": 500, "stroke": "freestyle"},
                              {"start": laps[10]["start"], "end": laps[29]["end"], "distance_m": 1000,
                               "stroke": "freestyle"}]})
            for m in range(0, int((t - ws).total_seconds() // 60)):
                points.append([_iso(ws + timedelta(minutes=m, seconds=30)), 120 + rnd.randint(-8, 25)])
        else:
            ws = base + timedelta(hours=7, minutes=15)
            segs, t = [], ws
            for km in range(5):
                dur = rnd.randint(320, 360)
                segs.append({"start": _iso(t), "end": _iso(t + timedelta(seconds=dur)), "distance_m": 1000,
                             "duration_s": dur})
                t += timedelta(seconds=dur)
            rec("exercise_session", f"demo-{tag}-run", ws, t,
                {"sport": "running", "distance_m": 5000, "avg_hr_bpm": 146, "max_hr_bpm": 171, "energy_kcal": 380,
                 "segments": segs})
    points.sort(key=lambda p: p[0])
    now = _iso(datetime.now(tz))
    if not hc:
        return records, [{"type": "heart_rate", "source": SOURCE, "ref": None, "unit": "bpm", "points": points}]
    records_batch = {"batch_id": str(uuid.uuid4()), "device_id": device_id, "sent_at": now,
                     "records": records, "series": []}
    series_batch = {"batch_id": str(uuid.uuid4()), "device_id": device_id, "sent_at": now, "records": [],
                    "series": [{"type": "heart_rate", "source": SOURCE, "ref": None, "unit": "bpm",
                                "points": points}]}
    return records_batch, series_batch


STROKES = ("freestyle", "breaststroke", "backstroke", "kickboard")


def sdk_demo_data(device_id: str, days: int = 3, today=None, seed: int = 7, with_hc: bool = False):
    """Samsung Health Data SDK shaped fake data (PROTOCOL.md, «Источник samsung_sdk")."""
    rnd = random.Random(seed + 1)
    tz = datetime.now().astimezone().tzinfo
    today = today or datetime.now(tz).date()
    records: list[dict] = []
    hr: list[list] = []
    spo2: list[list] = []
    skin: list[list] = []
    ex_series: list[dict] = []

    def rec(rtype, rid, start, end, values):
        r = {"source": SDK_SOURCE, "type": rtype, "id": rid, "start": _iso(start), "values": values,
             "device": SDK_DEVICE, "origin_app": ORIGIN}
        if end is not None:
            r["end"] = _iso(end)
        records.append(r)

    for d in range(days - 1, -1, -1):
        day = today - timedelta(days=d)
        base = datetime.combine(day, time(0, 0), tzinfo=tz)
        nxt = base + timedelta(days=1)
        tag = day.isoformat()
        uid = f"sdk-{tag}"
        rec("steps", f"daily:{tag}", base, nxt, {"count": rnd.randint(6000, 14000)})
        rec("activity_summary", f"daily:{tag}", base, nxt,
            {"active_time_s": rnd.randint(3000, 7000), "active_energy_kcal": rnd.randint(400, 800),
             "total_energy_kcal": rnd.randint(2200, 2900), "distance_m": rnd.randint(5000, 11000)})
        rec("energy_score", f"daily:{tag}", base, None, {"score": rnd.randint(55, 95)})
        # sleep: stages cycle light -> deep -> light -> rem, a short awake in the middle
        s_start = base - timedelta(minutes=rnd.randint(30, 80))
        t, stages, totals = s_start, [], {"light": 0, "deep": 0, "rem": 0, "awake": 0}
        for i in range(5):
            for stage, mins in (("light", 30), ("deep", 25 - 3 * i), ("light", 20), ("rem", 15 + 4 * i)):
                stages.append({"start": _iso(t), "end": _iso(t + timedelta(minutes=mins)), "stage": stage})
                totals[stage] += mins * 60
                t += timedelta(minutes=mins)
            if i == 2:
                stages.append({"start": _iso(t), "end": _iso(t + timedelta(minutes=6)), "stage": "awake"})
                totals["awake"] += 360
                t += timedelta(minutes=6)
        rec("sleep_session", f"{uid}-sleep", s_start, t,
            {"duration_s": int((t - s_start).total_seconds()), "light_s": totals["light"], "deep_s": totals["deep"],
             "rem_s": totals["rem"], "awake_s": totals["awake"], "sleep_score": rnd.randint(70, 92),
             "stages": stages})
        rec("body_composition", f"{uid}-body", base + timedelta(hours=7, minutes=40), None,
            {"weight_kg": round(78 + rnd.uniform(-0.6, 0.6), 1), "body_fat_pct": 18.5, "bmi": 24.1})
        for m in range(0, 24 * 60, 2):
            hr.append([_iso(base + timedelta(minutes=m)), 57 + 11 * (7 <= m // 60 < 22) + rnd.randint(-4, 4)])
        for h in range(1, 6):
            spo2.append([_iso(base + timedelta(hours=h)), rnd.randint(94, 99)])
            skin.append([_iso(base + timedelta(hours=h)), round(33 + rnd.uniform(-0.8, 0.8), 1)])
        if d % 2 == 0:
            # pool swim, 25 m: 3 series with rest; SDK lengths carry no start time
            ws = base + timedelta(hours=18, minutes=5)
            laps, swim_t, rest = [], 0.0, 0
            plan = [("freestyle", 16), ("breaststroke", 8), ("freestyle", 12), ("kickboard", 4)]
            for n, (stroke, lengths) in enumerate(plan, start=1):
                for _ in range(lengths):
                    dur = round(rnd.uniform(24, 34) + (6 if stroke != "freestyle" else 0), 1)
                    laps.append({"index": len(laps) + 1, "interval": 1, "duration_s": dur,
                                 "strokes": rnd.randint(14, 22), "stroke": stroke, "distance_m": 25})
                    swim_t += dur
                rest += 60
            dur_total = swim_t + rest
            rid = f"{uid}-swim"
            rec("exercise_session", rid, ws, ws + timedelta(seconds=dur_total),
                {"sport": "pool_swimming", "title": "Бассейн", "duration_s": round(dur_total, 1),
                 "distance_m": 25 * len(laps), "energy_kcal": 420, "avg_hr_bpm": 131, "max_hr_bpm": 156,
                 "swim": {"pool_length": 25, "pool_length_unit": "meter", "pool_length_m": 25,
                          "distance_m": 25 * len(laps), "duration_s": round(swim_t, 1), "lengths": len(laps)},
                 "laps": laps})
            ex_series.append({"type": "exercise_heart_rate", "source": SDK_SOURCE, "ref": rid, "unit": "bpm",
                              "points": [[_iso(ws + timedelta(seconds=10 * k)), 118 + rnd.randint(-6, 30)]
                                         for k in range(int(dur_total // 10))]})
        else:
            ws = base + timedelta(hours=7, minutes=15)
            rid = f"{uid}-run"
            rec("exercise_session", rid, ws, ws + timedelta(minutes=29),
                {"sport": "running", "duration_s": 1740, "distance_m": 5000, "energy_kcal": 380, "avg_hr_bpm": 146,
                 "max_hr_bpm": 171, "avg_speed_m_s": 2.87, "avg_cadence_per_min": 168, "vo2max_ml_kg_min": 47.5})
            ex_series.append({"type": "exercise_heart_rate", "source": SDK_SOURCE, "ref": rid, "unit": "bpm",
                              "points": [[_iso(ws + timedelta(seconds=5 * k)), 140 + rnd.randint(-10, 25)]
                                         for k in range(1740 // 5)]})
    series = [{"type": "heart_rate", "source": SDK_SOURCE, "ref": None, "unit": "bpm", "points": hr},
              {"type": "oxygen_saturation", "source": SDK_SOURCE, "ref": None, "unit": "pct", "points": spo2},
              {"type": "skin_temperature", "source": SDK_SOURCE, "ref": None, "unit": "c", "points": skin},
              *ex_series]
    if with_hc:
        hc_records, hc_series = demo_data(device_id, days, today, seed, hc=False)
        records += hc_records
        series += hc_series
    now = _iso(datetime.now(tz))
    return ({"batch_id": str(uuid.uuid4()), "device_id": device_id, "sent_at": now, "records": records,
             "series": []},
            {"batch_id": str(uuid.uuid4()), "device_id": device_id, "sent_at": now, "records": [],
             "series": series})


def deletion_batch(device_id: str, deleted=(), present=()) -> dict:
    """A batch with only deletions / reconciliation (records and series empty)."""
    return {"batch_id": str(uuid.uuid4()), "device_id": device_id, "sent_at": _iso(datetime.now().astimezone()),
            "records": [], "series": [], "deleted": list(deleted), "present": list(present)}


def workout_deletions(records_batch: dict, delete_last: bool, reconcile: bool) -> tuple[list, list]:
    """Demo deletions: the newest workout by key; reconciliation without the oldest workout."""
    ws = sorted((r for r in records_batch["records"] if r["type"] == "exercise_session"), key=lambda r: r["start"])
    deleted, present = [], []
    if delete_last and ws:
        deleted.append({"source": ws[-1]["source"], "type": "exercise_session", "id": ws[-1]["id"]})
    if reconcile and ws:
        by_source: dict[str, list] = {}
        for r in ws:
            by_source.setdefault(r["source"], []).append(r)
        for src, items in by_source.items():
            lo = datetime.fromisoformat(items[0]["start"]) - timedelta(minutes=1)
            present.append({"source": src, "type": "exercise_session", "from": _iso(lo),
                            "to": _iso(datetime.now().astimezone()), "ids": [r["id"] for r in items[1:]]})
    return deleted, present


# --- outbox (the phone's queue) ------------------------------------------------------------------
class Outbox:
    """Queue of unsent batches, as on the phone (PROTOCOL.md «Очередь и повторы»): one file per batch, built once
    (same batch_id on every retry), sent strictly in order, removed only after 200."""

    def __init__(self, path):
        self.dir = Path(path)
        self.dir.mkdir(parents=True, exist_ok=True)

    def entries(self) -> list[Path]:
        return sorted(self.dir.glob("*.json"))

    def __len__(self) -> int:
        return len(self.entries())

    def put(self, batch: dict) -> None:
        last = self.entries()
        seq = int(last[-1].stem) + 1 if last else 1
        tmp = self.dir / f"{seq:012d}.tmp"
        tmp.write_text(json.dumps(batch, ensure_ascii=False), encoding="utf-8")
        tmp.replace(self.dir / f"{seq:012d}.json")

    def drain(self, phone: "Phone", attempts: int = 3, pause_s: float = 2.0, sleep=_time.sleep) -> dict:
        """Send in order. Network error / 5xx after `attempts` tries — stop, the batch stays; 401/409/pin — stop;
        other 4xx — the batch is dropped (a retry would not help)."""
        sent, dropped = [], []
        for f in self.entries():
            batch = json.loads(f.read_text(encoding="utf-8"))
            pause, res, stop = pause_s, None, None
            for i in range(attempts):
                try:
                    res = phone.send(batch)
                    break
                except PinError:
                    return {"sent": sent, "dropped": dropped, "left": len(self), "stopped": "pin"}
                except HttpError as e:
                    if e.status in (401, 409):
                        return {"sent": sent, "dropped": dropped, "left": len(self), "stopped": f"http_{e.status}"}
                    if e.status < 500:
                        dropped.append({"batch_id": batch["batch_id"], "status": e.status, "body": e.body})
                        f.unlink()
                        stop = "dropped"
                        break
                    stop = f"http_{e.status}"
                except OSError as e:  # refused, timeout, unreachable: the PC is off
                    stop = f"network ({type(e).__name__})"
                if i < attempts - 1:
                    sleep(pause)
                    pause *= 2
            if res is None:
                if stop == "dropped":
                    continue
                return {"sent": sent, "dropped": dropped, "left": len(self), "stopped": stop}
            f.unlink()
            sent.append(res)
        return {"sent": sent, "dropped": dropped, "left": 0, "stopped": None}


def run_queue(pair: dict, state_path: Path, queue_dir: Path, *, enqueue: bool, days: int = 3, out=print,
              profile: str = "sdk", attempts: int = 3, pause_s: float = 2.0) -> dict:
    """--queue: optionally put the demo batches into the queue, then try to send the whole queue."""
    state = _load_state(state_path)
    if not state.get("token") or state.get("fp") != pair["fp"]:
        raise SystemExit("not paired with this PC: run once without --queue first (PC on)")
    box = Outbox(queue_dir)
    if enqueue:
        records_batch, series_batch = demo_data(state["device_id"], days=days, profile=profile)
        box.put(records_batch)
        box.put(series_batch)
        out(f"queued 2 batches ({len(records_batch['records'])} records, "
            f"{sum(len(s['points']) for s in series_batch['series'])} points); in queue: {len(box)}")
    phone = Phone(pair["host"], pair["port"], pair["fp"], state["token"], timeout=10)
    res = box.drain(phone, attempts=attempts, pause_s=pause_s)
    for r in res["sent"]:
        out(f"sent {r['batch_id'][:8]}: accepted={r['accepted']} duplicates={r['duplicates']} rejected={r['rejected']}")
    if res["stopped"]:
        out(f"PC not available ({res['stopped']}): {res['left']} batch(es) stay in the queue — run again when it is on")
    else:
        out("queue is empty: everything arrived")
    return res


# --- CLI -----------------------------------------------------------------------------------------
def _load_state(path: Path) -> dict:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def run(pair: dict, state_path: Path, *, repeat: int = 2, new_batch_id: bool = False, days: int = 3,
        out=print, profile: str = "sdk", delete_last: bool = False, reconcile: bool = False,
        dry_run: bool = False) -> dict:
    """Pair if needed, send demo batches. Returns a summary used by tests."""
    state = _load_state(state_path)
    same_pc = state.get("fp") == pair["fp"] and state.get("host") == pair["host"] and state.get("port") == pair["port"]
    device_id = state.get("device_id") or str(uuid.uuid4())
    phone = Phone(pair["host"], pair["port"], pair["fp"], state.get("token") if same_pc else None)
    hello = phone.hello()
    out(f"hello: {hello}")
    if not hello.get("paired"):
        if not pair.get("key"):
            raise SystemExit("not paired and no pair key given")
        phone.pair(pair["key"], device_id)
        out(f"paired as {device_id}")
        state = {"host": pair["host"], "port": pair["port"], "fp": pair["fp"], "device_id": device_id,
                 "token": phone.token}
        state_path.write_text(json.dumps(state), encoding="utf-8")
    records_batch, series_batch = demo_data(device_id, days=days, profile=profile)
    summary: dict = {"device_id": device_id, "records": [], "series": [], "new_batch_id": None}
    if dry_run:
        if "dry_run" not in set(hello.get("features") or []):
            raise SystemExit("receiver is outdated (no dry_run in /v1/hello features) — restart it; nothing sent")
        for b in (records_batch, series_batch):
            res = phone.dry_run(b)
            summary["records" if b is records_batch else "series"].append(res)
            out(f"dry run {b['batch_id'][:8]}: would accept={res['accepted']} duplicates={res['duplicates']} "
                f"rejected={res['rejected']} (nothing stored)")
        summary["status"] = phone.status()
        return summary
    for i in range(repeat):
        res = phone.send(records_batch)
        summary["records"].append(res)
        out(f"records batch {records_batch['batch_id'][:8]} try {i + 1}: accepted={res['accepted']} "
            f"duplicates={res['duplicates']} rejected={res['rejected']}")
    for i in range(repeat):
        res = phone.send(series_batch)
        summary["series"].append(res)
        out(f"series batch {series_batch['batch_id'][:8]} try {i + 1}: accepted={res['accepted']} "
            f"duplicates={res['duplicates']} rejected={res['rejected']}")
    if new_batch_id:
        again = dict(records_batch, batch_id=str(uuid.uuid4()))
        res = phone.send(again)
        summary["new_batch_id"] = res
        out(f"same records, new batch_id {again['batch_id'][:8]}: accepted={res['accepted']} "
            f"duplicates={res['duplicates']} rejected={res['rejected']}")
    features = set(hello.get("features") or [])
    if (delete_last or reconcile) and not {"deleted", "present"} <= features:
        out("receiver is outdated (no deleted/present in /v1/hello features): deletions not sent — restart it")
        summary["deletions"] = None
    elif delete_last or reconcile:
        deleted, present = workout_deletions(records_batch, delete_last, reconcile)
        res = phone.send(deletion_batch(device_id, deleted, present))
        summary["deletions"] = res
        out(f"deletions: deleted={res.get('deleted')} unknown={res.get('deleted_unknown')} errors={res['errors']}")
    summary["status"] = phone.status()
    out(f"status: db_records={summary['status']['db_records']} counts={summary['status']['counts']}")
    return summary


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description="HealthBridge phone simulator (fake data)")
    p.add_argument("--pair-uri", help="healthbridge://pair?... from `healthbridge pair --json`")
    p.add_argument("--host")
    p.add_argument("--port", type=int, default=8765)
    p.add_argument("--fp", help="SHA-256 certificate fingerprint (64 hex)")
    p.add_argument("--key", help="one-time pair key")
    p.add_argument("--state", default=str(Path(tempfile.gettempdir()) / "healthbridge_fake_phone.json"),
                   help="where the simulator keeps its device id and token")
    p.add_argument("--repeat", type=int, default=2, help="send each batch N times with the same batch_id")
    p.add_argument("--new-batch-id", action="store_true", help="resend the same records under a new batch_id")
    p.add_argument("--days", type=int, default=3)
    p.add_argument("--delete-last-workout", action="store_true", help="then send a deletion of the newest workout")
    p.add_argument("--reconcile", action="store_true", help="then send a reconciliation without the oldest workout")
    p.add_argument("--profile", choices=PROFILES, default="sdk",
                   help="data shape: sdk (Samsung Health Data SDK), hc (Health Connect), both")
    p.add_argument("--dry-run", action="store_true", help="send to POST /v1/dry-run: checked, nothing stored")
    p.add_argument("--queue", help="outbox folder: send the queued batches in order (see --enqueue)")
    p.add_argument("--enqueue", action="store_true", help="with --queue: first add the demo batches to the queue")
    a = p.parse_args(argv)
    if a.pair_uri:
        pair = parse_pair_uri(a.pair_uri)
    elif a.host and a.fp:
        pair = {"host": a.host, "port": a.port, "fp": a.fp.lower().replace(" ", ""), "key": a.key}
    else:
        p.error("give --pair-uri or --host and --fp")
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except (AttributeError, ValueError):
        pass
    try:
        if a.queue:
            res = run_queue(pair, Path(a.state), Path(a.queue), enqueue=a.enqueue, days=a.days, profile=a.profile)
            return 2 if res["stopped"] else 0
        run(pair, Path(a.state), repeat=a.repeat, new_batch_id=a.new_batch_id, days=a.days, profile=a.profile,
            delete_last=a.delete_last_workout, reconcile=a.reconcile, dry_run=a.dry_run)
    except (PinError, HttpError, OSError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
