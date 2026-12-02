"""Deletions and reconciliation (PROTOCOL.md, «Удаления и сверка»): soft delete, hidden in MCP, purge-deleted."""

import pytest

from conftest import batch, fake_phone, rec
from healthbridge import cli
from healthbridge.db import connect_ro, connect_rw
from healthbridge.ingest import ingest_batch, purge_deleted
from healthbridge.queries import Queries


def _sdk(conn, days=3):
    rb, sb = fake_phone.demo_data("dev-del", days=days, profile="sdk")
    ingest_batch(conn, rb, "dev-del")
    ingest_batch(conn, sb, "dev-del")
    return rb


def _swims(rb):
    return sorted((r for r in rb["records"] if r["values"].get("sport") == "pool_swimming"), key=lambda r: r["start"])


def _del(conn, items, bid="del-1", present=()):
    b = batch(batch_id=bid)
    b["deleted"] = list(items)
    b["present"] = list(present)
    return ingest_batch(conn, b, "dev-test-1")


def test_deleted_workout_hidden_everywhere(conn, settings):
    rb = _sdk(conn)
    swim = _swims(rb)[-1]
    q = Queries(conn, settings)
    pk = next(w["id"] for w in q.get_workouts()["workouts"] if w["start"] == swim["start"])
    res = _del(conn, [{"source": "samsung_sdk", "type": "exercise_session", "id": swim["id"]}])
    assert (res["deleted"], res["deleted_unknown"], res["errors"]) == (1, 0, [])
    assert (res["deleted_by_key"], res["deleted_by_present"], res["present"], res["present_refused"]) == (1, 0, 0, 0)
    q = Queries(conn, settings)
    assert all(w["start"] != swim["start"] for w in q.get_workouts()["workouts"])
    assert q.get_records("exercise_session")["count"] == 2
    assert {t["type"]: t["count"] for t in q.list_data_types()["types"]}["exercise_session"] == 2
    with pytest.raises(Exception, match="not found"):
        q.get_workout(pk)
    with pytest.raises(Exception, match="not found"):
        q.get_workout(swim["id"])
    # its heart-rate log (ref = workout id) is hidden too; other workouts keep theirs
    n_ex = conn.execute("SELECT COUNT(*) FROM series WHERE type='exercise_heart_rate' AND deleted_ms IS NULL"
                        " AND ref = ?", (swim["id"],)).fetchone()[0]
    assert n_ex == 0
    day = swim["start"][:10]
    assert q.get_daily_summary(day).get("workouts") is None
    assert q.sync_status()["deleted_records_hidden"] == 1
    # repeat: idempotent, nothing new
    again = _del(conn, [{"source": "samsung_sdk", "type": "exercise_session", "id": swim["id"]}], bid="del-2")
    assert (again["deleted"], again["deleted_unknown"]) == (0, 1)


def test_delete_covers_other_sessions_of_the_point(conn, settings):
    w = dict(start="2026-12-01T18:00:00+03:00", end="2026-12-01T18:30:00+03:00", source="samsung_sdk",
             rtype="exercise_session", values={"sport": "running"})
    ingest_batch(conn, batch([rec(rid="p1", **w), rec(rid="p1#2", **w), rec(rid="p10", **w)]), "d")
    res = _del(conn, [{"source": "samsung_sdk", "type": "exercise_session", "id": "p1"}])
    assert res["deleted"] == 2
    assert [r["rec_id"] for r in conn.execute("SELECT rec_id FROM records WHERE deleted_ms IS NULL")] == ["p10"]


def test_record_sent_again_is_restored(conn, settings):
    rb = _sdk(conn)
    swim = _swims(rb)[-1]
    _del(conn, [{"source": "samsung_sdk", "type": "exercise_session", "id": swim["id"]}])
    again = dict(rb, batch_id="again")
    res = ingest_batch(conn, again, "dev-del")
    assert res["accepted"] == 1  # only the restored one counts as changed
    _, sb = fake_phone.demo_data("dev-del", days=3, profile="sdk")
    ingest_batch(conn, dict(sb, batch_id="again-s"), "dev-del")
    full = Queries(conn, settings).get_workout(swim["id"])
    assert len(full["laps"]) == 40 and full["heart_rate_series"]["points"] > 100


def test_reconcile_window(conn, settings):
    rb = _sdk(conn, days=5)
    ws = sorted((r for r in rb["records"] if r["type"] == "exercise_session"), key=lambda r: r["start"])
    assert len(ws) == 5
    hc = rec(rtype="exercise_session", rid="hc-1", start=ws[1]["start"], end=ws[1]["end"], values={"sport": "yoga"})
    ingest_batch(conn, batch([hc], batch_id="hc"), "d")
    # window covers workouts 1..4; the phone still has 1 and 3 -> 2 and 4 are deleted; 0 is outside the window
    present = [{"source": "samsung_sdk", "type": "exercise_session", "from": ws[1]["start"], "to": "2099-01-01T00:00:00+00:00",
                "ids": [ws[1]["id"], ws[3]["id"]]}]
    res = _del(conn, [], present=present)
    assert res["deleted"] == 2 and res["errors"] == []
    assert (res["deleted_by_present"], res["present"], res["present_refused"]) == (2, 1, 0)
    live = {r[0] for r in conn.execute("SELECT rec_id FROM records WHERE type='exercise_session' AND deleted_ms IS NULL")}
    assert live == {ws[0]["id"], ws[1]["id"], ws[3]["id"], "hc-1"}  # other source untouched


def test_reconcile_empty_ids_guard(conn):
    rb = _sdk(conn, days=6)
    first = min(r["start"] for r in rb["records"] if r["type"] == "exercise_session")
    p = {"source": "samsung_sdk", "type": "exercise_session", "from": first, "to": "2099-01-01T00:00:00+00:00", "ids": []}
    res = _del(conn, [], present=[p])
    assert res["deleted"] == 0 and res["errors"][0]["code"] == "reconcile_refused"
    assert (res["present"], res["present_refused"]) == (0, 1)
    # a small window with fewer records may legitimately become empty
    p2 = dict(p, type="body_composition", **{"from": "2000-01-01T00:00:00+00:00"})
    ingest_batch(conn, batch([rec(rtype="body_composition", rid="b-x", source="samsung_sdk", end=None,
                                  values={"weight_kg": 80})], batch_id="bx"), "d")
    conn.execute("UPDATE records SET deleted_ms = 1 WHERE type='body_composition' AND rec_id != 'b-x'")
    res = _del(conn, [], bid="del-small", present=[p2])
    assert res["deleted"] == 1 and res["errors"] == []


def test_bad_items_and_limits(conn, phone):
    res = _del(conn, [{"source": "nope", "type": "x", "id": "1"}, "bad"],
               present=[{"source": "samsung_sdk", "type": "steps", "from": "x", "to": "y", "ids": []}])
    assert len(res["errors"]) == 3 and res["deleted"] == 0
    b = batch(batch_id="big")
    b["deleted"] = [{"source": "samsung_sdk", "type": "x", "id": str(i)} for i in range(5001)]
    status, body = phone.request("POST", "/v1/records", b)
    assert status == 413 and body["error"] == "batch_too_large"


def test_purge_deleted(conn, settings, monkeypatch, capsys):
    rb = _sdk(conn)
    swim = _swims(rb)[-1]
    _del(conn, [{"source": "samsung_sdk", "type": "exercise_session", "id": swim["id"]}])
    assert cli.main(["purge-deleted", "--dry-run"]) == 0
    out = capsys.readouterr().out
    assert "exercise_session: 1" in out and "ничего не удалено" in out
    assert conn.execute("SELECT COUNT(*) FROM records WHERE deleted_ms IS NOT NULL").fetchone()[0] == 1
    monkeypatch.setattr("builtins.input", lambda _: "n")
    assert cli.main(["purge-deleted"]) == 1
    assert cli.main(["purge-deleted", "--yes"]) == 0
    assert conn.execute("SELECT COUNT(*) FROM records WHERE deleted_ms IS NOT NULL").fetchone()[0] == 0
    assert conn.execute("SELECT COUNT(*) FROM series WHERE deleted_ms IS NOT NULL").fetchone()[0] == 0
    assert conn.execute("SELECT COUNT(*) FROM workouts").fetchone()[0] == 2  # cascade
    assert purge_deleted(conn, 2**62)["points"] == 0
    assert cli.main(["purge-deleted"]) == 0 and "очищать нечего" in capsys.readouterr().out


def test_v1_store_migrates_and_reads(settings):
    c = connect_rw(settings.db_path)
    c.execute("DROP INDEX IF EXISTS series_ref")
    c.execute("ALTER TABLE records DROP COLUMN deleted_ms")
    c.execute("ALTER TABLE series DROP COLUMN deleted_ms")
    ingest_ok = c.execute("SELECT COUNT(*) FROM records").fetchone()[0] == 0
    c.close()
    ro = connect_ro(settings.db_path)
    assert ingest_ok and Queries(ro, settings).list_data_types()["types"] == []  # no column -> nothing deleted
    ro.close()
    c = connect_rw(settings.db_path)  # migration adds the columns again
    assert any(r[1] == "deleted_ms" for r in c.execute("PRAGMA table_info(records)"))
    c.close()


def test_fake_phone_deletions_end_to_end(server, conn, settings, tmp_path):
    from healthbridge import auth
    from healthbridge.cli import pair_uri

    _, port, fp = server
    uri = pair_uri("127.0.0.1", port, fp, auth.new_pair_key(conn), "TEST-PC")
    s = fake_phone.run(fake_phone.parse_pair_uri(uri), tmp_path / "p.json", repeat=1, days=3, out=lambda *_: None,
                       profile="sdk", delete_last=True, reconcile=True)
    assert s["deletions"]["deleted"] == 2 and s["deletions"]["errors"] == []
    ro = connect_ro(settings.db_path)
    assert Queries(ro, settings).get_workouts()["count"] == 1
    ro.close()


def test_deletion_counts_in_receiver_log(phone, conn):
    """The receiver log (/v1/log) shows whether deletions arrived: items sent, records hidden, refused."""
    w = rec(rtype="exercise_session", rid="w-log", source="samsung_sdk", values={"sport": "running"})
    phone.send(batch([w], batch_id="log-1"))
    b = batch(batch_id="log-2")
    b["deleted"] = [{"source": "samsung_sdk", "type": "exercise_session", "id": "w-log"},
                    {"source": "samsung_sdk", "type": "exercise_session", "id": "nope"}]
    res = phone.send(b)
    assert (res["deleted"], res["deleted_unknown"]) == (1, 1)
    msg = next(e["message"] for e in phone.log()["entries"] if e.get("batch_id") == "log-2")
    assert "deleted_items=2 deleted=1 (by_key=1 by_present=0) deleted_unknown=1" in msg
    plain = next(e["message"] for e in phone.log()["entries"] if e.get("batch_id") == "log-1")
    assert "deleted" not in plain  # batches without deletions keep the short line
