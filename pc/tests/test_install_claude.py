import json

import pytest

from healthbridge import install_claude as ic
from healthbridge.cli import main


def test_install_keeps_other_servers_and_backs_up(tmp_path, home):
    cfg = tmp_path / "claude_desktop_config.json"
    original = {"mcpServers": {"solidcraft": {"command": "x.exe", "args": ["mcp"]}}, "other": 1}
    cfg.write_text(json.dumps(original), encoding="utf-8")
    assert main(["install-claude", "--yes", "--config", str(cfg), "--python", "C:/py/python.exe"]) == 0
    new = json.loads(cfg.read_text(encoding="utf-8"))
    assert new["mcpServers"]["solidcraft"] == original["mcpServers"]["solidcraft"]
    assert new["other"] == 1
    assert new["mcpServers"]["healthbridge"] == {"command": "C:/py/python.exe", "args": ["-m", "healthbridge", "mcp"],
                                                 "env": {"HEALTHBRIDGE_HOME": str(home)}}
    backups = list(tmp_path.glob("claude_desktop_config.json.bak-*"))
    assert len(backups) == 1 and json.loads(backups[0].read_text(encoding="utf-8")) == original


def test_dry_run_changes_nothing(tmp_path, home):
    cfg = tmp_path / "claude_desktop_config.json"
    cfg.write_text("{}", encoding="utf-8")
    assert main(["install-claude", "--dry-run", "--config", str(cfg)]) == 0
    assert cfg.read_text(encoding="utf-8") == "{}"
    assert not list(tmp_path.glob("*.bak-*"))


def test_creates_missing_config(tmp_path, home):
    cfg = tmp_path / "Claude" / "claude_desktop_config.json"
    assert main(["install-claude", "--yes", "--config", str(cfg)]) == 0
    assert "healthbridge" in json.loads(cfg.read_text(encoding="utf-8"))["mcpServers"]


def test_invalid_json_untouched(tmp_path, home):
    cfg = tmp_path / "claude_desktop_config.json"
    cfg.write_text("{broken", encoding="utf-8")
    with pytest.raises(ValueError):
        ic.install(cfg, ic.server_entry(home))
    assert cfg.read_text(encoding="utf-8") == "{broken"
    assert not list(tmp_path.glob("*.bak-*"))


def test_candidate_configs_msix(tmp_path, monkeypatch):
    roaming = tmp_path / "Roaming"
    local = tmp_path / "Local"
    msix = local / "Packages" / "Claude_abc" / "LocalCache" / "Roaming" / "Claude" / ic.CONFIG_NAME
    msix.parent.mkdir(parents=True)
    msix.write_text("{}", encoding="utf-8")
    monkeypatch.setenv("APPDATA", str(roaming))
    monkeypatch.setenv("LOCALAPPDATA", str(local))
    assert ic.candidate_configs() == [msix]
    monkeypatch.setenv("LOCALAPPDATA", str(tmp_path / "none"))
    assert ic.candidate_configs() == [roaming / "Claude" / ic.CONFIG_NAME]


def test_candidate_configs_claude_data_first(tmp_path, monkeypatch):
    roaming = tmp_path / "Roaming"
    local = tmp_path / "Local"
    legacy = roaming / "Claude" / ic.CONFIG_NAME
    current = local / "Claude-Data" / "claude_abc" / ic.CONFIG_NAME
    for p in (legacy, current):
        p.parent.mkdir(parents=True)
        p.write_text("{}", encoding="utf-8")
    monkeypatch.setenv("APPDATA", str(roaming))
    monkeypatch.setenv("LOCALAPPDATA", str(local))
    assert ic.candidate_configs() == [current, legacy]


def test_logical_path_maps_msix_redirect():
    p = r"C:\Users\u\AppData\Local\Packages\Claude_abc\LocalCache\Local\HealthBridge\venv\Scripts\python.exe"
    assert ic.logical_path(p) == r"C:\Users\u\AppData\Local\HealthBridge\venv\Scripts\python.exe"
    assert ic.logical_path(r"C:\Python\python.exe") == r"C:\Python\python.exe"


def test_default_home_outside_appdata(monkeypatch, tmp_path):
    import sys

    from healthbridge.config import home_dir

    monkeypatch.delenv("HEALTHBRIDGE_HOME", raising=False)
    if sys.platform == "win32":
        monkeypatch.setenv("USERPROFILE", str(tmp_path))
        assert home_dir() == tmp_path / "HealthBridge"  # %USERPROFILE%, not %LOCALAPPDATA%
    else:
        assert home_dir().name == "healthbridge"
