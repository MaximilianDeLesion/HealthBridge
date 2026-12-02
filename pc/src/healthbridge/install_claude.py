"""Register the MCP server in Claude Desktop's config, with a backup first (TZ P-8)."""

from __future__ import annotations

import json
import os
import re
import shutil
import sys
from datetime import datetime
from pathlib import Path

SERVER_KEY = "healthbridge"
CONFIG_NAME = "claude_desktop_config.json"

WARNING_RU = (
    "Внимание: данные, которые MCP-сервер вернёт по запросу в диалоге, становятся частью диалога\n"
    "и обрабатываются сервисом Claude (ТЗ S-4). Сервер только читает хранилище на этом ПК."
)


def candidate_configs() -> list[Path]:
    """Existing Claude Desktop configs, the one the current app reads first.

    Current Store (MSIX) builds read %LOCALAPPDATA%\\Claude-Data\\claude_<id>\\claude_desktop_config.json
    (the path is in Claude's main.log as "Claude-Data"); older builds read %APPDATA%\\Claude or the
    package's LocalCache\\Roaming\\Claude. Every existing one is updated, so whichever the app reads has us.
    """
    found: list[Path] = []
    local = os.environ.get("LOCALAPPDATA")
    if local:
        for p in sorted((Path(local) / "Claude-Data").glob("claude_*")):
            found.append(p / CONFIG_NAME)
    appdata = os.environ.get("APPDATA")
    if appdata:
        found.append(Path(appdata) / "Claude" / CONFIG_NAME)
    if local:
        pkgs = Path(local) / "Packages"
        if pkgs.is_dir():
            for p in sorted(pkgs.glob("Claude_*")):
                found.append(p / "LocalCache" / "Roaming" / "Claude" / CONFIG_NAME)
    if sys.platform == "darwin":
        found.append(Path.home() / "Library" / "Application Support" / "Claude" / CONFIG_NAME)
    existing: list[Path] = []
    for p in found:
        # Inside the MSIX container %APPDATA% is redirected, so two paths may be one file.
        if p.exists() and not any(os.path.samefile(p, q) for q in existing):
            existing.append(p)
    if existing:
        return existing
    return found[:1]


_MSIX_RE = re.compile(r"^(?P<base>.*\\AppData)\\Local\\Packages\\[^\\]+\\LocalCache\\(?P<kind>Local|Roaming)\\(?P<rest>.*)$",
                      re.IGNORECASE)


def logical_path(path: str) -> str:
    """Map an MSIX-redirected path (...\\Packages\\<pkg>\\LocalCache\\Local\\X) back to %LOCALAPPDATA%\\X.

    Inside the Claude app container both spellings reach the same file; outside it only the
    logical one can exist, so the config should name that.
    """
    m = _MSIX_RE.match(path)
    return f"{m['base']}\\{m['kind']}\\{m['rest']}" if m else path


def server_entry(home: Path, python: str | None = None) -> dict:
    return {
        "command": python or logical_path(sys.executable),
        "args": ["-m", "healthbridge", "mcp"],
        "env": {"HEALTHBRIDGE_HOME": str(home)},
    }


def merged(config_text: str | None, entry: dict) -> dict:
    cfg = json.loads(config_text) if config_text and config_text.strip() else {}
    if not isinstance(cfg, dict):
        raise ValueError("config root is not a JSON object")
    servers = cfg.get("mcpServers")
    if servers is None:
        servers = {}
    if not isinstance(servers, dict):
        raise ValueError("mcpServers is not a JSON object")
    servers[SERVER_KEY] = entry
    cfg["mcpServers"] = servers
    return cfg


def install(path: Path, entry: dict, *, dry_run: bool = False) -> tuple[Path | None, dict]:
    """Back up and update one config file. Returns (backup path or None, new config)."""
    text = path.read_text(encoding="utf-8-sig") if path.exists() else None
    cfg = merged(text, entry)  # raises on invalid JSON before anything is touched
    if dry_run:
        return None, cfg
    backup = None
    if path.exists():
        backup = path.with_name(f"{path.name}.bak-{datetime.now():%Y%m%d-%H%M%S}")
        shutil.copy2(path, backup)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, path)
    return backup, cfg
