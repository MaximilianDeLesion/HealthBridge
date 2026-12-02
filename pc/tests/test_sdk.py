"""S3: Samsung Health Data SDK records (PROTOCOL.md, «Источник samsung_sdk») and the dedup with Health Connect."""

from datetime import date

import pytest

from conftest import batch, fake_phone, rec
from healthbridge.db import connect_ro
from healthbridge.ingest import ingest_batch
from healthbridge.queries import Queries, swim_summary


def _q(conn, settings, profile, days=3):
    rb, sb = fake_phone.demo_data("dev-sdk", days=days, profile=profile)
    r1 = ingest_batch(conn, rb, "dev-sdk")
    r2 = ingest_batch(conn, sb, "dev-sdk")
    assert r1["rejected"] == 0 and r2["rejected"] == 0, (r1["errors"], r2["errors"])
    return Queries(connect_ro(settings.db_path), settings)


@pytest.fixture
def sdk(conn, settings):
    q = _q(conn, settings, "sdk")
    yield q
    q.conn.close()


@pytest.fixture
def both(conn, settings):
    q = _q(conn, settings, "both")
    yield q
    q.conn.close()


def test_sdk_batch_shape():
    rb, sb = fake_phone.demo_data("d", days=3, profile="sdk")
    assert {r["source"] for r in rb["records"]} == {"samsung_sdk"}
    swim = next(r for r in rb["records"] if r["values"].get("sport") == "pool_swimming")
    assert swim["values"]["swim"]["pool_length_m"] == 25 and all("start" not in x for x in swim["values"]["laps"])
    assert {s["type"] for s in sb["series"]} >= {"heart_rate", "oxygen_saturation", "skin_temperature",
                                                 "exercise_heart_rate"}


def test_swim_lengths_in_get_workout(sdk):
    swims = sdk.get_workouts(sport="swim")["workouts"]
    assert len(swims) == 2
    s = swims[0]
    assert s["source"] == "samsung_sdk" and s["pool_length_m"] == 25 and s["laps_count"] == 40
    assert s["distance_m"] == 1000 and s["pace_s_per_100m"] > 0
    full = sdk.get_workout(s["id"])
    assert len(full["laps"]) == 40 and "swim" not in full["values"]
    lap = full["laps"][0]
    assert lap["index"] == 1 and lap["stroke"] == "freestyle" and lap["strokes"] > 0 and lap["pace_s_per_100m"] > 0
    sm = full["swim_summary"]
    assert sm["pool_length_m"] == 25 and sm["lengths"] == 40 and sm["lengths_distance_m"] == 1000
    assert set(sm["by_stroke"]) == {"freestyle", "breaststroke", "kickboard"}
    assert sm["by_stroke"]["freestyle"]["lengths"] == 28
    assert sm["rest_s"] == pytest.approx(240, abs=1)  # 4 series x 60 s rest
    assert full["heart_rate_series"]["type"] == "exercise_heart_rate" and full["heart_rate_series"]["points"] > 100


def test_swim_without_lengths(conn, settings):
    w = rec(rtype="exercise_session", rid="u1", source="samsung_sdk", start="2026-12-01T18:00:00+03:00",
            end="2026-12-01T18:40:00+03:00",
            values={"sport": "pool_swimming", "swim": {"pool_length": 25, "pool_length_unit": "meter",
                                                        "pool_length_m": 25, "distance_m": 1200, "duration_s": 2000}})
    assert ingest_batch(conn, batch([w]), "d")["accepted"] == 1
    row = conn.execute("SELECT distance_m, pace_s_per_100m FROM workouts").fetchone()
    assert row["distance_m"] == 1200 and row["pace_s_per_100m"] > 0  # distance from swim totals
    full = Queries(conn, settings).get_workout("u1")
    assert full["swim_summary"]["lengths"] == 0 and "note" in full["swim_summary"]
    assert full["laps"] == []


@pytest.mark.parametrize("values, msg", [
    ({"sport": "pool_swimming", "swim": [1]}, "swim must be an object"),
    ({"sport": "pool_swimming", "laps": [1, 2]}, "items must be objects"),
])
def test_swim_validation(conn, values, msg):
    res = ingest_batch(conn, batch([rec(rtype="exercise_session", values=values)]), "d")
    assert res["rejected"] == 1 and msg in res["errors"][0]["message"]


def test_swim_summary_hc_laps_without_swim_object():
    assert swim_summary(None, [{"distance_m": 1000, "duration_s": 300}], 300) is None
    s = swim_summary(None, [{"stroke": "freestyle", "distance_m": 50, "duration_s": 60}], 70)
    assert s["lengths"] == 1 and s["rest_s"] == 10


def test_sleep_stages_and_score(sdk):
    today = date.today().isoformat()
    r = sdk.get_records("sleep_session")["records"]  # a night starts the evening before
    assert len(r) == 3 and r[0]["stages_count"] > 10 and r[0]["deep_s"] > 0
    d = sdk.get_daily_summary(today)
    assert d["sleep_s"] > 5 * 3600 and 70 <= d["sleep_score"] <= 92
    assert d["energy_score"] > 0 and d["weight_kg"] > 70  # weight from body_composition
    assert d["steps"] >= 6000 and d["distance_m"] >= 5000  # distance from activity_summary


def test_hc_copies_of_samsung_hidden_when_sdk_present(both):
    types = {t["type"]: t for t in both.list_data_types()["types"]}
    assert types["steps"]["sources"] == ["samsung_sdk"] and types["steps"]["count"] == 3
    assert types["exercise_session"]["count"] == 3  # 3 SDK workouts; 3 HC copies hidden
    assert {w["source"] for w in both.get_workouts()["workouts"]} == {"samsung_sdk"}
    assert both.get_records("sleep_session")["count"] == 3
    # types the SDK did not deliver stay visible from Health Connect
    assert "resting_heart_rate" in types and "mindfulness_session" in types
    # daily sums: one source per day, the SDK first
    today = date.today().isoformat()
    sdk_steps = both.get_records("steps", today, today)["records"][0]["count"]
    assert both.get_daily_summary(today)["steps"] == sdk_steps


def _local(day: str, hh: int) -> str:
    """Local time of the PC (days are counted in the PC time zone; CI runs in UTC)."""
    from datetime import datetime, time
    tz = datetime.now().astimezone().tzinfo
    return datetime.combine(date.fromisoformat(day), time(hh), tzinfo=tz).isoformat()


def test_other_apps_via_hc_stay(conn, settings):
    sdk_steps = rec(rid="daily:2026-12-01", source="samsung_sdk", start=_local("2026-12-01", 0),
                    end=_local("2026-12-02", 0), values={"count": 9000},
                    origin_app="com.sec.android.app.shealth")
    other = rec(rid="x1", start=_local("2026-11-30", 10), end=_local("2026-11-30", 11),
                values={"count": 700}, origin_app="com.example.tracker")
    samsung_copy = rec(rid="x2", values={"count": 9000}, origin_app="com.sec.android.app.shealth")
    ingest_batch(conn, batch([sdk_steps, other, samsung_copy]), "d")
    q = Queries(conn, settings)
    got = {r["source"] + ":" + str(r["count"]) for r in q.get_records("steps")["records"]}
    assert got == {"samsung_sdk:9000", "health_connect:700"}
    p = q.get_period_summary("2026-11-30", "2026-12-01", "week")
    assert sum(x.get("steps", 0) for x in p["periods"]) == 9700
