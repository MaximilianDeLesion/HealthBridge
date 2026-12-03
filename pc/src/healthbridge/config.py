"""Paths and settings. Data lives outside the repository (TZ S-6)."""

from __future__ import annotations

import copy
import json
import os
import socket
import sys
from dataclasses import dataclass, field
from pathlib import Path

DEFAULTS: dict = {
    "mode": "pc",  # "pc" (home LAN, TLS + pinning, mDNS, tray) or "server" (VPS behind a proxy, S10)
    "public_url": None,  # server mode: https://<host> — the address in the pairing QR and the OAuth issuer
    "port": 8765,
    "bind": None,  # None: 0.0.0.0 on the PC, 127.0.0.1 in server mode
    "name": None,  # PC name shown to the phone; default: hostname
    "mdns": True,  # announce _healthbridge._tcp (TZ P-2)
    "max_records": 500,
    "max_points": 20000,
    "max_body_bytes": 16 * 1024 * 1024,  # on the wire
    "max_decoded_bytes": 64 * 1024 * 1024,  # after gunzip
    "mcp_http": {  # healthbridge mcp-http (server mode): Streamable HTTP + OAuth behind the proxy
        "bind": "127.0.0.1",
        "port": 8766,
    },
    "mcp": {
        "max_items": 200,
        "allowed_types": None,  # None = all types
        "denied_types": [],
    },
}


def home_dir() -> Path:
    env = os.environ.get("HEALTHBRIDGE_HOME")
    if env:
        return Path(env)
    if sys.platform == "win32":
        # Not %LOCALAPPDATA%: Claude Desktop from the Store (MSIX) redirects its writes there into a
        # private package folder, so the receiver and the MCP server could see different files.
        base = os.environ.get("USERPROFILE") or str(Path.home())
        return Path(base) / "HealthBridge"
    base = os.environ.get("XDG_DATA_HOME") or str(Path.home() / ".local" / "share")
    return Path(base) / "healthbridge"


def ensure_home(path: Path | None = None) -> Path:
    path = path or home_dir()
    path.mkdir(parents=True, exist_ok=True)
    if sys.platform != "win32":
        os.chmod(path, 0o700)
    return path


def _merge(base: dict, over: dict) -> dict:
    out = copy.deepcopy(base)
    for k, v in over.items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _merge(out[k], v)
        else:
            out[k] = v
    return out


@dataclass
class Settings:
    home: Path
    data: dict = field(default_factory=dict)

    @property
    def db_path(self) -> Path:
        return self.home / "healthbridge.db"

    @property
    def tls_dir(self) -> Path:
        return self.home / "tls"

    @property
    def mcp_state_path(self) -> Path:
        return self.home / "mcp_state.json"

    @property
    def log_dir(self) -> Path:
        return self.home / "logs"

    @property
    def oauth_db_path(self) -> Path:
        return self.home / "mcp_oauth.db"

    @property
    def server_mode(self) -> bool:
        return self.data.get("mode") == "server"

    @property
    def mode(self) -> str:
        return "server" if self.server_mode else "pc"

    @property
    def bind(self) -> str:
        b = self.data.get("bind")
        if b:
            return b
        return "127.0.0.1" if self.server_mode else "0.0.0.0"

    @property
    def public_url(self) -> str | None:
        u = self.data.get("public_url")
        return u.rstrip("/") if isinstance(u, str) and u.strip() else None

    @property
    def port(self) -> int:
        return int(self.data["port"])

    @property
    def name(self) -> str:
        return self.data.get("name") or socket.gethostname()

    def get(self, key: str):
        return self.data[key]

    @property
    def mcp(self) -> dict:
        return self.data["mcp"]


def load_settings(home: Path | None = None) -> Settings:
    home = home or home_dir()
    data = copy.deepcopy(DEFAULTS)
    cfg = home / "config.json"
    if cfg.exists():
        try:
            data = _merge(DEFAULTS, json.loads(cfg.read_text(encoding="utf-8")))
        except (OSError, ValueError) as exc:
            print(f"warning: cannot read {cfg}: {exc}; using defaults", file=sys.stderr)
    return Settings(home=home, data=data)
