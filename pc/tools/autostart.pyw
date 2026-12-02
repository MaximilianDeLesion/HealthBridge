"""Autostart launcher for the HealthBridge tray (TZ P-1). Only the standard library.

`hb.ps1 install-autostart` copies this file to %LOCALAPPDATA%\\HealthBridge\\autostart.pyw and puts a shortcut
into the Startup folder: <venv>\\Scripts\\pythonw.exe autostart.pyw "<repo>\\pc".

The code of the package lives in the repository on Google Drive, which is mounted some time after logon.
The venv's editable install skips a path that does not exist yet, so this launcher waits for the folder,
puts pc\\src on sys.path itself and starts the tray in the same process.
"""

import datetime
import os
import sys
import time
from pathlib import Path

WAIT_S = 15 * 60
LOG = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "HealthBridge" / "autostart.log"


def note(text: str) -> None:
    try:
        LOG.parent.mkdir(parents=True, exist_ok=True)
        with LOG.open("a", encoding="utf-8") as f:
            f.write(f"{datetime.datetime.now():%Y-%m-%d %H:%M:%S} {text}\n")
    except OSError:
        pass


def main() -> int:
    if len(sys.argv) < 2:
        note("no pc folder given")
        return 2
    pc = Path(sys.argv[1])
    marker = pc / "src" / "healthbridge" / "__init__.py"
    deadline = time.time() + WAIT_S
    while not marker.exists():
        if time.time() > deadline:
            note(f"pc folder not available after {WAIT_S} s: {pc}")
            return 1
        time.sleep(5)
    sys.path.insert(0, str(pc / "src"))
    try:
        from healthbridge.cli import main as hb_main

        return int(hb_main(["tray"]) or 0)
    except Exception as exc:  # noqa: BLE001
        note(f"tray failed: {type(exc).__name__}: {exc}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
