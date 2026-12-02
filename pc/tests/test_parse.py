import pytest

from conftest import batch, rec
from healthbridge.ingest import BatchError, ItemError, check_batch, ingest_batch, validate_record, workout_row
from healthbridge.timeutil import TimeError, parse_bound, parse_iso


def test_parse_iso_requires_offset():
    assert parse_iso("2026-12-02T18:05:00+03:00").utcoffset().total_seconds() == 3 * 3600
    assert parse_iso("2026-12-02T15:05:00Z").utcoffset().total_seconds() == 0
    with pytest.raises(TimeError):
        parse_iso("2026-12-02T18:05:00")
    with pytest.raises(TimeError):
        parse_iso("yesterday")


def test_parse_bound_date_and_datetime():
    lo = parse_bound("2026-12-01")
    hi = parse_bound("2026-12-01", end=True)
    assert hi - lo in (23 * 3600_000, 24 * 3600_000, 25 * 3600_000)
    from datetime import datetime, timezone

    assert parse_bound("2026-12-01T00:00:00+00:00") == int(datetime(2026, 12, 1, tzinfo=timezone.utc).timestamp() * 1000)


def test_valid_record_normalized():
    n = validate_record(rec())
    assert n["start_ms"] < n["end_ms"]
    assert n["values"] == {"count": 100}
    assert len(n["hash"]) == 64


@pytest.mark.parametrize("bad, msg", [
    (rec(end="2026-12-01T09:00:00+03:00"), "end before start"),
    (rec(start="2026-12-01T10:00:00"), "without UTC offset"),
    (rec(source="google_fit"), "unknown source"),
    (rec(rid=""), "id"),
    (rec(values=[1, 2]), "values must be an object"),
    (rec(rtype="bad type!"), "type must match"),
    (rec(rtype="exercise_session", values={"laps": {"a": 1}}), "values.laps"),
    ("not an object", "record must be an object"),
])
def test_invalid_records(bad, msg):
    with pytest.raises(ItemError, match=msg):
        validate_record(bad)


def test_unknown_fields_ignored_and_instant_record():
    n = validate_record(rec(rtype="weight", end=None, values={"weight_kg": 78.1}, new_field={"x": 1}))
    assert n["end_ms"] is None


def test_batch_level_errors():
    with pytest.raises(BatchError) as e:
        check_batch([], 500, 20000)
    assert e.value.status == 422
    with pytest.raises(BatchError) as e:
        check_batch({"device_id": "d", "records": []}, 500, 20000)
    assert e.value.code == "schema"
    with pytest.raises(BatchError) as e:
        check_batch(batch(records=[rec(rid=str(i)) for i in range(3)]), 2, 20000)
    assert (e.value.status, e.value.code) == (413, "batch_too_large")
    pts = [["2026-12-01T10:00:00+03:00", 1]] * 5
    with pytest.raises(BatchError) as e:
        check_batch(batch(series=[{"type": "heart_rate", "source": "health_connect", "points": pts}]), 500, 4)
    assert e.value.status == 413


def test_partial_rejection_and_unknown_type(conn):
    res = ingest_batch(conn, batch(records=[
        rec(rid="ok"),
        rec(rid="bad", end="2026-12-01T09:00:00+03:00"),
        rec(rtype="mindfulness_session", rid="m1", values={"duration_s": 600}),
    ]), "dev-test-1")
    assert (res["accepted"], res["duplicates"], res["rejected"]) == (2, 0, 1)
    assert res["by_type"]["steps"] == {"accepted": 1, "duplicates": 0, "rejected": 1}
    assert res["by_type"]["mindfulness_session"]["accepted"] == 1
    assert res["errors"] == [{"index": 1, "key": "health_connect/steps/bad", "code": "schema",
                              "message": "end before start"}]
    assert conn.execute("SELECT COUNT(*) FROM records WHERE type='mindfulness_session'").fetchone()[0] == 1


def test_series_points_validation(conn):
    s = {"type": "heart_rate", "source": "health_connect", "ref": None, "unit": "bpm",
         "points": [["2026-12-01T10:00:00+03:00", 80], ["2026-12-01T10:01:00", 81], ["2026-12-01T10:02:00+03:00", "x"],
                    ["2026-12-01T10:03:00+03:00", 82.5]]}
    res = ingest_batch(conn, batch(series=[s]), "dev-test-1")
    assert (res["accepted"], res["rejected"]) == (2, 2)
    assert {e["index"] for e in res["errors"]} == {1, 2}


def test_workout_row_swim_pace():
    n = validate_record(rec(rtype="exercise_session", rid="w", start="2026-12-01T18:00:00+03:00",
                            end="2026-12-01T18:30:00+03:00",
                            values={"sport": "swimming_pool", "distance_m": 1500, "laps": [{"distance_m": 50}]}))
    w = workout_row(n)
    assert w["duration_s"] == 1800
    assert w["pace_s_per_100m"] == 120.0
    assert w["laps_json"] == '[{"distance_m":50}]'
