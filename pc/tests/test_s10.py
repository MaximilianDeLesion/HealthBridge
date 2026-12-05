"""S10a: server mode of the receiver, rate limits, pairing QR for the server, remote MCP with OAuth behind a proxy,
import-db (docs/PROTOCOL.md, «Сервер на VPS»)."""

import asyncio
import base64
import hashlib
import http.client
import io
import json
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlencode, urlsplit

import pytest

from conftest import batch, rec
from healthbridge import auth, cli, tls
from healthbridge.config import load_settings
from healthbridge.db import connect_rw
from healthbridge.ingest import ingest_batch
from healthbridge.ratelimit import Blocker, ServerLimits, Window
from healthbridge.receiver import forwarded_ip, make_server

PASSWORD = "correct horse battery"
REDIRECT = "http://localhost:33418/callback"


def write_config(home, **cfg):
    (home / "config.json").write_text(json.dumps(cfg), encoding="utf-8")
    return load_settings(home)


def http_req(port, method, path, body=None, headers=None, raw=None):
    c = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
    h = dict(headers or {})
    data = raw
    if body is not None:
        data = json.dumps(body).encode()
        h.setdefault("Content-Type", "application/json")
    c.request(method, path, body=data, headers=h)
    r = c.getresponse()
    payload = r.read()
    c.close()
    return r.status, dict(r.getheaders()), payload


def jreq(port, method, path, body=None, headers=None):
    status, hdrs, payload = http_req(port, method, path, body, headers)
    return status, hdrs, (json.loads(payload) if payload.startswith(b"{") else payload.decode("utf-8", "replace"))


@pytest.fixture
def server_settings(home):
    return write_config(home, mode="server", public_url="https://hb.example.test", name="VPS")


@pytest.fixture
def srv(server_settings):
    s = make_server(server_settings, None, 0)
    t = threading.Thread(target=s.serve_forever, daemon=True)
    t.start()
    yield s, s.server_address[1]
    s.shutdown()
    s.server_close()


# --- server mode ---------------------------------------------------------------------------------------------------
def test_server_mode_settings(home, server_settings):
    assert server_settings.server_mode and server_settings.mode == "server"
    assert server_settings.bind == "127.0.0.1"
    assert load_settings(home.parent).bind == "0.0.0.0"


def test_server_mode_refuses_non_loopback(server_settings):
    with pytest.raises(ValueError, match="loopback"):
        make_server(server_settings, "0.0.0.0", 0)


def test_hello_plain_http_mode_server(srv, server_settings):
    _, port = srv
    status, _, body = jreq(port, "GET", "/v1/hello", headers={"X-Forwarded-For": "203.0.113.7"})
    assert status == 200
    assert body["mode"] == "server" and body["paired"] is False and body["name"] == "VPS"
    assert not (server_settings.tls_dir / tls.CERT_FILE).exists()  # no self-signed certificate on the server


def test_pair_and_ingest_in_server_mode(srv, server_settings):
    s, port = srv
    with s.db_lock:
        key = auth.new_pair_key(s.db)
    status, _, body = jreq(port, "POST", "/v1/pair", {"pair_key": key, "device_id": "dev-srv", "device_name": "Fold"},
                           {"X-Forwarded-For": "198.51.100.1"})
    assert status == 200
    h = {"Authorization": f"Bearer {body['device_token']}"}
    status, _, res = jreq(port, "POST", "/v1/records", batch([rec()], device_id="dev-srv"), h)
    assert status == 200 and res["accepted"] == 1
    status, _, st = jreq(port, "GET", "/v1/status", headers=h)
    assert st["mode"] == "server" and st["mcp"]["installed"] is False  # no owner password yet


def test_forwarded_ip_only_from_loopback():
    assert forwarded_ip("127.0.0.1", "10.0.0.1, 203.0.113.7") == "203.0.113.7"
    assert forwarded_ip("::1", "203.0.113.8") == "203.0.113.8"
    assert forwarded_ip("192.168.1.5", "203.0.113.7") == "192.168.1.5"
    assert forwarded_ip("127.0.0.1", None) == "127.0.0.1"


def test_pc_mode_hello_has_mode_pc(server):
    from conftest import fake_phone

    _, port, fp = server
    status, body = fake_phone.Phone("127.0.0.1", port, fp).request("GET", "/v1/hello", auth=False)
    assert status == 200 and body["mode"] == "pc"


# --- 429 -------------------------------------------------------------------------------------------------------------
def test_pair_rate_limit_per_address(srv):
    _, port = srv
    bad = {"pair_key": "AAAAAAAA", "device_id": "d", "device_name": "x"}
    a = {"X-Forwarded-For": "203.0.113.10"}
    for _ in range(5):
        assert jreq(port, "POST", "/v1/pair", bad, a)[0] == 403
    status, hdrs, body = jreq(port, "POST", "/v1/pair", bad, a)
    assert status == 429 and body["error"] == "rate_limited" and int(hdrs["Retry-After"]) > 0
    assert jreq(port, "POST", "/v1/pair", bad, {"X-Forwarded-For": "203.0.113.11"})[0] == 403  # other address


def test_bad_token_block(srv):
    s, port = srv
    a = {"X-Forwarded-For": "203.0.113.20", "Authorization": "Bearer nope"}
    for _ in range(10):
        assert jreq(port, "GET", "/v1/status", headers=a)[0] == 401
    status, hdrs, body = jreq(port, "GET", "/v1/status", headers=a)
    assert status == 429 and body["error"] == "rate_limited" and int(hdrs["Retry-After"]) > 500
    assert jreq(port, "GET", "/v1/hello", headers=a)[0] == 429  # the whole address is blocked
    other = {"X-Forwarded-For": "203.0.113.21", "Authorization": "Bearer nope"}
    assert jreq(port, "GET", "/v1/status", headers=other)[0] == 401
    with s.db_lock:
        codes = [r["code"] for r in s.db.execute("SELECT code FROM sync_log WHERE step='auth'")]
    assert "rate_limited" in codes


def test_rate_limit_windows_expire():
    now = [1000.0]
    clock = lambda: now[0]  # noqa: E731
    lim = ServerLimits(clock)
    for _ in range(5):
        assert lim.pair_attempt("a") == 0
    assert lim.pair_attempt("a") > 0
    now[0] += 61
    assert lim.pair_attempt("a") == 0
    for i in range(14):  # 6 + 14 = 20 in the hour from all addresses
        assert lim.pair_attempt(f"ip{i % 3}{i}") == 0
    assert lim.pair_attempt("fresh") > 0
    b = Blocker(2, 60, 600, clock)
    assert not b.fail("x") and b.fail("x") and b.blocked("x") > 0
    now[0] += 601
    assert b.blocked("x") == 0
    w = Window(1, 10, clock)
    assert w.try_hit("k") == 0 and w.try_hit("k") > 0


# --- pairing QR for the server ---------------------------------------------------------------------------------------
def test_server_pair_uri_and_checks():
    assert cli.check_server_url("https://HB.Example.test/") == "https://hb.example.test"
    uri = cli.server_pair_uri("https://hb.example.test", "K7M2QX9P", "VPS сервер")
    q = {k: v[0] for k, v in parse_qs(urlsplit(uri).query).items()}
    assert uri.startswith("healthbridge://pair?u=https%3A%2F%2Fhb.example.test&")
    assert q == {"u": "https://hb.example.test", "k": "K7M2QX9P", "n": "VPS сервер", "m": "server"}
    for bad in ("http://hb.example.test", "https://203.0.113.5", "https://hb.example.test:8443",
                "https://hb.example.test/x", "https://localhost", None):
        with pytest.raises(ValueError):
            cli.check_server_url(bad)


def test_cli_pair_server_json(server_settings, capsys):
    assert cli.main(["pair", "--json"]) == 0
    out = json.loads(capsys.readouterr().out)
    assert out["mode"] == "server" and out["url"] == "https://hb.example.test"
    assert "&m=server" in out["uri"] and "fp=" not in out["uri"] and "h=" not in out["uri"]
    conn = connect_rw(server_settings.db_path)
    assert auth.pair(conn, out["pair_key"], "dev-q", "Fold") is not None
    conn.close()


def test_tray_refused_in_server_mode(server_settings):
    assert cli.main(["tray"]) == 2


# --- remote MCP over OAuth behind a proxy ----------------------------------------------------------------------------
class FakeProxy(ThreadingHTTPServer):
    """Stand-in for Caddy: plain HTTP, /v1/* → receiver, the rest → mcp-http; keeps Host, appends X-Forwarded-For."""

    daemon_threads = True

    def __init__(self):
        self.backends: dict[str, int] = {}
        self.client_ip = "203.0.113.50"
        super().__init__(("127.0.0.1", 0), ProxyHandler)


class ProxyHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def _forward(self):
        path = urlsplit(self.path).path
        port = self.server.backends["receiver" if path.startswith("/v1/") else "mcp"]
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None
        headers = {k: v for k, v in self.headers.items() if k.lower() not in ("connection", "content-length")}
        headers["X-Forwarded-For"] = self.server.client_ip
        headers["X-Forwarded-Proto"] = "https"
        up = http.client.HTTPConnection("127.0.0.1", port, timeout=60)
        up.request(self.command, self.path, body=body, headers=headers)
        r = up.getresponse()
        self.send_response(r.status)
        chunked = r.getheader("Content-Length") is None
        for k, v in r.getheaders():
            if k.lower() not in ("connection", "transfer-encoding", "keep-alive"):
                self.send_header(k, v)
        if chunked:
            self.send_header("Transfer-Encoding", "chunked")
        self.end_headers()
        while True:
            chunk = r.read1(65536) if chunked else r.read(65536)
            if not chunk:
                break
            self.wfile.write(f"{len(chunk):x}\r\n".encode() + chunk + b"\r\n" if chunked else chunk)
            self.wfile.flush()
        if chunked:
            self.wfile.write(b"0\r\n\r\n")
        up.close()

    do_GET = do_POST = do_DELETE = do_OPTIONS = _forward


def _free_socket():
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("127.0.0.1", 0))
    s.listen(64)
    return s


@pytest.fixture
def stack(home, monkeypatch):
    """Proxy + receiver (server mode) + mcp-http under uvicorn, all on 127.0.0.1."""
    import uvicorn

    from healthbridge import mcp_http

    proxy = FakeProxy()
    pport = proxy.server_address[1]
    public = f"http://127.0.0.1:{pport}"
    settings = write_config(home, mode="server", public_url=public, name="VPS")
    monkeypatch.setattr("sys.stdin", io.StringIO(PASSWORD + "\n"))
    assert cli.main(["set-owner-password", "--stdin"]) == 0

    receiver = make_server(settings, None, 0)
    threading.Thread(target=receiver.serve_forever, daemon=True).start()
    app, provider = mcp_http.build_app(settings)
    sock = _free_socket()
    config = uvicorn.Config(app, log_level="warning", proxy_headers=True, forwarded_allow_ips="127.0.0.1",
                            lifespan="on")
    userver = uvicorn.Server(config)
    ut = threading.Thread(target=userver.run, kwargs={"sockets": [sock]}, daemon=True)
    ut.start()
    deadline = time.time() + 20
    while not userver.started and time.time() < deadline:
        time.sleep(0.05)
    assert userver.started
    proxy.backends = {"receiver": receiver.server_address[1], "mcp": sock.getsockname()[1]}
    threading.Thread(target=proxy.serve_forever, daemon=True).start()
    yield {"port": pport, "public": public, "settings": settings, "receiver": receiver, "provider": provider,
           "proxy": proxy}
    proxy.shutdown()
    proxy.server_close()
    userver.should_exit = True
    ut.join(timeout=10)
    receiver.shutdown()
    receiver.server_close()
    provider.store.close()


def form(port, path, data, headers=None):
    h = {"Content-Type": "application/x-www-form-urlencoded", **(headers or {})}
    status, hdrs, payload = http_req(port, "POST", path, raw=urlencode(data).encode(), headers=h)
    return status, hdrs, payload


def pkce():
    verifier = base64.urlsafe_b64encode(b"v" * 40).decode().rstrip("=")
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
    return verifier, challenge


def mcp_post(port, token, payload):
    h = {"Accept": "application/json, text/event-stream", "Content-Type": "application/json",
         "MCP-Protocol-Version": "2025-11-25"}
    if token:
        h["Authorization"] = f"Bearer {token}"
    return http_req(port, "POST", "/mcp", payload, h)


def call_tool(url, token, name):
    import httpx2
    from mcp import Client
    from mcp.client.streamable_http import streamable_http_client

    async def go():
        async with httpx2.AsyncClient(headers={"Authorization": f"Bearer {token}"}, timeout=30) as hc:
            async with Client(streamable_http_client(url, http_client=hc)) as client:
                tools = await client.list_tools()
                res = await client.call_tool(name, {})
                assert not res.is_error, res
                return sorted(t.name for t in tools.tools), json.loads(res.content[0].text)

    return asyncio.run(go())


def login_flow(st, client_id, verifier_challenge, state="st-1"):
    port = st["port"]
    _, challenge = verifier_challenge
    q = urlencode({"response_type": "code", "client_id": client_id, "redirect_uri": REDIRECT,
                   "code_challenge": challenge, "code_challenge_method": "S256", "state": state})
    status, hdrs, _ = http_req(port, "GET", f"/authorize?{q}")
    assert status == 302, hdrs
    loc = urlsplit(hdrs["location"])
    assert f"{loc.scheme}://{loc.netloc}" == st["public"] and loc.path == "/login"
    req = parse_qs(loc.query)["req"][0]
    return req


def test_oauth_flow_to_sync_status_and_refresh(stack):
    st = stack
    port, public = st["port"], st["public"]

    # Unauthenticated /mcp → 401 pointing at the protected-resource metadata
    status, hdrs, _ = mcp_post(port, None, {"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
    assert status == 401 and "resource_metadata" in hdrs.get("www-authenticate", "")
    status, _, prm = jreq(port, "GET", "/.well-known/oauth-protected-resource/mcp")
    assert status == 200 and prm["resource"] == f"{public}/mcp"
    status, _, meta = jreq(port, "GET", "/.well-known/oauth-authorization-server")
    assert meta["registration_endpoint"] == f"{public}/register" and meta["code_challenge_methods_supported"] == ["S256"]

    # Dynamic registration: redirect allow-list
    reg = {"client_name": "Claude test", "grant_types": ["authorization_code", "refresh_token"],
           "response_types": ["code"], "token_endpoint_auth_method": "none"}
    status, _, body = jreq(port, "POST", "/register", {**reg, "redirect_uris": ["https://evil.example/cb"]})
    assert status == 400 and body["error"] == "invalid_redirect_uri"
    status, _, client = jreq(port, "POST", "/register", {**reg, "redirect_uris": [REDIRECT]})
    assert status == 201
    cid = client["client_id"]

    verifier, challenge = pkce()
    req = login_flow(st, cid, (verifier, challenge))
    status, hdrs, page = http_req(port, "GET", f"/login?req={req}")
    assert status == 200 and b"Claude test" in page and hdrs.get("x-frame-options") == "DENY"
    # Chrome applies form-action to the 302 after POST /login: the redirect origin must be allowed
    back = urlsplit(REDIRECT)
    assert f"form-action 'self' {back.scheme}://{back.netloc};" in hdrs.get("content-security-policy", "")
    status, hdrs, page = form(port, "/login", {"req": req, "password": "wrong password!"})
    assert status == 401 and "Неверный пароль".encode() in page
    assert f"form-action 'self' {back.scheme}://{back.netloc};" in hdrs.get("content-security-policy", "")
    status, hdrs, _ = form(port, "/login", {"req": req, "password": PASSWORD})
    assert status == 302
    loc = urlsplit(hdrs["location"])
    assert f"{loc.scheme}://{loc.netloc}{loc.path}" == REDIRECT
    q = {k: v[0] for k, v in parse_qs(loc.query).items()}
    assert q["state"] == "st-1"
    code = q["code"]
    assert form(port, "/login", {"req": req, "password": PASSWORD})[0] == 400  # the login request is single-use

    # Token: wrong PKCE verifier refused, right one works, the code is single-use
    tok = {"grant_type": "authorization_code", "code": code, "redirect_uri": REDIRECT, "client_id": cid}
    status, _, body = form(port, "/token", {**tok, "code_verifier": "x" * 50})
    assert status == 400 and json.loads(body)["error"] == "invalid_grant"
    status, _, body = form(port, "/token", {**tok, "code_verifier": verifier})
    assert status == 200, body
    t1 = json.loads(body)
    assert t1["token_type"].lower() == "bearer" and t1["expires_in"] == 3600 and t1["refresh_token"]
    assert form(port, "/token", {**tok, "code_verifier": verifier})[0] == 400

    # MCP over Streamable HTTP through the proxy: the same 8 tools, sync_status answers
    names, status_json = call_tool(f"{public}/mcp", t1["access_token"], "sync_status")
    assert names == sorted(["list_data_types", "get_records", "get_workouts", "get_workout", "get_series",
                            "get_daily_summary", "get_period_summary", "sync_status"])
    assert isinstance(status_json, dict)
    conn = connect_rw(st["settings"].db_path)
    rows = [r["message"] for r in conn.execute("SELECT message FROM sync_log WHERE step='mcp' AND code='mcp_call'")]
    conn.close()
    assert "tool=sync_status client=Claude test" in rows

    # Tokens are stored as hashes only
    raw = (st["settings"].oauth_db_path).read_bytes()
    assert t1["access_token"].encode() not in raw and t1["refresh_token"].encode() not in raw
    assert PASSWORD.encode() not in raw

    # Refresh rotates the pair: old access and old refresh stop working
    ref = {"grant_type": "refresh_token", "refresh_token": t1["refresh_token"], "client_id": cid}
    status, _, body = form(port, "/token", ref)
    assert status == 200, body
    t2 = json.loads(body)
    assert t2["access_token"] != t1["access_token"] and t2["refresh_token"] != t1["refresh_token"]
    assert form(port, "/token", ref)[0] == 400
    init = {"jsonrpc": "2.0", "id": 1, "method": "tools/list"}
    assert mcp_post(port, t1["access_token"], init)[0] == 401
    assert call_tool(f"{public}/mcp", t2["access_token"], "list_data_types")[1] is not None

    # /v1/status of the receiver (same proxy) shows the MCP call and that the owner password is set
    s = st["receiver"]
    with s.db_lock:
        key = auth.new_pair_key(s.db)
    status, _, body = jreq(port, "POST", "/v1/pair", {"pair_key": key, "device_id": "dev-p", "device_name": "Fold"})
    assert status == 200
    _, _, stj = jreq(port, "GET", "/v1/status", headers={"Authorization": f"Bearer {body['device_token']}"})
    assert stj["mcp"]["installed"] is True and stj["mcp"]["last_tool"] == "list_data_types"

    # mcp-tokens --revoke-all → 401
    assert cli.main(["mcp-tokens", "--revoke-all"]) == 0
    assert mcp_post(port, t2["access_token"], init)[0] == 401


def test_login_rate_limit_and_no_password(stack):
    st = stack
    port = st["port"]
    reg = {"client_name": "c", "redirect_uris": ["https://claude.ai/api/mcp/auth_callback"],
           "grant_types": ["authorization_code", "refresh_token"], "response_types": ["code"],
           "token_endpoint_auth_method": "none"}
    status, _, client = jreq(port, "POST", "/register", reg)
    assert status == 201
    _, challenge = pkce()
    q = urlencode({"response_type": "code", "client_id": client["client_id"],
                   "redirect_uri": "https://claude.ai/api/mcp/auth_callback", "code_challenge": challenge,
                   "code_challenge_method": "S256"})
    status, hdrs, _ = http_req(port, "GET", f"/authorize?{q}")
    req = parse_qs(urlsplit(hdrs["location"]).query)["req"][0]
    for _ in range(5):
        assert form(port, "/login", {"req": req, "password": "nope-nope-nope"})[0] == 401
    status, _, page = form(port, "/login", {"req": req, "password": PASSWORD})
    assert status == 429  # even the right password waits now (from this address)
    st["proxy"].client_ip = "203.0.113.99"
    assert form(port, "/login", {"req": req, "password": PASSWORD})[0] == 302


def test_redirect_allow_list():
    from healthbridge.oauth import redirect_allowed

    assert redirect_allowed("https://claude.ai/api/mcp/auth_callback")
    assert redirect_allowed("https://claude.com/api/mcp/auth_callback")
    assert redirect_allowed("http://localhost:5555/callback") and redirect_allowed("http://127.0.0.1:9/x")
    for bad in ("https://claude.ai/other", "http://claude.ai/api/mcp/auth_callback", "https://localhost/cb",
                "http://localhost.evil.example/cb", "http://user@localhost:1/cb"):
        assert not redirect_allowed(bad), bad


def test_password_hash_roundtrip():
    from healthbridge.oauth import hash_password, verify_password

    h = hash_password(PASSWORD)
    assert h.startswith("scrypt$") and PASSWORD not in h
    assert verify_password(PASSWORD, h) and not verify_password("other", h) and not verify_password(PASSWORD, None)


def test_mcp_http_requires_public_url(home):
    from healthbridge import mcp_http

    settings = write_config(home, mode="server")
    with pytest.raises(mcp_http.ConfigError):
        mcp_http.build_app(settings)
    with pytest.raises(mcp_http.ConfigError):
        mcp_http.check_public_url("http://hb.example.test")


# --- import-db -------------------------------------------------------------------------------------------------------
SWIM = {"sport": "swimming_pool", "distance_m": 1000, "duration_s": 1500,
        "laps": [{"distance_m": 25, "duration_s": 30}]}


def _pc_db(path):
    conn = connect_rw(path)
    b = batch([rec(), rec(rid="r2", start="2026-11-01T10:00:00+03:00", end="2026-11-01T11:00:00+03:00"),
               rec(rtype="exercise_session", rid="w1", values=SWIM)],
              [{"type": "heart_rate", "source": "health_connect", "ref": None, "unit": "bpm",
                "points": [["2026-12-01T10:00:00+03:00", 90], ["2026-12-01T10:01:00+03:00", 95]]}],
              batch_id="pc-b1", device_id="dev-pc")
    assert ingest_batch(conn, b, "dev-pc")["accepted"] == 5
    return conn


def test_import_db_idempotent(tmp_path, home, capsys):
    from healthbridge import import_db
    from healthbridge.db import connect_ro
    from healthbridge.queries import Queries

    pc = tmp_path / "pc_copy.db"
    _pc_db(pc).close()
    settings = load_settings(home)
    dry = import_db.run(settings, pc, dry_run=True)
    assert dry["records"]["steps"]["new"] == 2
    assert cli.main(["import-db", str(pc), "--json"]) == 0
    res = json.loads(capsys.readouterr().out)
    assert res["records"]["steps"] == {"new": 2, "updated": 0, "same": 0}
    assert res["series"]["heart_rate"] == {"new": 2, "same": 0} and res["workouts"] == 1

    ro = connect_ro(settings.db_path)
    q = Queries(ro, settings)
    w = q.get_workouts("2026-12-01", "2026-12-01", None, None)
    ro.close()
    assert json.dumps(w).count("swimming_pool") >= 1

    again = import_db.run(settings, pc)
    assert again["records"]["steps"] == {"new": 0, "updated": 0, "same": 2}
    assert again["series"]["heart_rate"] == {"new": 0, "same": 2} and again["workouts"] == 0

    # A record changed later on the PC is updated on the server
    time.sleep(0.01)
    conn = connect_rw(pc)
    ingest_batch(conn, batch([rec(values={"count": 777})], batch_id="pc-b2", device_id="dev-pc"), "dev-pc")
    conn.close()
    third = import_db.run(settings, pc)
    assert third["records"]["steps"] == {"new": 0, "updated": 1, "same": 1}
    dst = connect_rw(settings.db_path)
    v = json.loads(dst.execute("SELECT values_json FROM records WHERE rec_id='r1'").fetchone()[0])
    n_wk = dst.execute("SELECT COUNT(*) FROM workouts").fetchone()[0]
    msgs = [r[0] for r in dst.execute("SELECT code FROM sync_log WHERE step='import'")]
    dst.close()
    assert v["count"] == 777 and n_wk == 1 and msgs.count("import_db_ok") == 3


def test_import_db_refuses_bad_source(tmp_path, home):
    from healthbridge import import_db

    settings = load_settings(home)
    with pytest.raises(import_db.ImportDbError):
        import_db.run(settings, tmp_path / "missing.db")
    junk = tmp_path / "junk.db"
    junk.write_bytes(b"not a database at all" * 100)
    with pytest.raises(import_db.ImportDbError):
        import_db.run(settings, junk)
    connect_rw(settings.db_path).close()
    with pytest.raises(import_db.ImportDbError, match="база сервера"):
        import_db.run(settings, settings.db_path)
