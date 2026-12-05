"""HTTPS receiver: /v1/hello, /v1/pair, /v1/records, /v1/dry-run, /v1/status, /v1/log (docs/PROTOCOL.md)."""

from __future__ import annotations

import json
import logging
import os
import re
import ssl
import sys
import threading
import time
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from logging.handlers import RotatingFileHandler
from urllib.parse import parse_qs, urlsplit

from healthbridge import PROTO, __version__, auth, netutil, tls
from healthbridge.config import Settings, ensure_home
from healthbridge.db import connect_rw, log
from healthbridge.ingest import BatchError, ingest_batch
from healthbridge.timeutil import TimeError, ms_to_iso, now_iso, parse_iso, to_ms

logger = logging.getLogger("healthbridge.receiver")
VERSION_RE = re.compile(r"^/v(\d+)(/|$)")
LOG_LIMIT = 500
DRAIN_LIMIT = 256 * 1024 * 1024  # beyond this the connection is just closed


class HttpError(Exception):
    def __init__(self, status: int, code: str, message: str, retry_after: int | None = None):
        super().__init__(message)
        self.status, self.code, self.message, self.retry_after = status, code, message, retry_after


LOOPBACK = ("127.0.0.1", "::1", "::ffff:127.0.0.1")


def forwarded_ip(peer: str, xff: str | None) -> str:
    """Client address: the rightmost X-Forwarded-For entry (set by our proxy), only for loopback peers."""
    if peer in LOOPBACK and xff:
        last = xff.split(",")[-1].strip()
        if last:
            return last[:64]
    return peer


def read_mcp_state(settings: Settings) -> dict:
    try:
        return json.loads(settings.mcp_state_path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


# Optional v1 capabilities (PROTOCOL.md, GET /v1/hello): the phone sends deleted/present only when listed,
# and calls POST /v1/dry-run only when "dry_run" is listed.
FEATURES = ("deleted", "present", "dry_run", "watch_battery")
PROBLEM_WINDOW_MS = 24 * 3600 * 1000


def mcp_installed() -> bool | None:
    """The healthbridge server is in a Claude Desktop config (install-claude); None — no config found."""
    from healthbridge.install_claude import SERVER_KEY, candidate_configs

    seen = False
    for path in candidate_configs():
        try:
            cfg = json.loads(path.read_text(encoding="utf-8-sig"))
        except (OSError, ValueError):
            continue
        seen = True
        servers = cfg.get("mcpServers") if isinstance(cfg, dict) else None
        if isinstance(servers, dict) and SERVER_KEY in servers:
            return True
    return False if seen else None


def status_payload(conn, settings: Settings, device_id: str | None = None) -> dict:
    """GET /v1/status (PROTOCOL.md): counts, the last batch of this device, MCP and journal state. No health values."""
    from healthbridge.timeutil import now_ms

    mcp_state = read_mcp_state(settings)
    try:
        size = settings.db_path.stat().st_size
    except OSError:
        size = None
    if settings.server_mode:
        from healthbridge.oauth import owner_password_set

        installed = owner_password_set(settings)
    else:
        installed = mcp_installed()
    out = {
        "receiver": "ok", "version": __version__, "proto": PROTO, "name": settings.name, "mode": settings.mode,
        "last_receive_at": None, "last_mcp_call_at": mcp_state.get("last_call_at"),
        "counts": {}, "db_records": 0,
        "db": {"ok": True, "error": None, "size_bytes": size},
        "mcp": {"installed": installed, "last_call_at": mcp_state.get("last_call_at"),
                "last_tool": mcp_state.get("tool")},
        "last_batch": None, "problems_24h": 0, "last_problem": None,
    }
    try:
        counts: dict[str, int] = {}
        for r in conn.execute("SELECT type, COUNT(*) AS n FROM records WHERE deleted_ms IS NULL GROUP BY type"):
            counts[r["type"]] = r["n"]
        for r in conn.execute("SELECT type, COUNT(*) AS n FROM series WHERE deleted_ms IS NULL GROUP BY type"):
            counts[r["type"]] = counts.get(r["type"], 0) + r["n"]
        out["counts"] = counts
        out["last_receive_at"] = ms_to_iso(conn.execute("SELECT MAX(received_ms) AS m FROM batches").fetchone()["m"])
        out["db_records"] = conn.execute("SELECT COUNT(*) AS n FROM records WHERE deleted_ms IS NULL").fetchone()["n"]
        if device_id is not None:
            b = conn.execute("SELECT batch_id, received_ms, response_json FROM batches WHERE device_id=?"
                             " ORDER BY received_ms DESC, rowid DESC LIMIT 1", (device_id,)).fetchone()
            if b is not None:
                resp = json.loads(b["response_json"])
                out["last_batch"] = {"batch_id": b["batch_id"], "at": ms_to_iso(b["received_ms"]),
                                     **{k: resp.get(k, 0) for k in ("accepted", "duplicates", "rejected")}}
        since = now_ms() - PROBLEM_WINDOW_MS
        out["problems_24h"] = conn.execute(
            "SELECT COUNT(*) AS n FROM sync_log WHERE level IN ('warn','error') AND at_ms >= ?", (since,)).fetchone()["n"]
        p = conn.execute("SELECT at, step, level, code, message FROM sync_log WHERE level IN ('warn','error')"
                         " ORDER BY id DESC LIMIT 1").fetchone()
        out["last_problem"] = dict(p) if p is not None else None
    except Exception as exc:  # noqa: BLE001 — the phone shows it as step 10 «база на ПК не открывается»
        logger.exception("status: database query failed")
        out["db"] = {"ok": False, "error": type(exc).__name__, "size_bytes": size}
    return out


class Handler(BaseHTTPRequestHandler):
    server: "ReceiverServer"
    protocol_version = "HTTP/1.1"
    server_version = f"healthbridge/{__version__}"
    sys_version = ""
    timeout = 60

    # --- plumbing ---------------------------------------------------------------------------------
    def log_message(self, fmt, *args):  # request line only, never bodies
        text = fmt % args
        # An idle keep-alive connection of the phone closed by our timeout is normal, not an error.
        level = logging.DEBUG if text.startswith("Request timed out") else logging.INFO
        logger.log(level, "%s %s", self.client_ip(), text)

    def client_ip(self) -> str:
        peer = self.client_address[0]
        if not self.server.settings.server_mode:
            return peer
        return forwarded_ip(peer, self.headers.get("X-Forwarded-For") if hasattr(self, "headers") else None)

    def _send(self, status: int, payload: dict, headers: dict | None = None) -> None:
        body = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _error(self, e: HttpError) -> None:
        if self.command == "POST" and not getattr(self, "_body_read", True):
            self._skip_body()
        headers = {"Retry-After": str(e.retry_after)} if e.retry_after else None
        self._send(e.status, {"error": e.code, "message": e.message}, headers)

    def _token(self) -> str | None:
        h = self.headers.get("Authorization", "")
        if h[:7].lower() == "bearer ":
            return h[7:].strip()
        return None

    def _require_device(self) -> str:
        with self.server.db_lock:
            device_id = auth.device_for_token(self.server.db, self._token())
            if device_id is None:
                log(self.server.db, "auth", "warn", "unauthorized", f"{self.command} {self._path}")
                limits = self.server.limits
                if limits is not None and limits.bad_tokens.fail(self.client_ip()):
                    log(self.server.db, "auth", "warn", "rate_limited", f"bad tokens from {self.client_ip()}: blocked")
                raise HttpError(401, "unauthorized", "missing, invalid or revoked device token")
            auth.touch(self.server.db, device_id)
        return device_id

    def _read_raw(self) -> bytes:
        self._body_read = True
        limit = self.server.settings.get("max_body_bytes")
        if "chunked" in self.headers.get("Transfer-Encoding", "").lower():
            chunks, total = [], 0
            while True:
                line = self.rfile.readline(1024)
                try:
                    size = int(line.split(b";")[0].strip() or b"0", 16)
                except ValueError:
                    self.close_connection = True
                    raise HttpError(422, "schema", "bad chunked encoding") from None
                if size == 0:
                    while self.rfile.readline(1024) not in (b"\r\n", b"\n", b""):
                        pass
                    break
                total += size
                if total > limit:
                    self.close_connection = True
                    raise HttpError(413, "batch_too_large", f"body larger than {limit} bytes")
                chunks.append(self.rfile.read(size))
                self.rfile.readline(16)
            return b"".join(chunks)
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            raise HttpError(422, "schema", "bad Content-Length") from None
        if length > limit:
            self._drain(length)
            raise HttpError(413, "batch_too_large", f"body larger than {limit} bytes")
        return self.rfile.read(length) if length > 0 else b""

    def _skip_body(self) -> None:
        """An error before the body was read (401): read and drop it, so it is not taken for the next request."""
        self._body_read = True
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = -1
        if length < 0 or length > DRAIN_LIMIT or "chunked" in self.headers.get("Transfer-Encoding", "").lower():
            self.close_connection = True
            return
        try:
            while length > 0:
                chunk = self.rfile.read(min(length, 65536))
                if not chunk:
                    break
                length -= len(chunk)
        except OSError:
            self.close_connection = True

    def _drain(self, length: int) -> None:
        """Read and drop an oversized body so the client gets the 413 instead of a TCP reset."""
        self.close_connection = True
        left = min(length, DRAIN_LIMIT)
        try:
            while left > 0:
                chunk = self.rfile.read(min(left, 65536))
                if not chunk:
                    break
                left -= len(chunk)
        except OSError:
            pass

    def _read_json(self):
        raw = self._read_raw()
        enc = self.headers.get("Content-Encoding", "identity").strip().lower()
        if enc == "gzip":
            limit = self.server.settings.get("max_decoded_bytes")
            d = zlib.decompressobj(16 + zlib.MAX_WBITS)
            try:
                data = d.decompress(raw, limit + 1)
            except zlib.error:
                raise HttpError(415, "unsupported_encoding", "body is not valid gzip") from None
            if len(data) > limit or d.unconsumed_tail:
                raise HttpError(413, "batch_too_large", f"decoded body larger than {limit} bytes")
            raw = data
        elif enc not in ("identity", ""):
            raise HttpError(415, "unsupported_encoding", f"unsupported Content-Encoding: {enc}")
        ctype = self.headers.get("Content-Type", "application/json").lower()
        if "json" not in ctype:
            raise HttpError(415, "unsupported_encoding", "Content-Type must be application/json")
        try:
            return json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, ValueError):
            raise HttpError(415, "unsupported_encoding", "body is not UTF-8 JSON") from None

    # --- dispatch ---------------------------------------------------------------------------------
    def _dispatch(self, method: str) -> None:
        self._path = urlsplit(self.path).path
        self._body_read = method != "POST"
        try:
            client_ip = self.client_ip()
            limits = self.server.limits
            if limits is not None:
                wait = limits.bad_tokens.blocked(client_ip)
                if wait:
                    raise HttpError(429, "rate_limited", "too many invalid tokens from this address", wait)
            if not self.server.client_allowed(client_ip):
                with self.server.db_lock:
                    log(self.server.db, "connect", "warn", "forbidden_network", "client outside local subnets")
                raise HttpError(403, "forbidden_network", "client is not in a local network of this PC")
            m = VERSION_RE.match(self._path)
            if m and m.group(1) != str(PROTO):
                raise HttpError(409, "proto_mismatch", f"protocol v{m.group(1)} is not supported; use /v{PROTO}")
            route = {
                ("GET", "/v1/hello"): self.hello,
                ("POST", "/v1/pair"): self.pair,
                ("POST", "/v1/records"): self.records,
                ("POST", "/v1/dry-run"): self.dry_run,
                ("GET", "/v1/status"): self.status,
                ("GET", "/v1/log"): self.get_log,
            }.get((method, self._path.rstrip("/") or "/"))
            if route is None:
                raise HttpError(404, "not_found", f"no such endpoint: {method} {self._path}")
            route()
        except HttpError as e:
            self._error(e)
        except (ConnectionError, TimeoutError):
            raise
        except Exception as exc:  # noqa: BLE001
            logger.exception("internal error on %s %s", method, self._path)
            try:
                with self.server.db_lock:
                    log(self.server.db, "receive", "error", "internal", type(exc).__name__)
            except Exception:  # noqa: BLE001
                pass
            self._error(HttpError(500, "internal", f"internal receiver error: {type(exc).__name__}"))

    def do_GET(self):
        self._dispatch("GET")

    def do_POST(self):
        self._dispatch("POST")

    # --- endpoints --------------------------------------------------------------------------------
    def hello(self) -> None:
        with self.server.db_lock:
            device_id = auth.device_for_token(self.server.db, self._token())
            if device_id is not None:
                auth.touch(self.server.db, device_id)  # the phone is in touch even when it has nothing to send
        paired = device_id is not None
        self._send(200, {"proto": PROTO, "server": "healthbridge", "version": __version__,
                         "name": self.server.settings.name, "paired": paired, "features": list(FEATURES),
                         "mode": self.server.settings.mode})

    def pair(self) -> None:
        limits = self.server.limits
        if limits is not None:
            wait = limits.pair_attempt(self.client_ip())
            if wait:
                with self.server.db_lock:
                    log(self.server.db, "pair", "warn", "rate_limited", f"pairing attempts from {self.client_ip()}")
                raise HttpError(429, "rate_limited", "too many pairing attempts, try later", wait)
        body = self._read_json()
        if not isinstance(body, dict):
            raise HttpError(422, "schema", "body must be a JSON object")
        with self.server.db_lock:
            token = auth.pair(self.server.db, body.get("pair_key"), body.get("device_id"), body.get("device_name"))
        if token is None:
            raise HttpError(403, "pair_key_invalid", "pair key is invalid, used or expired")
        self._send(200, {"device_token": token, "device_id": body["device_id"]})

    def records(self) -> None:
        self._ingest(dry_run=False)

    def dry_run(self) -> None:
        self._ingest(dry_run=True)

    def _ingest(self, dry_run: bool) -> None:
        device_id = self._require_device()
        try:
            body = self._read_json()
        except HttpError as e:
            with self.server.db_lock:
                log(self.server.db, "receive", "warn", e.code, e.message, device_id=device_id)
            raise
        batch_id = body.get("batch_id") if isinstance(body, dict) else None
        if isinstance(body, dict) and isinstance(body.get("device_id"), str) and body["device_id"] != device_id:
            with self.server.db_lock:
                log(self.server.db, "auth", "warn", "unauthorized", "batch device_id does not match token",
                    batch_id if isinstance(batch_id, str) else None, device_id)
            raise HttpError(401, "unauthorized", "device_id of the batch does not match the token")
        s = self.server.settings
        with self.server.db_lock:
            try:
                result = ingest_batch(self.server.db, body, device_id,
                                      max_records=s.get("max_records"), max_points=s.get("max_points"),
                                      dry_run=dry_run)
            except BatchError as e:
                log(self.server.db, "dry_run" if dry_run else "receive", "warn", e.code, e.message,
                    batch_id if isinstance(batch_id, str) else None, device_id)
                raise HttpError(e.status, e.code, e.message) from None
        self._send(200, result)

    def status(self) -> None:
        device_id = self._require_device()
        with self.server.db_lock:
            payload = status_payload(self.server.db, self.server.settings, device_id)
        self._send(200, payload)

    def get_log(self) -> None:
        self._require_device()
        since = (parse_qs(urlsplit(self.path).query).get("since") or [""])[0].strip()
        sql = "SELECT id, at, step, level, code, message, batch_id FROM sync_log"
        args: tuple = ()
        if since:
            if since.isdigit():
                sql += " WHERE id > ?"
                args = (int(since),)
            else:
                try:
                    sql += " WHERE at_ms > ?"
                    args = (to_ms(parse_iso(since.replace(" ", "+"))),)
                except TimeError:
                    raise HttpError(422, "schema", "since must be a log id or ISO 8601 time with offset") from None
        sql += " ORDER BY id DESC LIMIT ?"
        with self.server.db_lock:
            rows = [dict(r) for r in self.server.db.execute(sql, args + (LOG_LIMIT,))]
        rows.reverse()
        self._send(200, {"entries": rows})


class ReceiverServer(ThreadingHTTPServer):
    daemon_threads = True
    # Windows: SO_REUSEADDR would allow two receivers on one port, so keep it off there.
    # Linux (server behind Caddy): without it a restarted receiver cannot bind for ~60 s because of
    # TIME_WAIT connections with the proxy, and Caddy answers 502 meanwhile.
    allow_reuse_address = os.name != "nt"

    def __init__(self, settings: Settings, host: str, port: int, networks=None):
        self.settings = settings
        if settings.server_mode and host not in LOOPBACK and host != "localhost":
            raise ValueError(f"server mode listens on loopback only (behind the proxy), not {host}")
        self.db = connect_rw(settings.db_path)
        self.db_lock = threading.Lock()
        self._networks = networks
        self._networks_at = -1e9
        self._cached_nets: list = []
        # Server mode: plain HTTP on 127.0.0.1, TLS is terminated by the proxy (PROTOCOL.md, «Сервер на VPS»).
        self.ssl_context = None if settings.server_mode else tls.server_context(settings.tls_dir)
        self.limits = None
        if settings.server_mode:
            from healthbridge.ratelimit import ServerLimits

            self.limits = ServerLimits()
        super().__init__((host, port), Handler)

    def client_allowed(self, ip: str) -> bool:
        if self.settings.server_mode:
            return True
        nets = self._networks
        if nets is None:
            if time.monotonic() - self._networks_at > 30:
                self._cached_nets = netutil.local_networks()
                self._networks_at = time.monotonic()
            nets = self._cached_nets
        return netutil.client_allowed(ip, nets)

    def finish_request(self, request, client_address):
        # TLS handshake happens here, in the per-connection thread.
        request.settimeout(30)
        if self.ssl_context is None:
            self.RequestHandlerClass(request, client_address, self)
            return
        try:
            tls_sock = self.ssl_context.wrap_socket(request, server_side=True)
        except (OSError, ValueError) as exc:
            # A local program probing the port (closes before the handshake) — not worth the log.
            probe = client_address[0].startswith("127.") and isinstance(exc, ssl.SSLEOFError)
            logger.log(logging.DEBUG if probe else logging.INFO, "TLS handshake failed from %s: %s",
                       client_address[0], type(exc).__name__)
            return
        try:
            self.RequestHandlerClass(tls_sock, client_address, self)
        finally:
            try:
                tls_sock.close()
            except OSError:
                pass

    def shutdown_request(self, request):
        try:
            request.close()
        except OSError:
            pass

    def server_close(self):
        super().server_close()
        self.db.close()


def setup_logging(settings: Settings, filename: str = "receiver.log") -> None:
    settings.log_dir.mkdir(parents=True, exist_ok=True)
    fmt = logging.Formatter("%(asctime)s %(levelname)s %(name)s: %(message)s")
    fh = RotatingFileHandler(settings.log_dir / filename, maxBytes=2_000_000, backupCount=3, encoding="utf-8")
    fh.setFormatter(fmt)
    handlers: list[logging.Handler] = [fh]
    if sys.stderr is not None:  # pythonw (tray, autostart) has no console
        sh = logging.StreamHandler()
        sh.setFormatter(fmt)
        handlers.append(sh)
    root = logging.getLogger("healthbridge")
    root.setLevel(logging.INFO)
    root.handlers = handlers


def write_state(settings: Settings, host: str, port: int) -> None:
    state = {"pid": os.getpid(), "host": host, "port": port, "started_at": now_iso()}
    (settings.home / "receiver_state.json").write_text(json.dumps(state), encoding="utf-8")


def make_server(settings: Settings, host: str | None = None, port: int | None = None,
                networks=None) -> ReceiverServer:
    ensure_home(settings.home)
    if not settings.server_mode:
        tls.ensure(settings.tls_dir, settings.name, netutil.lan_ipv4s())
    host = host if host is not None else settings.bind
    port = port if port is not None else settings.port
    return ReceiverServer(settings, host, port, networks=networks)


class Service:
    """Receiver + mDNS announcement, serving in a background thread (console mode and tray)."""

    def __init__(self, settings: Settings, host: str | None = None, port: int | None = None, *, mdns: bool = True):
        self.settings = settings
        self.srv = make_server(settings, host, port)
        self.host, self.port = self.srv.server_address[:2]
        write_state(settings, self.host, self.port)
        server = settings.server_mode
        self.fp = None if server else tls.fingerprint((settings.tls_dir / tls.CERT_FILE).read_bytes())
        with self.srv.db_lock:
            log(self.srv.db, "start", "info", "receiver_started", f"port={self.port} mode={settings.mode}")
        if server:
            logger.info("receiver %s (server mode, HTTP behind the proxy) listening on %s:%s, public URL %s",
                        __version__, self.host, self.port, settings.public_url or "not set")
        else:
            logger.info("receiver %s listening on %s:%s, cert sha256 %s", __version__, self.host, self.port, self.fp)
            logger.info("LAN addresses: %s", ", ".join(netutil.lan_ipv4s()) or "none")
        self.announcer = None
        if mdns and not server and settings.data.get("mdns", True):
            from healthbridge.mdns import Announcer

            self.announcer = Announcer(settings.name, self.port, self.fp).start()
        self._thread = threading.Thread(target=self.srv.serve_forever, name="receiver", daemon=True)
        self._thread.start()

    def last_receive_ms(self) -> int | None:
        with self.srv.db_lock:
            return self.srv.db.execute("SELECT MAX(received_ms) AS m FROM batches").fetchone()["m"]

    def phone_contact(self) -> tuple[int, int | None]:
        """(paired devices, last contact ms): any authorized request, /v1/hello included."""
        with self.srv.db_lock:
            rows = self.srv.db.execute("SELECT last_seen_at FROM devices WHERE revoked_at IS NULL").fetchall()
        times = []
        for r in rows:
            try:
                times.append(to_ms(parse_iso(r["last_seen_at"])))
            except (TimeError, TypeError, ValueError):
                pass
        return len(rows), max(times) if times else None

    def alive(self) -> bool:
        return self._thread.is_alive()

    def stop(self) -> None:
        if self.announcer:
            self.announcer.stop()
        self.srv.shutdown()
        self._thread.join(timeout=10)
        self.srv.server_close()
        logger.info("receiver stopped")


def run(settings: Settings, host: str | None = None, port: int | None = None) -> int:
    setup_logging(settings)
    svc = Service(settings, host, port)
    try:
        while svc.alive():
            time.sleep(0.5)
    except KeyboardInterrupt:
        logger.info("stopping")
    finally:
        svc.stop()
    return 0
