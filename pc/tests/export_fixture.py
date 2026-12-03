"""A small synthetic Samsung Health export, written in the export's own file conventions (no real data).

Every CSV starts with a metadata line, carries prefixed column names where the real files do, ends each row
with a trailing comma and starts with a BOM; payloads live under jsons/<stream>/<first char>/<name>.
Times are UTC with a UTC+0300 offset, so the local wall clock is three hours later than the stored time.
"""

from __future__ import annotations

import json
import zipfile
from datetime import datetime, timedelta, timezone
from pathlib import Path

STAMP = "20261203101500"
OFFSET = "UTC+0300"
TZ = timezone(timedelta(hours=3))
DAY = datetime(2026, 7, 1)  # local day of the synthetic data


def utc(local: datetime) -> datetime:
    return local - timedelta(hours=3)


def fmt(t: datetime) -> str:
    return t.strftime("%Y-%m-%d %H:%M:%S.000")


def ms(t_utc: datetime) -> int:
    return int(t_utc.replace(tzinfo=timezone.utc).timestamp() * 1000)


def write_csv(root: Path, stream: str, columns: list[str], rows: list[list], prefix: str = "") -> None:
    """Columns starting with '!' are written without the prefix (as in the real files)."""
    header = [c[1:] if c.startswith("!") else f"{prefix}{c}" for c in columns]
    lines = [f"{stream},6315001,3", ",".join(header)]
    lines += [",".join("" if v is None else str(v) for v in row) + "," for row in rows]
    (root / f"{stream}.{STAMP}.csv").write_text("﻿" + "\n".join(lines) + "\n", encoding="utf-8")


def write_json(root: Path, stream: str, name: str, payload) -> None:
    folder = root / "jsons" / stream / name[0]
    folder.mkdir(parents=True, exist_ok=True)
    (folder / name).write_text(json.dumps(payload), encoding="utf-8")


def make_export(parent: Path, *, resting: bool = True, vitality: bool = True) -> Path:
    root = parent / f"samsunghealth_test_{STAMP}"
    root.mkdir(parents=True)
    t = lambda h, m=0: utc(DAY + timedelta(hours=h, minutes=m))  # noqa: E731  (UTC time of local DAY h:m)

    write_csv(root, "com.samsung.health.device_profile", ["deviceuuid", "name", "model"],
              [["dev-watch", "Test Watch", "SM-TEST"]])

    # stress: one measurement 10:00-11:00 local, three 10-minute bins
    write_csv(root, "com.samsung.shealth.stress",
              ["score", "binning_data", "start_time", "end_time", "time_offset", "deviceuuid", "pkg_name", "max",
               "min", "datauuid"],
              [[40, "s1.binning_data.json", fmt(t(10)), fmt(t(11)), OFFSET, "dev-watch",
                "com.sec.android.app.shealth", 60, 20, "s1"]])
    write_json(root, "com.samsung.shealth.stress", "s1.binning_data.json",
               [{"score": 30 + 10 * i, "max": 50, "min": 10, "start_time": ms(t(10, 10 * i)),
                 "end_time": ms(t(10, 10 * i + 9))} for i in range(3)])

    # HRV: one night record 01:00 local with four 30 s bins
    write_csv(root, "com.samsung.health.hrv",
              ["start_time", "end_time", "time_offset", "binning_data", "deviceuuid", "datauuid"],
              [[fmt(t(1)), fmt(t(1, 2)), OFFSET, "h1.binning_data.json", "dev-watch", "h1"]])
    write_json(root, "com.samsung.health.hrv", "h1.binning_data.json",
               {"bins": [{"start_time": ms(t(1) + timedelta(seconds=30 * i)), "end_time": 0, "sdnn": 40.0,
                          "rmssd": 40.0 + 2 * i} for i in range(4)]})

    # respiratory rate: one night record with two bins
    write_csv(root, "com.samsung.health.respiratory_rate",
              ["average", "lower_limit", "upper_limit", "is_outlier", "binning_data", "start_time", "end_time",
               "time_offset", "datauuid"],
              [[14.0, 12.0, 16.0, 0, "r1.binning_data.json", fmt(t(2)), fmt(t(2, 2)), OFFSET, "r1"]])
    write_json(root, "com.samsung.health.respiratory_rate", "r1.binning_data.json",
               [{"respiratory_rate": 13.0 + i, "start_time": ms(t(2, i)), "end_time": ms(t(2, i + 1))}
                for i in range(2)])

    if resting:
        write_csv(root, "com.samsung.health.resting_heart_rate",
                  ["resting_heart_rate", "start_time", "time_offset", "datauuid"],
                  [[55, fmt(t(7)), OFFSET, "rhr1"]], prefix="com.samsung.health.resting_heart_rate.")

    if vitality:  # Energy score of the day; its sleeping heart rate is the resting heart rate
        write_csv(root, "com.samsung.shealth.vitality_score",
                  ["total_score", "shr_value", "shrv_value", "day_time", "create_time", "datauuid"],
                  [[75.0, 52.0, 45.0, fmt(DAY), fmt(DAY + timedelta(hours=8)), "v1"]])

    # heart rate: a spot reading at 08:00 local and a record of three minute bins 09:00-09:03 local whose own
    # summary value (999) must be ignored
    write_csv(root, "com.samsung.shealth.tracker.heart_rate",
              ["heart_rate", "start_time", "end_time", "binning_data", "time_offset", "!datauuid"],
              [[70, fmt(t(8)), fmt(t(8)), None, OFFSET, "hr-a"],
               [999, fmt(t(9)), fmt(t(9, 3)), "b1.binning_data.json", OFFSET, "hr-b"]],
              prefix="com.samsung.health.heart_rate.")
    write_json(root, "com.samsung.shealth.tracker.heart_rate", "b1.binning_data.json",
               [{"heart_rate": 60.0 + i, "heart_rate_min": 59.0, "heart_rate_max": 70.0, "start_time": ms(t(9, i)),
                 "end_time": ms(t(9, i) + timedelta(seconds=59))} for i in range(3)])

    write_csv(root, "com.samsung.shealth.tracker.oxygen_saturation",
              ["spo2", "heart_rate", "start_time", "end_time", "time_offset", "datauuid"],
              [[97, 60, fmt(t(3)), fmt(t(3)), OFFSET, "o1"]], prefix="com.samsung.health.oxygen_saturation.")

    write_csv(root, "com.samsung.health.skin_temperature",
              ["start_time", "end_time", "time_offset", "binning_data", "datauuid"],
              [[fmt(t(4)), fmt(t(4, 2)), OFFSET, "k1.binning_data.json", "k1"]])
    write_json(root, "com.samsung.health.skin_temperature", "k1.binning_data.json",
               [{"mean": 33.0, "min": 32.5, "max": 33.5, "start_time": ms(t(4, i))} for i in range(2)])

    # sleep 23:00 (day before) - 07:00 local with a deep and an awake stage
    night0 = utc(DAY - timedelta(hours=1))
    write_csv(root, "com.samsung.shealth.sleep",
              ["start_time", "end_time", "time_offset", "deviceuuid", "!sleep_score", "datauuid"],
              [[fmt(night0), fmt(t(7)), OFFSET, "dev-watch", 80, "sl1"]], prefix="com.samsung.health.sleep.")
    write_csv(root, "com.samsung.health.sleep_stage", ["start_time", "end_time", "stage", "time_offset", "sleep_id"],
              [[fmt(t(2)), fmt(t(3)), 40003, OFFSET, "sl1"], [fmt(t(3)), fmt(t(3, 10)), 40001, OFFSET, "sl1"]])

    # exercise: a 20-minute run 10:00 local; and a stream whose name extends the exercise stream's
    write_csv(root, "com.samsung.shealth.exercise",
              ["start_time", "end_time", "exercise_type", "duration", "calorie", "mean_heart_rate", "max_heart_rate",
               "distance", "time_offset", "deviceuuid", "datauuid"],
              [[fmt(t(10)), fmt(t(10, 20)), 1002, 1_200_000, 200.0, 150.0, 170.0, 3000.0, OFFSET, "dev-watch", "ex1"]],
              prefix="com.samsung.health.exercise.")
    write_csv(root, "com.samsung.shealth.exercise.weather", ["start_time", "temperature", "datauuid"],
              [[fmt(t(10)), 20.0, "wx1"]])

    # steps: one day for all devices (-2) and a phone-only row that must be ignored
    write_csv(root, "com.samsung.shealth.step_daily_trend",
              ["binning_data", "update_time", "source_type", "count", "calorie", "distance", "datauuid", "day_time"],
              [[None, fmt(DAY + timedelta(hours=23)), -2, 5000, 200.0, 3500.0, "st-all", fmt(DAY)],
               [None, fmt(DAY + timedelta(hours=23)), 0, 9999, 1.0, 1.0, "st-phone", fmt(DAY)]])

    write_csv(root, "com.samsung.health.weight", ["weight", "body_fat", "start_time", "time_offset", "datauuid"],
              [[70.0, 20.0, fmt(t(7, 30)), OFFSET, "w1"]], prefix="com.samsung.health.weight.")
    write_csv(root, "com.samsung.shealth.blood_pressure",
              ["systolic", "diastolic", "mean", "pulse", "start_time", "time_offset", "datauuid"],
              [[120, 80, 93, 60, fmt(t(8, 30)), OFFSET, "bp1"]], prefix="com.samsung.health.blood_pressure.")
    # a stream the importer does not know
    write_csv(root, "com.samsung.shealth.food_frequent", ["name", "datauuid"], [["x", "f1"]])
    return root


def zip_export(root: Path, dest: Path) -> Path:
    with zipfile.ZipFile(dest, "w", zipfile.ZIP_DEFLATED) as z:
        for p in root.rglob("*"):
            if p.is_file():
                z.write(p, Path(root.name) / p.relative_to(root))
    return dest
