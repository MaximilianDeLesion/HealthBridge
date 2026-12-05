"""OAuth 2.1 for the remote MCP (PROTOCOL.md, «Удалённый MCP»): one owner, password login, PKCE S256, dynamic client
registration with a redirect allow-list. Tokens, codes and the password are stored as hashes only (mcp_oauth.db)."""

from __future__ import annotations

import base64
import hashlib
import hmac
import html
import json
import logging
import re
import secrets
import sqlite3
import threading
import time
import uuid
from pathlib import Path
from urllib.parse import urlsplit

from mcp.server.auth.provider import (
    AccessToken,
    AuthorizationCode,
    AuthorizationParams,
    OAuthAuthorizationServerProvider,
    RefreshToken,
    RegistrationError,
    TokenError,
    construct_redirect_uri,
)
from mcp.shared.auth import OAuthClientInformationFull, OAuthToken
from starlette.requests import Request
from starlette.responses import HTMLResponse, RedirectResponse, Response

from healthbridge.ratelimit import Window

logger = logging.getLogger("healthbridge.oauth")

ACCESS_TTL_S = 3600
REFRESH_TTL_S = 30 * 86400
CODE_TTL_S = 5 * 60
LOGIN_REQUEST_TTL_S = 10 * 60
MIN_PASSWORD_LEN = 10
MAX_CLIENTS = 50
ALLOWED_REDIRECTS = (
    "https://claude.ai/api/mcp/auth_callback",
    "https://claude.com/api/mcp/auth_callback",
)
LOOPBACK_HOSTS = ("localhost", "127.0.0.1")
SCRYPT_N, SCRYPT_R, SCRYPT_P = 2 ** 14, 8, 1

SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT);
CREATE TABLE IF NOT EXISTS clients (
    client_id TEXT PRIMARY KEY,
    client_name TEXT,
    info_json TEXT NOT NULL,
    created_ms INTEGER NOT NULL,
    last_login_ms INTEGER
);
CREATE TABLE IF NOT EXISTS codes (
    code_sha256 TEXT PRIMARY KEY,
    client_id TEXT NOT NULL,
    data_json TEXT NOT NULL,
    expires_s REAL NOT NULL
);
CREATE TABLE IF NOT EXISTS tokens (
    token_sha256 TEXT PRIMARY KEY,
    kind TEXT NOT NULL,            -- access | refresh
    grant_id TEXT NOT NULL,        -- access and refresh issued together share it (revoke / rotate as a pair)
    client_id TEXT NOT NULL,
    scopes TEXT NOT NULL DEFAULT '',
    resource TEXT,
    expires_s INTEGER NOT NULL,
    created_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS tokens_grant ON tokens (grant_id);
"""


def _sha256(s: str) -> str:
    return hashlib.sha256(s.encode()).hexdigest()


def hash_password(password: str, salt: bytes | None = None) -> str:
    salt = salt or secrets.token_bytes(16)
    dk = hashlib.scrypt(password.encode(), salt=salt, n=SCRYPT_N, r=SCRYPT_R, p=SCRYPT_P, dklen=32)
    b64 = lambda b: base64.b64encode(b).decode()  # noqa: E731
    return f"scrypt${SCRYPT_N}${SCRYPT_R}${SCRYPT_P}${b64(salt)}${b64(dk)}"


def verify_password(password: str, stored: str | None) -> bool:
    if not stored:
        return False
    try:
        algo, n, r, p, salt, dk = stored.split("$")
        if algo != "scrypt":
            return False
        want = base64.b64decode(dk)
        got = hashlib.scrypt(password.encode(), salt=base64.b64decode(salt), n=int(n), r=int(r), p=int(p),
                             dklen=len(want))
    except (ValueError, TypeError):
        return False
    return hmac.compare_digest(got, want)


def redirect_allowed(uri: str, extra: tuple[str, ...] = ()) -> bool:
    if uri in ALLOWED_REDIRECTS or uri in extra:
        return True
    try:
        u = urlsplit(uri)
        _ = u.port  # raises on a bad port
    except ValueError:
        return False
    return u.scheme == "http" and u.hostname in LOOPBACK_HOSTS and not u.username and not u.password


class Store:
    """mcp_oauth.db: owner password hash, registered clients, codes and tokens (hashes)."""

    def __init__(self, path: Path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self.conn = sqlite3.connect(str(path), timeout=10, isolation_level=None, check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA busy_timeout = 10000")
        self.conn.executescript(SCHEMA)
        self.lock = threading.Lock()

    def close(self) -> None:
        self.conn.close()

    def _tx(self, fn):
        with self.lock:
            self.conn.execute("BEGIN IMMEDIATE")
            try:
                out = fn(self.conn)
            except BaseException:
                self.conn.execute("ROLLBACK")
                raise
            self.conn.execute("COMMIT")
            return out

    def _one(self, sql: str, args=()):
        with self.lock:
            return self.conn.execute(sql, args).fetchone()

    # --- owner password -------------------------------------------------------------------------
    def owner_password_hash(self) -> str | None:
        row = self._one("SELECT value FROM meta WHERE key='owner_password'")
        return row["value"] if row else None

    def set_owner_password(self, password: str) -> int:
        """Store the scrypt hash; all tokens and codes are revoked. Returns the number of revoked tokens."""
        h = hash_password(password)

        def go(c):
            c.execute("INSERT OR REPLACE INTO meta (key, value) VALUES ('owner_password', ?)", (h,))
            n = c.execute("DELETE FROM tokens").rowcount
            c.execute("DELETE FROM codes")
            return n

        return self._tx(go)

    def revoke_all(self) -> int:
        def go(c):
            n = c.execute("DELETE FROM tokens").rowcount
            c.execute("DELETE FROM codes")
            return n

        return self._tx(go)

    # --- clients --------------------------------------------------------------------------------
    def get_client(self, client_id: str) -> OAuthClientInformationFull | None:
        row = self._one("SELECT info_json FROM clients WHERE client_id=?", (client_id,))
        return OAuthClientInformationFull.model_validate_json(row["info_json"]) if row else None

    def client_name(self, client_id: str | None) -> str | None:
        if not client_id:
            return None
        row = self._one("SELECT client_name FROM clients WHERE client_id=?", (client_id,))
        return row["client_name"] if row else None

    def add_client(self, info: OAuthClientInformationFull) -> None:
        now = int(time.time() * 1000)

        def go(c):
            n = c.execute("SELECT COUNT(*) FROM clients").fetchone()[0]
            if n >= MAX_CLIENTS:  # dynamic registration is open: forget the oldest clients without live tokens
                c.execute(
                    "DELETE FROM clients WHERE client_id IN (SELECT client_id FROM clients WHERE client_id NOT IN"
                    " (SELECT client_id FROM tokens) ORDER BY created_ms LIMIT ?)", (n - MAX_CLIENTS + 1,))
                if c.execute("SELECT COUNT(*) FROM clients").fetchone()[0] >= MAX_CLIENTS:
                    raise RegistrationError("invalid_client_metadata", "too many registered clients")
            c.execute("INSERT INTO clients (client_id, client_name, info_json, created_ms) VALUES (?, ?, ?, ?)",
                      (info.client_id, (info.client_name or "")[:100] or None, info.model_dump_json(), now))

        self._tx(go)

    def summary(self) -> dict:
        now = int(time.time())
        with self.lock:
            rows = self.conn.execute(
                "SELECT c.client_id, c.client_name, c.created_ms, c.last_login_ms,"
                " (SELECT COUNT(DISTINCT grant_id) FROM tokens t WHERE t.client_id=c.client_id AND t.expires_s > ?)"
                " AS active FROM clients c ORDER BY c.created_ms", (now,)).fetchall()
        fmt = lambda ms: time.strftime("%Y-%m-%d %H:%M", time.localtime(ms / 1000)) if ms else None  # noqa: E731
        return {
            "owner_password": self.owner_password_hash() is not None,
            "clients": [{"client_id": r["client_id"], "client_name": r["client_name"], "created_at": fmt(r["created_ms"]),
                         "last_login_at": fmt(r["last_login_ms"]), "active_tokens": r["active"]} for r in rows],
        }

    # --- codes ----------------------------------------------------------------------------------
    def add_code(self, code: str, ac: AuthorizationCode) -> None:
        data = ac.model_dump(mode="json")
        data["code"] = ""

        def go(c):
            c.execute("DELETE FROM codes WHERE expires_s < ?", (time.time(),))
            c.execute("INSERT INTO codes (code_sha256, client_id, data_json, expires_s) VALUES (?, ?, ?, ?)",
                      (_sha256(code), ac.client_id, json.dumps(data), ac.expires_at))
            c.execute("UPDATE clients SET last_login_ms=? WHERE client_id=?", (int(time.time() * 1000), ac.client_id))

        self._tx(go)

    def load_code(self, client_id: str, code: str) -> AuthorizationCode | None:
        row = self._one("SELECT data_json FROM codes WHERE code_sha256=? AND client_id=?", (_sha256(code), client_id))
        if row is None:
            return None
        data = json.loads(row["data_json"])
        data["code"] = code
        return AuthorizationCode.model_validate(data)

    def take_code(self, client_id: str, code: str) -> bool:
        """One-time use: True if the code was there (and is now gone)."""
        return self._tx(lambda c: c.execute("DELETE FROM codes WHERE code_sha256=? AND client_id=?",
                                            (_sha256(code), client_id)).rowcount == 1)

    # --- tokens ---------------------------------------------------------------------------------
    def issue(self, client_id: str, scopes: list[str], resource: str | None, *, replace_grant: str | None = None,
              access_ttl: int = ACCESS_TTL_S, refresh_ttl: int = REFRESH_TTL_S) -> tuple[str, str]:
        access, refresh = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        grant = uuid.uuid4().hex
        now = int(time.time())
        sc = " ".join(scopes)

        def go(c):
            if replace_grant is not None:
                if c.execute("DELETE FROM tokens WHERE grant_id=?", (replace_grant,)).rowcount == 0:
                    raise TokenError("invalid_grant", "refresh token was already used or revoked")
            c.execute("DELETE FROM tokens WHERE expires_s < ?", (now,))
            for tok, kind, ttl in ((access, "access", access_ttl), (refresh, "refresh", refresh_ttl)):
                c.execute("INSERT INTO tokens (token_sha256, kind, grant_id, client_id, scopes, resource, expires_s,"
                          " created_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                          (_sha256(tok), kind, grant, client_id, sc, resource, now + ttl, now * 1000))

        self._tx(go)
        return access, refresh

    def load_token(self, token: str, kind: str):
        return self._one("SELECT grant_id, client_id, scopes, resource, expires_s FROM tokens"
                         " WHERE token_sha256=? AND kind=? AND expires_s > ?", (_sha256(token), kind, int(time.time())))

    def grant_of(self, token: str) -> str | None:
        row = self._one("SELECT grant_id FROM tokens WHERE token_sha256=?", (_sha256(token),))
        return row["grant_id"] if row else None

    def revoke_grant(self, grant_id: str) -> None:
        self._tx(lambda c: c.execute("DELETE FROM tokens WHERE grant_id=?", (grant_id,)))


def owner_password_set(settings) -> bool:
    """For /v1/status in server mode; does not create the database."""
    if not settings.oauth_db_path.exists():
        return False
    try:
        conn = sqlite3.connect(settings.oauth_db_path.resolve().as_uri() + "?mode=ro", uri=True, timeout=5)
        try:
            return conn.execute("SELECT 1 FROM meta WHERE key='owner_password'").fetchone() is not None
        finally:
            conn.close()
    except sqlite3.Error:
        return False


class HBOAuthProvider(OAuthAuthorizationServerProvider[AuthorizationCode, RefreshToken, AccessToken]):
    """OAuthAuthorizationServerProvider of the MCP SDK; /authorize sends the browser to our /login page."""

    def __init__(self, store: Store, public_url: str, extra_redirects: tuple[str, ...] = ()):
        self.store = store
        self.public_url = public_url.rstrip("/")
        self.extra_redirects = extra_redirects
        self._pending: dict[str, tuple[float, str, AuthorizationParams]] = {}
        self._pending_lock = threading.Lock()
        self.fail_per_ip = Window(5, 600)
        self.fail_total = Window(20, 3600)

    # --- registration ---------------------------------------------------------------------------
    async def get_client(self, client_id: str) -> OAuthClientInformationFull | None:
        return self.store.get_client(client_id)

    async def register_client(self, client_info: OAuthClientInformationFull) -> None:
        uris = [str(u) for u in (client_info.redirect_uris or [])]
        bad = [u for u in uris if not redirect_allowed(u, self.extra_redirects)]
        if not uris or bad:
            logger.warning("registration refused: redirect URI not allowed (%d)", len(bad))
            raise RegistrationError("invalid_redirect_uri", "redirect URI is not in the allow-list of this server")
        self.store.add_client(client_info)
        logger.info("client registered: %s (%s)", client_info.client_id, client_info.client_name or "-")

    # --- authorization --------------------------------------------------------------------------
    async def authorize(self, client: OAuthClientInformationFull, params: AuthorizationParams) -> str:
        req = secrets.token_urlsafe(32)
        now = time.monotonic()
        with self._pending_lock:
            for k in [k for k, v in self._pending.items() if v[0] < now]:
                del self._pending[k]
            if len(self._pending) > 100:
                self._pending.pop(next(iter(self._pending)))
            self._pending[req] = (now + LOGIN_REQUEST_TTL_S, client.client_id, params)
        return f"{self.public_url}/login?req={req}"

    def _pending_get(self, req: str):
        with self._pending_lock:
            item = self._pending.get(req)
            if item is None or item[0] < time.monotonic():
                self._pending.pop(req, None)
                return None
            return item

    def _login_page(self, req: str, client_id: str, params: AuthorizationParams, error: str | None = None,
                    status: int = 200) -> HTMLResponse:
        client = self.store.get_client(client_id)
        name = html.escape((client.client_name if client else None) or client_id)
        target = html.escape(urlsplit(str(params.redirect_uri)).netloc or "-")
        no_pw = self.store.owner_password_hash() is None
        err = f'<p class="err">{html.escape(error)}</p>' if error else ""
        if no_pw:
            body = ('<p class="err">Пароль владельца не задан. На сервере выполните '
                    '<code>healthbridge set-owner-password</code> и повторите вход.</p>')
        else:
            body = (f'{err}<form method="post" action="/login">'
                    f'<input type="hidden" name="req" value="{html.escape(req)}">'
                    '<label>Пароль владельца<br><input type="password" name="password" autocomplete="current-password"'
                    ' autofocus required></label><button type="submit">Разрешить доступ</button></form>')
        page = f"""<!doctype html><html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>HealthBridge — вход</title>
<style>body{{font-family:system-ui,sans-serif;max-width:26rem;margin:3rem auto;padding:0 1rem;color:#1b1b1f;background:#f6f6f8}}
h1{{font-size:1.3rem}}input{{width:100%;padding:.6rem;font-size:1rem;margin:.4rem 0 1rem;box-sizing:border-box}}
button{{padding:.6rem 1.2rem;font-size:1rem}}.err{{color:#b3261e}}.muted{{color:#5f5f66;font-size:.9rem}}
@media (prefers-color-scheme: dark){{body{{background:#121214;color:#e6e6ea}}.muted{{color:#a0a0a8}}}}</style></head>
<body><h1>HealthBridge</h1><p><b>{name}</b> просит доступ на чтение данных здоровья.</p>
<p class="muted">После входа браузер вернётся на {target}.</p>{body}</body></html>"""
        # form-action also governs the 302 after POST /login: allow the (allow-listed) redirect origin,
        # otherwise Chrome silently blocks the return to Claude after a correct password.
        ru = urlsplit(str(params.redirect_uri))
        back = f" {ru.scheme}://{ru.netloc}" if ru.scheme in ("https", "http") and re.fullmatch(
            r"[A-Za-z0-9.\-]+(:[0-9]{1,5})?", ru.netloc or "") else ""
        return HTMLResponse(page, status_code=status, headers={
            "Cache-Control": "no-store", "X-Frame-Options": "DENY",
            "Content-Security-Policy": f"default-src 'none'; style-src 'unsafe-inline'; form-action 'self'{back}; "
                                       "frame-ancestors 'none'", "Referrer-Policy": "no-referrer"})

    @staticmethod
    def _gone() -> HTMLResponse:
        return HTMLResponse("<!doctype html><meta charset='utf-8'><p>Запрос входа устарел или не найден. "
                            "Начните подключение в Claude заново.</p>", status_code=400,
                            headers={"Cache-Control": "no-store"})

    async def login(self, request: Request) -> Response:
        return await (self.login_post(request) if request.method == "POST" else self.login_get(request))

    async def login_get(self, request: Request) -> Response:
        req = request.query_params.get("req", "")
        item = self._pending_get(req)
        if item is None:
            return self._gone()
        return self._login_page(req, item[1], item[2])

    async def login_post(self, request: Request) -> Response:
        form = await request.form()
        req = str(form.get("req") or "")
        password = str(form.get("password") or "")
        item = self._pending_get(req)
        if item is None:
            return self._gone()
        _, client_id, params = item
        ip = request.client.host if request.client else "?"
        wait = self.fail_per_ip.retry_after(ip) or self.fail_total.retry_after(None)
        if wait:
            logger.warning("login rate limited for %s", ip)
            return self._login_page(req, client_id, params, f"Слишком много попыток. Повторите через {wait} с.", 429)
        if not verify_password(password, self.store.owner_password_hash()):
            self.fail_per_ip.hit(ip)
            self.fail_total.hit(None)
            logger.warning("login failed from %s (client %s)", ip, client_id)
            return self._login_page(req, client_id, params, "Неверный пароль.", 401)
        with self._pending_lock:
            if self._pending.pop(req, None) is None:
                return self._gone()
        code = secrets.token_urlsafe(32)
        self.store.add_code(code, AuthorizationCode(
            code=code, scopes=params.scopes or [], expires_at=time.time() + CODE_TTL_S, client_id=client_id,
            code_challenge=params.code_challenge, redirect_uri=params.redirect_uri,
            redirect_uri_provided_explicitly=params.redirect_uri_provided_explicitly, resource=params.resource,
            subject="owner"))
        logger.info("login ok for client %s", client_id)
        return RedirectResponse(construct_redirect_uri(str(params.redirect_uri), code=code, state=params.state),
                                status_code=302, headers={"Cache-Control": "no-store"})

    # --- tokens ---------------------------------------------------------------------------------
    def _token(self, client_id: str, scopes: list[str], resource: str | None, replace_grant: str | None = None):
        access, refresh = self.store.issue(client_id, scopes, resource, replace_grant=replace_grant)
        return OAuthToken(access_token=access, token_type="Bearer", expires_in=ACCESS_TTL_S,
                          scope=" ".join(scopes) or None, refresh_token=refresh)

    async def load_authorization_code(self, client: OAuthClientInformationFull, authorization_code: str):
        return self.store.load_code(client.client_id, authorization_code)

    async def exchange_authorization_code(self, client: OAuthClientInformationFull,
                                          authorization_code: AuthorizationCode) -> OAuthToken:
        if not self.store.take_code(client.client_id, authorization_code.code):
            raise TokenError("invalid_grant", "authorization code was already used")
        return self._token(client.client_id, authorization_code.scopes, authorization_code.resource)

    async def load_refresh_token(self, client: OAuthClientInformationFull, refresh_token: str):
        row = self.store.load_token(refresh_token, "refresh")
        if row is None or row["client_id"] != client.client_id:
            return None
        return RefreshToken(token=refresh_token, client_id=row["client_id"], scopes=row["scopes"].split(),
                            expires_at=row["expires_s"], resource=row["resource"], subject="owner")

    async def exchange_refresh_token(self, client: OAuthClientInformationFull, refresh_token: RefreshToken,
                                     scopes: list[str]) -> OAuthToken:
        grant = self.store.grant_of(refresh_token.token)
        if grant is None:
            raise TokenError("invalid_grant", "refresh token was already used or revoked")
        return self._token(client.client_id, scopes, refresh_token.resource, replace_grant=grant)

    async def load_access_token(self, token: str) -> AccessToken | None:
        row = self.store.load_token(token, "access")
        if row is None:
            return None
        return AccessToken(token=token, client_id=row["client_id"], scopes=row["scopes"].split(),
                           expires_at=row["expires_s"], resource=row["resource"], subject="owner")

    async def revoke_token(self, token: AccessToken | RefreshToken) -> None:
        grant = self.store.grant_of(token.token)
        if grant is not None:
            self.store.revoke_grant(grant)
