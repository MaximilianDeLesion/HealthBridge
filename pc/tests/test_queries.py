from datetime import date, timedelta

import pytest

from conftest import fake_phone
from healthbridge.db import connect_ro
from healthbridge.ingest import ingest_batch
from healthbridge.queries import Queries, QueryError


@pytest.fixture
def q(conn, settings):
    rb, sb = fake_phone.demo_data("dev-q", days=3)
    ingest_batch(conn, rb, "dev-q")
    ingest_batch(conn, sb, "dev-q")
    ro = connect_ro(settings.db_path)
    yield Queries(ro, settings)
    ro.close()


def test_ro_connection_cannot_write(q):
    import sqlite3

    with pytest.raises(sqlite3.OperationalError):
        q.conn.execute("DELETE FROM records")


def test_list_data_types(q):
    types = {t["type"]: t for t in q.list_data_types()["types"]}
    assert types["heart_rate"]["kind"] == "series" and types["heart_rate"]["unit"] == "bpm"
    assert types["steps"]["count"] == 45
    assert types["exercise_session"]["count"] == 3
    assert "mindfulness_session" in types


def test_get_records_and_limit(q, settings):
    r = q.get_records("steps", limit=10)
    assert r["count"] == 10 and r["truncated"] is True
    assert r["records"][0]["start"] < r["records"][-1]["start"]
    assert "count" in r["records"][0]
    today = date.today().isoformat()
    r = q.get_records("steps", today, today)
    assert r["count"] == 15 and not r["truncated"]
    assert q.get_records("steps", limit=10_000)["count"] == 45  # capped by max_items (200) but 45 exist
    settings.data["mcp"]["max_items"] = 5
    assert Queries(q.conn, settings).get_records("steps", limit=100)["count"] == 5


def test_records_hide_nested_lists(q):
    r = q.get_records("exercise_session")
    swim = next(x for x in r["records"] if x["sport"] == "swimming_pool")
    assert swim["laps_count"] == 30 and "laps" not in swim


def test_workouts(q):
    w = q.get_workouts()
    assert w["count"] == 3
    swims = q.get_workouts(sport="swim")["workouts"]
    assert len(swims) == 2
    s = swims[0]
    assert s["distance_m"] == 1500 and s["pace_s_per_100m"] > 0 and s["laps_count"] == 30
    full = q.get_workout(s["id"])
    assert len(full["laps"]) == 30 and len(full["segments"]) == 2
    assert "laps" not in full["values"]
    assert full["heart_rate_series"]["points"] > 0
    with pytest.raises(QueryError):
        q.get_workout(999999)


def test_series_downsampled(q):
    s = q.get_series("heart_rate")
    assert s["count"] <= 200 and s["step_sec"] >= 432
    s2 = q.get_series("heart_rate", step_sec=60)
    assert s2["step_sec"] >= 432 and "note" in s2
    today = date.today().isoformat()
    s3 = q.get_series("heart_rate", f"{today}T10:00:00", f"{today}T11:00:00", step_sec=60)
    assert s3["step_sec"] == 60 and 55 <= s3["count"] <= 61
    t, avg, mn, mx, n = s3["points"][0]
    assert mn <= avg <= mx and n >= 1
    with pytest.raises(QueryError):
        q.get_series("no_such_series")


def test_daily_summary(q):
    d = q.get_daily_summary(date.today().isoformat())
    assert d["steps"] > 0 and d["sleep_s"] > 6 * 3600 and 52 <= d["resting_hr_bpm"] <= 60
    assert d["hr_avg_bpm"] > 0 and d["workouts"] == 1 and d["weight_kg"] > 70
    assert len(d["workout_list"]) == 1
    empty = q.get_daily_summary("2001-01-01")
    assert empty.get("note") == "no data for this day"
    with pytest.raises(QueryError):
        q.get_daily_summary("01.12.2026")


def test_period_summary(q):
    today = date.today()
    p = q.get_period_summary((today - timedelta(days=10)).isoformat(), today.isoformat(), "week")
    assert p["count"] >= 1
    total_steps = sum(x.get("steps", 0) for x in p["periods"])
    assert total_steps == sum(r["count"] for r in q.get_records("steps")["records"])
    assert sum(x.get("workouts", 0) for x in p["periods"]) == 3
    m = q.get_period_summary(group_by="month")
    assert m["periods"] and m["periods"][0]["period"].count("-") == 1
    with pytest.raises(QueryError):
        q.get_period_summary(group_by="year")


def test_type_filter(q, settings):
    settings.data["mcp"]["denied_types"] = ["weight"]
    qq = Queries(q.conn, settings)
    assert "weight" not in {t["type"] for t in qq.list_data_types()["types"]}
    with pytest.raises(QueryError, match="not allowed"):
        qq.get_records("weight")
    assert "weight_kg" not in qq.get_daily_summary(date.today().isoformat())
    settings.data["mcp"]["allowed_types"] = ["steps"]
    assert {t["type"] for t in Queries(q.conn, settings).list_data_types()["types"]} == {"steps"}


def test_sync_status(q):
    s = q.sync_status()
    assert s["receiver"] in ("running", "not_running")
    assert s["counts"]["heart_rate"] > 0 and s["last_sync_at"] and s["batches_total"] == 2
