"""S6: import of the Samsung Health archive (PROTOCOL.md, «Источник samsung_export»), on a synthetic export."""

import json
from datetime import datetime

import pytest

from conftest import batch, rec
from export_fixture import DAY, make_export, zip_export
from healthbridge import cli
from healthbridge import export_import as ei
from healthbridge.db import connect_ro
from healthbridge.ingest import ingest_batch
from healthbridge.queries import Queries


@pytest.fixture
def export(tmp_path):
    return make_export(tmp_path / "Samsung Health")


def _q(settings):
    return Queries(connect_ro(settings.db_path), settings)


def _count(conn, table, **where):
    sql = f"SELECT COUNT(*) n FROM {table} WHERE source='samsung_export'"
    for k, v in where.items():
        sql += f" AND {k} = '{v}'"
    return conn.execute(sql).fetchone()["n"]


def test_archive_finds_streams_by_exact_name(export):
    a = ei.Archive(export.parent)  # the folder above the export is accepted too
    assert a.root == export.name and ei.EXERCISE in a.streams and f"{ei.EXERCISE}.weather" in a.streams
    assert a.streams[ei.EXERCISE].endswith(f"{ei.EXERCISE}.{export.name[-14:]}.csv")
    rows = list(a.rows(ei.HEART_RATE))
    assert rows[0]["heart_rate"] == "70" and rows[0]["datauuid"] == "hr-a"  # prefix stripped, BOM and metadata line skipped
    a.close()


def test_survey_lists_streams_without_values(export):
    info = ei.survey(export)
    by = {s["stream"]: s for s in info["streams"]}
    assert by[ei.STRESS]["rows"] == 1 and "score" in by[ei.STRESS]["columns"] and by[ei.STRESS]["imported"]
    assert not by["com.samsung.shealth.food_frequent"]["imported"]
    assert "40" not in json.dumps(by[ei.STRESS])  # the score itself is not shown


def test_import_maps_types_times_and_devices(conn, export):
    res = ei.run_import(conn, export)
    bt = res["by_type"]
    assert res["missing"] == [] and not res["errors"]
    assert bt["stress"]["accepted"] == 1 and bt["stress_bins"]["accepted"] == 3
    assert bt["heart_rate_variability"]["accepted"] == 1 and bt["hrv_rmssd"]["accepted"] == 4
    assert bt["respiratory_rate"]["accepted"] == 1 and bt["respiratory_rate_bins"]["accepted"] == 2
    assert bt["resting_heart_rate"]["accepted"] == 2 and bt["energy_score"]["accepted"] == 1  # stream + vitality
    assert bt["heart_rate"]["accepted"] == 4  # spot + 3 minute bins, the 999 summary dropped
    for t in ("sleep_session", "exercise_session", "steps", "body_composition", "blood_pressure"):
        assert bt[t]["accepted"] == 1, t
    assert bt["oxygen_saturation"]["accepted"] == 1 and bt["skin_temperature"]["accepted"] == 2
    assert f"{ei.EXERCISE}.weather" not in res["streams_used"]
    assert "com.samsung.shealth.food_frequent" in res["streams_skipped"]

    st = conn.execute("SELECT * FROM records WHERE type='stress'").fetchone()
    assert st["start"] == "2026-07-01T10:00:00.000+03:00" and st["end"] == "2026-07-01T11:00:00.000+03:00"
    assert st["device"] == "Test Watch" and st["origin_app"] == "com.sec.android.app.shealth" and st["rec_id"] == "s1"
    assert json.loads(st["values_json"]) == {"score": 40, "score_max": 60, "score_min": 20}
    assert conn.execute("SELECT COUNT(*) n FROM series WHERE type='stress_bins' AND ref='s1'").fetchone()["n"] == 3
    hrv = json.loads(conn.execute("SELECT values_json FROM records WHERE type='heart_rate_variability'").fetchone()[0])
    assert hrv == {"rmssd_ms": 43, "sdnn_ms": 40, "bins": 4}
    sl = json.loads(conn.execute("SELECT values_json FROM records WHERE type='sleep_session'").fetchone()[0])
    assert sl["duration_s"] == 8 * 3600 and sl["deep_s"] == 3600 and sl["awake_s"] == 600 and sl["sleep_score"] == 80
    assert [s["stage"] for s in sl["stages"]] == ["deep", "awake"]
    ex = conn.execute("SELECT * FROM workouts").fetchone()
    assert ex["sport"] == "running" and ex["duration_s"] == 1200 and ex["distance_m"] == 3000
    steps = conn.execute("SELECT rec_id, values_json FROM records WHERE type='steps'").fetchone()
    assert steps["rec_id"] == "daily:2026-07-01" and json.loads(steps["values_json"])["count"] == 5000
    hr_times = [r[0] for r in conn.execute("SELECT t FROM series WHERE type='heart_rate' ORDER BY t_ms")]
    assert hr_times[0] == "2026-07-01T08:00:00.000+03:00" and hr_times[1] == "2026-07-01T09:00:00.000+03:00"


def test_import_is_idempotent_and_zip_is_the_same(conn, export, tmp_path):
    ei.run_import(conn, export)
    n_rec = _count(conn, "records")
    n_pts = _count(conn, "series")
    res = ei.run_import(conn, zip_export(export, tmp_path / "export.zip"))
    assert all(c["accepted"] == 0 and c["rejected"] == 0 for c in res["by_type"].values()), res["by_type"]
    assert _count(conn, "records") == n_rec and _count(conn, "series") == n_pts
    assert conn.execute("SELECT COUNT(*) n FROM batches").fetchone()["n"] == 0  # the import is not a phone batch


def test_dry_run_stores_nothing(conn, export):
    res = ei.run_import(conn, export, dry_run=True)
    assert res["dry_run"] and res["by_type"]["stress"]["accepted"] == 1
    assert _count(conn, "records") == 0 and _count(conn, "series") == 0


def test_missing_resting_heart_rate_is_reported(conn, tmp_path):
    res = ei.run_import(conn, make_export(tmp_path, resting=False, vitality=False))
    assert res["missing"] == ["resting_heart_rate"]


def test_resting_heart_rate_from_energy_score(conn, settings, tmp_path):
    ei.run_import(conn, make_export(tmp_path, resting=False))
    row = conn.execute("SELECT rec_id, start, values_json FROM records WHERE type='resting_heart_rate'").fetchone()
    assert row["rec_id"] == "daily:2026-07-01" and row["start"].startswith("2026-07-01T00:00:00")
    assert json.loads(row["values_json"]) == {"bpm": 52, "basis": "sleeping_heart_rate"}
    es = json.loads(conn.execute("SELECT values_json FROM records WHERE type='energy_score'").fetchone()[0])
    assert es == {"score": 75, "sleeping_hr_bpm": 52, "sleeping_hrv_ms": 45}
    q = _q(settings)
    day = q.get_daily_summary("2026-07-01")
    assert day["resting_hr_bpm"] == 52 and day["energy_score"] == 75
    q.conn.close()


def test_mcp_shows_new_types_and_summaries(conn, settings, export):
    ei.run_import(conn, export)
    q = _q(settings)
    types = {t["type"]: t for t in q.list_data_types()["types"]}
    for t in ("stress", "heart_rate_variability", "respiratory_rate", "resting_heart_rate"):
        assert types[t]["sources"] == ["samsung_export"], t
    assert types["stress_bins"]["kind"] == "series" and types["hrv_rmssd"]["unit"] == "ms"
    r = q.get_records("stress", "2026-06-29", "2026-07-03")["records"]
    assert r[0]["score"] == 40 and r[0]["source"] == "samsung_export"
    s = q.get_series("hrv_rmssd", "2026-06-29", "2026-07-03")
    assert s["unit"] == "ms" and sum(p[4] for p in s["points"]) == 4

    def local_day(t):
        return datetime.fromisoformat(t).astimezone().date().isoformat()

    stress_day = q.get_daily_summary(local_day("2026-07-01T10:00:00+03:00"))
    assert stress_day["stress_avg"] == 40
    assert q.get_daily_summary(local_day("2026-07-01T01:00:00+03:00"))["hrv_rmssd_ms"] == 43
    assert q.get_daily_summary(local_day("2026-07-01T02:00:00+03:00"))["respiratory_rate_per_min"] == 14
    assert q.get_daily_summary(local_day("2026-07-01T07:00:00+03:00"))["resting_hr_bpm"] in (52, 53.5, 55)
    assert q.get_daily_summary(DAY.date().isoformat())["steps"] == 5000
    period = q.get_period_summary("2026-06-01", "2026-07-31", "month")["periods"]
    assert any("stress_avg" in p for p in period)
    assert q.sync_status()["last_archive_import_at"]
    q.conn.close()


def test_sdk_data_win_over_the_archive(conn, settings, export):
    ei.run_import(conn, export)
    # the SDK has heart rate from 09:01 local and steps for the same day; sleep from a later day only
    sdk = batch(records=[
        rec("steps", "daily:2026-07-01", start=datetime(2026, 7, 1).astimezone().isoformat(),
            end=datetime(2026, 7, 2).astimezone().isoformat(), values={"count": 6000}, source="samsung_sdk"),
        rec("sleep_session", "sdk-sleep", start="2026-07-05T23:00:00+03:00", end="2026-07-06T07:00:00+03:00",
            values={"duration_s": 28800}, source="samsung_sdk"),
    ], series=[{"type": "heart_rate", "source": "samsung_sdk", "unit": "bpm",
                "points": [["2026-07-01T09:01:00+03:00", 80], ["2026-07-01T09:30:00+03:00", 81]]}],
        device_id="dev-sdk")
    assert ingest_batch(conn, sdk, "dev-sdk")["rejected"] == 0
    q = _q(settings)
    assert q.get_daily_summary(DAY.date().isoformat())["steps"] == 6000  # SDK first, not 6000 + 5000
    hr = q.get_series("heart_rate", "2026-07-01T07:00:00+03:00", "2026-07-01T10:00:00+03:00", step_sec=60)
    # archive points before 09:01 (08:00, 09:00) stay; 09:01 and 09:02 of the archive are hidden by the SDK's
    assert sum(p[4] for p in hr["points"]) == 4
    sleeps = q.get_records("sleep_session", "2026-06-29", "2026-07-07")["records"]
    assert [s["source"] for s in sleeps] == ["samsung_export", "samsung_sdk"]  # the older night is the archive's
    q.conn.close()


def test_time_check_compares_with_sdk(conn, export):
    sdk = batch(records=[rec("exercise_session", "ex1", start="2026-07-01T10:00:00+03:00",
                             end="2026-07-01T10:20:00+03:00", values={"sport": "running"}, source="samsung_sdk")],
                device_id="dev-sdk")
    ingest_batch(conn, sdk, "dev-sdk")
    res = ei.run_import(conn, export)
    assert res["time_check"] == {"exercise_session": {"matched": 1, "same_start": 1}}


def test_cli_import_and_journal_without_values(home, settings, export, capsys):
    assert cli.main(["import-export", str(export)]) == 0
    out = capsys.readouterr().out
    assert "stress: 1 / 0 / 0" in out and "Готово" in out
    c = connect_ro(settings.db_path)
    row = c.execute("SELECT * FROM sync_log WHERE code='import_ok'").fetchone()
    assert row["step"] == "import" and "stress:1/0/0" in row["message"] and "Test Watch" not in row["message"]
    c.close()
    assert cli.main(["import-export", str(export), "--list"]) == 0
    assert "[импорт] com.samsung.shealth.stress" in capsys.readouterr().out
    assert cli.main(["import-export", str(export.parent / "nope")]) == 1


def test_repeated_moment_keeps_the_first_value():
    out = ei.Out()
    t = datetime(2026, 7, 1, 10, tzinfo=ei.timezone.utc)
    out.point("stress_bins", "s1", "score", t, 30)
    out.point("stress_bins", "s1", "score", t, 35)
    assert out.n_points == 1 and out.series[("stress_bins", "s1", "score")][0][1] == 30
