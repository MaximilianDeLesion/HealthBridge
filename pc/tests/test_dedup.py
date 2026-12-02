from conftest import batch, rec
from healthbridge.ingest import ingest_batch


def count(conn, table):
    return conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]


def test_same_records_new_batch_are_duplicates(conn):
    recs = [rec(rid=f"r{i}") for i in range(5)]
    first = ingest_batch(conn, batch(recs, batch_id="b1"), "d")
    second = ingest_batch(conn, batch(recs, batch_id="b2"), "d")
    assert (first["accepted"], first["duplicates"]) == (5, 0)
    assert (second["accepted"], second["duplicates"]) == (0, 5)
    assert count(conn, "records") == 5


def test_repeated_batch_id_returns_same_result(conn):
    recs = [rec(rid="a"), rec(rid="b")]
    first = ingest_batch(conn, batch(recs, batch_id="same"), "d")
    again = ingest_batch(conn, batch(recs, batch_id="same"), "d")
    assert again == first
    assert count(conn, "records") == 2
    codes = [r[0] for r in conn.execute("SELECT code FROM sync_log ORDER BY id")]
    assert codes[-1] == "batch_repeat"


def test_changed_content_updates_in_place(conn):
    ingest_batch(conn, batch([rec(rid="a", values={"count": 100})], batch_id="b1"), "d")
    res = ingest_batch(conn, batch([rec(rid="a", values={"count": 150})], batch_id="b2"), "d")
    assert (res["accepted"], res["duplicates"]) == (1, 0)
    assert count(conn, "records") == 1
    assert conn.execute("SELECT values_json FROM records").fetchone()[0] == '{"count":150}'


def test_same_id_different_type_or_source_is_different_record(conn):
    res = ingest_batch(conn, batch([rec(rid="x"), rec(rid="x", rtype="distance"),
                                    rec(rid="x", source="samsung_sdk")]), "d")
    assert res["accepted"] == 3
    assert count(conn, "records") == 3


def test_series_point_same_instant_other_offset_is_duplicate(conn):
    s1 = {"type": "heart_rate", "source": "health_connect", "unit": "bpm",
          "points": [["2026-12-01T10:00:00+03:00", 80], ["2026-12-01T10:01:00+03:00", 81]]}
    s2 = {"type": "heart_rate", "source": "health_connect", "unit": "bpm",
          "points": [["2026-12-01T07:00:00Z", 80], ["2026-12-01T10:02:00+03:00", 82]]}
    ingest_batch(conn, batch(series=[s1], batch_id="s1"), "d")
    res = ingest_batch(conn, batch(series=[s2], batch_id="s2"), "d")
    assert (res["accepted"], res["duplicates"]) == (1, 1)
    assert count(conn, "series") == 3


def test_series_ref_separates_points(conn):
    pts = [["2026-12-01T10:00:00+03:00", 80]]
    res = ingest_batch(conn, batch(series=[
        {"type": "heart_rate", "source": "health_connect", "ref": None, "points": pts},
        {"type": "heart_rate", "source": "health_connect", "ref": "workout-1", "points": pts},
    ]), "d")
    assert res["accepted"] == 2


def test_duplicates_within_one_batch(conn):
    res = ingest_batch(conn, batch([rec(rid="a"), rec(rid="a")]), "d")
    assert (res["accepted"], res["duplicates"]) == (1, 1)


def test_workout_table_follows_record(conn):
    w = rec(rtype="exercise_session", rid="w1", start="2026-12-01T18:00:00+03:00", end="2026-12-01T18:45:00+03:00",
            values={"sport": "running", "distance_m": 5000, "avg_hr_bpm": 140})
    ingest_batch(conn, batch([w], batch_id="b1"), "d")
    w2 = dict(w, values={"sport": "running", "distance_m": 5100, "avg_hr_bpm": 141,
                         "segments": [{"distance_m": 1000}]})
    ingest_batch(conn, batch([w2], batch_id="b2"), "d")
    rows = conn.execute("SELECT sport, distance_m, avg_hr_bpm, duration_s, segments_json FROM workouts").fetchall()
    assert len(rows) == 1
    assert tuple(rows[0]) == ("running", 5100.0, 141.0, 2700.0, '[{"distance_m":1000}]')
