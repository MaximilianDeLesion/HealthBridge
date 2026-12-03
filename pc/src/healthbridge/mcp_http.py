"""healthbridge mcp-http: the same read-only tools over Streamable HTTP with OAuth 2.1, behind a TLS proxy
(PROTOCOL.md, «Удалённый MCP»). Listens on 127.0.0.1:8766; the proxy forwards /mcp, /authorize, /login, /token,
/register, /revoke and /.well-known/oauth-*."""

from __future__ import annotations

import logging
import threading
from urllib.parse import urlsplit

from mcp.server.auth.middleware.auth_context import get_access_token
from mcp.server.auth.settings import AuthSettings, ClientRegistrationOptions, RevocationOptions
from mcp.server.transport_security import TransportSecuritySettings
from starlette.applications import Starlette

from healthbridge import __version__
from healthbridge.config import Settings, ensure_home
from healthbridge.db import connect_rw, log
from healthbridge.oauth import HBOAuthProvider, Store

logger = logging.getLogger("healthbridge.mcp_http")
CLAUDE_ORIGINS = ("https://claude.ai", "https://claude.com")


class ConfigError(Exception):
    pass


def check_public_url(url: str | None) -> str:
    if not url:
        raise ConfigError('public_url is not set: add "public_url": "https://<host>" to config.json')
    u = urlsplit(url.rstrip("/"))
    local = u.hostname in ("127.0.0.1", "localhost")
    if (u.scheme != "https" and not (u.scheme == "http" and local)) or u.path or u.query or not u.hostname:
        raise ConfigError("public_url must be https://<host> (http://127.0.0.1:<port> only for local tests)")
    return f"{u.scheme}://{u.netloc}"


class CallJournal:
    """step=mcp lines in the receiver journal (sync_log): tool name and client, never arguments or answers."""

    def __init__(self, settings: Settings, store: Store):
        self.settings, self.store = settings, store
        self._conn = None
        self._lock = threading.Lock()

    def __call__(self, tool: str) -> None:
        token = get_access_token()
        client_id = token.client_id if token else None
        client = self.store.client_name(client_id) or client_id or "-"
        with self._lock:
            if self._conn is None:
                self._conn = connect_rw(self.settings.db_path)
            log(self._conn, "mcp", "info", "mcp_call", f"tool={tool} client={client[:64]}")


def build_app(settings: Settings, public_url: str | None = None) -> tuple[Starlette, HBOAuthProvider]:
    from healthbridge.mcp_server import build_server

    public = check_public_url(public_url or settings.public_url)
    ensure_home(settings.home)
    store = Store(settings.oauth_db_path)
    extra = tuple(settings.data.get("mcp_http", {}).get("allowed_redirect_uris") or ())
    provider = HBOAuthProvider(store, public, extra_redirects=extra)
    auth = AuthSettings(
        issuer_url=public,
        resource_server_url=f"{public}/mcp",
        client_registration_options=ClientRegistrationOptions(enabled=True),
        revocation_options=RevocationOptions(enabled=True),
        validate_token_resource=False,  # tokens come only from this server; the resource is not bound
    )
    server = build_server(settings, on_call=CallJournal(settings, store), auth_server_provider=provider, auth=auth)
    server.custom_route("/login", methods=["GET", "POST"])(provider.login)
    netloc = urlsplit(public).netloc
    security = TransportSecuritySettings(
        enable_dns_rebinding_protection=True,
        allowed_hosts=[netloc, "127.0.0.1:*", "localhost:*"],
        allowed_origins=[public, *CLAUDE_ORIGINS],
    )
    app = server.streamable_http_app(stateless_http=True, json_response=True, transport_security=security)
    return app, provider


def run(settings: Settings, host: str | None = None, port: int | None = None) -> int:
    import sys

    import uvicorn

    from healthbridge.receiver import setup_logging

    setup_logging(settings, "mcp_http.log")
    cfg = settings.data.get("mcp_http", {})
    host = host or cfg.get("bind") or "127.0.0.1"
    port = port or int(cfg.get("port") or 8766)
    if host not in ("127.0.0.1", "localhost", "::1"):
        print("mcp-http listens on loopback only, behind the TLS proxy", file=sys.stderr)
        return 2
    try:
        app, provider = build_app(settings)
    except ConfigError as exc:
        print(f"Ошибка: {exc}", file=sys.stderr)
        return 2
    if provider.store.owner_password_hash() is None:
        logger.warning("owner password is not set: run healthbridge set-owner-password, login is impossible until then")
    logger.info("mcp-http %s on %s:%s, public URL %s", __version__, host, port, provider.public_url)
    uvicorn.run(app, host=host, port=port, proxy_headers=True, forwarded_allow_ips="127.0.0.1",
                log_level="info", access_log=False, server_header=False)
    return 0
