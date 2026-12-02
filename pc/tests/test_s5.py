"""S5: dry run, receiver status for the phone's debug screen, the queue across a switched-off PC."""

import logging
import socket
import threading

from conftest import batch, fake_phone, rec
from healthbridge import __version__, tls
from healthbridge.receiver import make_server, status_payload


def _records(n, prefix="q"):
    return [rec(rid=f"{prefix}{i}", start=f"2026-12-01T{10 + i % 10:02d}:00:00+03:00",
                end=f"2026-12-01T{10 + i % 10:02d}:30:00+03:00") for i in range(n)]


def _series(n):
    return [{"type": "heart_rate", "source": "samsung_sdk", "unit": "bpm",
             "points": [[f"2026-12-01T10:{i // 60:02d}:{i % 60:02d}+03:00", 60 + i % 30] for i in range(n)]}]


def _count(conn, table):
    return conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]


def test_hello_lists_dry_run(phone):
    assert "dry_run" in phone.hello()["features"]


def test_dry_run_stores_nothing(phone, conn):
    b = batch(_records(5), _series(30), batch_id="dry-1")
    res = phone.dry_run(b)
    assert res["dry_run"] is True
    assert res["accepted"] == 35 and res["duplicates"] == 0 and res["rejected"] == 0
    assert res["by_type"]["steps"]["accepted"] == 5
    assert _count(conn, "records") == 0 and _count(conn, "series") == 0
    assert conn.execute("SELECT COUNT(*) FROM batches WHERE batch_id='dry-1'").fetchone()[0] == 0
    row = conn.execute("SELECT step, code FROM sync_log ORDER BY id DESC LIMIT 1").fetchone()
    assert (row["step"], row["code"]) == ("dry_run", "dry_run_ok")

    # the real batch with the same id is applied as new: the dry run did not "use up" the batch_id
    real = phone.send(b)
    assert real["accepted"] == 35 and "dry_run" not in real
    assert _count(conn, "records") == 5

    # now a dry run sees duplicates; with the stored batch_id it returns the stored result
    again = phone.dry_run(batch(_records(5), _series(30), batch_id="dry-2"))
    assert again["accepted"] == 0 and again["duplicates"] == 35
    stored = phone.dry_run(b)
    assert stored["dry_run"] is True and stored["accepted"] == 35
    assert _count(conn, "records") == 5 and _count(conn, "batches") == 1


def test_dry_run_reports_schema_errors(phone, conn):
    bad = rec(rid="bad", start="2026-12-01T12:00:00+03:00", end="2026-12-01T11:00:00+03:00")
    res = phone.dry_run(batch([bad, rec(rid="ok")], batch_id="dry-bad"))
    assert res["rejected"] == 1 and res["accepted"] == 1
    assert res["errors"][0]["index"] == 0
    assert _count(conn, "records") == 0
    lvl = conn.execute("SELECT level FROM sync_log WHERE code='dry_run_ok'").fetchone()[0]
    assert lvl == "warn"


def test_dry_run_needs_token(server):
    _, port, fp = server
    p = fake_phone.Phone("127.0.0.1", port, fp)
    status, body = p.request("POST", "/v1/dry-run", batch([rec()]))
    assert status == 401 and body["error"] == "unauthorized"


def test_status_for_debug_screen(phone, conn):
    st = phone.status()
    assert st["version"] == __version__ and st["proto"] == 1
    assert st["db"]["ok"] is True and st["db"]["size_bytes"] > 0
    assert set(st["mcp"]) == {"installed", "last_call_at", "last_tool"}
    assert st["last_batch"] is None

    phone.send(batch(_records(3), batch_id="st-1"))
    st = phone.status()
    lb = st["last_batch"]
    assert lb["batch_id"] == "st-1" and lb["accepted"] == 3 and lb["duplicates"] == 0 and lb["at"]
    assert st["db_records"] == 3

    # a rejected request becomes a "problem" of the last 24 h
    before = st["problems_24h"]
    bad = fake_phone.Phone(phone.host, phone.port, phone.fp, "wrong-token")
    assert bad.request("GET", "/v1/status")[0] == 401
    st = phone.status()
    assert st["problems_24h"] == before + 1
    assert st["last_problem"]["code"] == "unauthorized" and st["last_problem"]["level"] == "warn"


def test_status_survives_broken_db(settings, conn):
    conn.close()
    st = status_payload(conn, settings, "dev")
    assert st["db"]["ok"] is False and st["db"]["error"]
    assert st["receiver"] == "ok" and st["counts"] == {}


def test_journal_lines_go_to_receiver_log(phone, caplog):
    with caplog.at_level(logging.INFO, logger="healthbridge.journal"):
        phone.send(batch([rec(rid="j1")], batch_id="log-1"))
        fake_phone.Phone(phone.host, phone.port, phone.fp, "nope").request("GET", "/v1/status")
    text = "\n".join(r.getMessage() for r in caplog.records if r.name == "healthbridge.journal")
    assert "receive batch_ok batch=log-1" in text
    assert "auth unauthorized" in text and "сопрягите заново" in text


def _free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def test_queue_survives_switched_off_pc(settings, conn, tmp_path):
    """PROTOCOL.md «Очередь и повторы»: PC off → batches wait in the outbox; PC on → they arrive in order, once."""
    from healthbridge import auth

    port = _free_port()
    srv = make_server(settings, "127.0.0.1", port)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    fp = tls.fingerprint((settings.tls_dir / tls.CERT_FILE).read_bytes())
    p = fake_phone.Phone("127.0.0.1", port, fp, timeout=5)
    p.pair(auth.new_pair_key(conn), "dev-test-1")
    srv.shutdown()
    srv.server_close()  # the PC is "switched off": the port refuses connections

    box = fake_phone.Outbox(tmp_path / "outbox")
    box.put(batch(_records(8), batch_id="q-1"))
    box.put(batch(series=_series(120), batch_id="q-2"))
    box.put(batch(_records(8, prefix="r"), batch_id="q-3"))
    waits = []
    for _ in range(3):  # hours and days of attempts: nothing is lost, nothing is sent
        res = box.drain(p, attempts=3, pause_s=2.0, sleep=waits.append)
        assert res["stopped"].startswith("network") and res["left"] == 3 and res["sent"] == []
    assert waits[:2] == [2.0, 4.0]  # growing pause between tries of one batch

    srv = make_server(settings, "127.0.0.1", port)  # the PC is on again
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    try:
        res = box.drain(p, sleep=lambda s: None)
        assert res["stopped"] is None and res["left"] == 0
        assert [r["batch_id"] for r in res["sent"]] == ["q-1", "q-2", "q-3"]
        assert [r["accepted"] for r in res["sent"]] == [8, 120, 8]

        # the answer to q-3 was lost on the way: the phone sends it again — same result, nothing doubled
        box.put(batch(_records(8, prefix="r"), batch_id="q-3"))
        again = box.drain(p, sleep=lambda s: None)
        assert again["sent"][0] == res["sent"][2]
        assert _count(conn, "records") == 16 and _count(conn, "series") == 120
        assert _count(conn, "batches") == 3
    finally:
        srv.shutdown()
        srv.server_close()


def test_queue_drops_only_hopeless_batches(phone, conn, tmp_path):
    box = fake_phone.Outbox(tmp_path / "outbox")
    box.put({"batch_id": "x-1", "device_id": "dev-test-1", "records": "oops"})  # records not an array → 422 schema
    box.put(batch([rec(rid="after")], batch_id="x-2"))
    res = box.drain(phone, sleep=lambda s: None)
    assert [d["status"] for d in res["dropped"]] == [422]
    assert [r["batch_id"] for r in res["sent"]] == ["x-2"] and res["left"] == 0
