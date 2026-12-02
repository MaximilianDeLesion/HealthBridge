import gzip
import ipaddress
import json

import pytest

from conftest import batch, fake_phone, rec
from healthbridge import auth, netutil
from healthbridge.timeutil import now_ms


def test_hello_unpaired(server):
    _, port, fp = server
    p = fake_phone.Phone("127.0.0.1", port, fp)
    h = p.hello()
    assert h["proto"] == 1 and h["server"] == "healthbridge" and h["paired"] is False
    from healthbridge import __version__

    assert h["version"] == __version__ and h["name"]
    assert set(h["features"]) >= {"deleted", "present"}  # PROTOCOL.md, GET /v1/hello


def test_pin_mismatch_refused(server):
    _, port, _ = server
    with pytest.raises(fake_phone.PinError):
        fake_phone.Phone("127.0.0.1", port, "0" * 64).hello()


def test_pair_flow_and_key_single_use(server, conn):
    _, port, fp = server
    key = auth.new_pair_key(conn)
    p = fake_phone.Phone("127.0.0.1", port, fp)
    token = p.pair(key, "dev-a", "Phone A")
    assert len(token) >= 43
    assert p.hello()["paired"] is True
    status, body = fake_phone.Phone("127.0.0.1", port, fp).request(
        "POST", "/v1/pair", {"pair_key": key, "device_id": "dev-b"}, auth=False)
    assert (status, body["error"]) == (403, "pair_key_invalid")


def test_pair_key_wrong_and_expired(server, conn):
    _, port, fp = server
    p = fake_phone.Phone("127.0.0.1", port, fp)
    status, body = p.request("POST", "/v1/pair", {"pair_key": "AAAAAAAA", "device_id": "d"}, auth=False)
    assert (status, body["error"]) == (403, "pair_key_invalid")
    key = auth.new_pair_key(conn, ttl_ms=-1)
    status, body = p.request("POST", "/v1/pair", {"pair_key": key, "device_id": "d"}, auth=False)
    assert status == 403


def test_pair_key_alphabet(conn):
    for _ in range(50):
        k = auth.new_pair_key(conn)
        assert len(k) == 8 and not set(k) & set("0O1I") and k.isupper()


def test_records_require_token(server):
    _, port, fp = server
    p = fake_phone.Phone("127.0.0.1", port, fp, token="nope")
    for method, path in (("POST", "/v1/records"), ("GET", "/v1/status"), ("GET", "/v1/log")):
        status, body = p.request(method, path, batch([rec()]) if method == "POST" else None)
        assert (status, body["error"]) == (401, "unauthorized")


def test_records_ok_and_repeat(phone):
    b = batch([rec(rid="a"), rec(rid="b")], device_id=phone.device_id)
    r1 = phone.send(b)
    r2 = phone.send(b)
    assert r1 == r2
    assert (r1["accepted"], r1["duplicates"], r1["rejected"]) == (2, 0, 0)


def test_device_id_mismatch_is_401(phone):
    status, body = phone.request("POST", "/v1/records", batch([rec()], device_id="someone-else"))
    assert (status, body["error"]) == (401, "unauthorized")


def test_revoked_device_is_401(phone, conn):
    auth.revoke(conn, phone.device_id)
    status, body = phone.request("GET", "/v1/status")
    assert status == 401


def test_gzip_body(phone):
    b = batch([rec(rid=str(i), values={"count": i, "pad": "x" * 300}) for i in range(300)], device_id=phone.device_id)
    data = json.dumps(b).encode()
    assert len(data) > 64 * 1024
    status, body = phone.request("POST", "/v1/records", raw=gzip.compress(data),
                                 headers={"Content-Type": "application/json", "Content-Encoding": "gzip"})
    assert status == 200 and body["accepted"] == 300


def test_unsupported_encoding_and_not_json(phone):
    status, body = phone.request("POST", "/v1/records", raw=b"{}", headers={"Content-Encoding": "br",
                                                                           "Content-Type": "application/json"})
    assert (status, body["error"]) == (415, "unsupported_encoding")
    status, body = phone.request("POST", "/v1/records", raw=b"not json", headers={"Content-Type": "application/json"})
    assert status == 415
    status, body = phone.request("POST", "/v1/records", raw=b"a=b", headers={"Content-Type": "text/plain"})
    assert status == 415


def test_schema_and_too_large(phone, settings):
    status, body = phone.request("POST", "/v1/records", {"device_id": phone.device_id, "records": "x"})
    assert (status, body["error"]) == (422, "schema")
    big = batch([rec(rid=str(i)) for i in range(501)], device_id=phone.device_id)
    status, body = phone.request("POST", "/v1/records", big)
    assert (status, body["error"]) == (413, "batch_too_large")


def test_body_limit(phone, server):
    srv, _, _ = server
    srv.settings.data["max_body_bytes"] = 1000
    status, body = phone.request("POST", "/v1/records",
                                 batch([rec(rid=str(i)) for i in range(50)], device_id=phone.device_id))
    assert (status, body["error"]) == (413, "batch_too_large")


def test_gzip_bomb_limited(phone, server):
    srv, _, _ = server
    srv.settings.data["max_decoded_bytes"] = 10_000
    payload = gzip.compress(b"[" + b" " * 200_000 + b"]")
    status, body = phone.request("POST", "/v1/records", raw=payload,
                                 headers={"Content-Type": "application/json", "Content-Encoding": "gzip"})
    assert status == 413


def test_proto_mismatch_and_404(phone):
    status, body = phone.request("GET", "/v2/hello")
    assert (status, body["error"]) == (409, "proto_mismatch")
    status, body = phone.request("GET", "/v1/nothing")
    assert status == 404


def test_status_and_log(phone):
    phone.send(batch([rec(rid="a"), rec(rtype="weight", rid="w", end=None, values={"weight_kg": 80})],
                     series=[{"type": "heart_rate", "source": "health_connect", "unit": "bpm",
                              "points": [["2026-12-01T10:00:00+03:00", 70]]}], device_id=phone.device_id))
    st = phone.status()
    assert st["receiver"] == "ok"
    assert st["counts"] == {"steps": 1, "weight": 1, "heart_rate": 1}
    assert st["db_records"] == 2
    assert st["last_receive_at"]
    entries = phone.log()["entries"]
    codes = [e["code"] for e in entries]
    assert "paired" in codes and "batch_ok" in codes
    last_id = entries[-1]["id"]
    assert all(e["id"] > last_id for e in phone.log(str(last_id))["entries"])
    # the log carries counts and types, not health values
    msg = next(e["message"] for e in entries if e["code"] == "batch_ok")
    assert msg.startswith("accepted=3 duplicates=0 rejected=0") and "80" not in msg


def test_log_since_iso(phone):
    status, body = phone.request("GET", "/v1/log?since=2000-01-01T00:00:00%2B00:00")
    assert status == 200 and body["entries"]
    status, body = phone.request("GET", "/v1/log?since=garbage")
    assert status == 422


def test_forbidden_network(server, phone):
    srv, _, _ = server
    srv._networks = [ipaddress.ip_network("192.168.77.0/24")]
    status, body = phone.request("GET", "/v1/hello")
    assert (status, body["error"]) == (403, "forbidden_network")


def test_client_allowed_rules():
    nets = [ipaddress.ip_network("127.0.0.0/8"), ipaddress.ip_network("192.168.1.0/24")]
    assert netutil.client_allowed("192.168.1.50", nets)
    assert netutil.client_allowed("127.0.0.1", nets)
    assert netutil.client_allowed("::ffff:192.168.1.50", nets)
    assert not netutil.client_allowed("192.168.2.50", nets)  # private, but not our subnet
    assert not netutil.client_allowed("8.8.8.8", [ipaddress.ip_network("0.0.0.0/0")])  # public never
    assert not netutil.client_allowed("garbage", nets)


def test_internal_error_is_500(phone, monkeypatch):
    import healthbridge.receiver as receiver

    def boom(*a, **k):
        raise RuntimeError("x")

    monkeypatch.setattr(receiver, "ingest_batch", boom)
    status, body = phone.request("POST", "/v1/records", batch([rec()], device_id=phone.device_id))
    assert (status, body["error"]) == (500, "internal")


def test_mcp_last_call_in_status(phone, settings):
    settings.mcp_state_path.write_text(json.dumps({"last_call_at": "2026-12-02T10:00:00+03:00"}), encoding="utf-8")
    assert phone.status()["last_mcp_call_at"] == "2026-12-02T10:00:00+03:00"
    assert now_ms() > 0
