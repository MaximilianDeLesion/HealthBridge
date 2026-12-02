"""Tray icon (TZ P-1): the receiver and mDNS run in the background, the icon shows the status.

Menu: status line, «Сопрячь телефон…» (QR window), «Открыть журнал», «Выход». Started at Windows logon by the
shortcut that `pc\\tools\\hb.ps1 install-autostart` creates. pystray is imported lazily: tests and Linux CI
only use the pure functions below.
"""

from __future__ import annotations

import datetime as dt
import errno
import logging
import os
import subprocess
import sys
import threading
import time

from healthbridge.config import Settings

logger = logging.getLogger("healthbridge.tray")
# The phone connects on Wi-Fi and every 15 min at home (WorkManager may postpone it) — 45 min without contact → yellow.
CONTACT_STALE_MS = 45 * 60 * 1000
REFRESH_S = 5
COLORS = {"ok": (46, 157, 79), "waiting": (224, 161, 0), "error": (208, 58, 47)}
MUTEX_NAME = "Local\\HealthBridgeTray"


def _fmt_local(ms: int) -> str:
    return dt.datetime.fromtimestamp(ms / 1000).strftime("%d.%m %H:%M")


def compute_status(error: str | None, last_receive_ms: int | None, now_ms: int,
                   mdns_state: str | None = None, *, paired: int = 1,
                   last_contact_ms: int | None = None) -> tuple[str, str]:
    """(level, text): level is ok | waiting | error. Text has no health values, only times.

    ok — the receiver works and the paired phone was in touch within CONTACT_STALE_MS; waiting — no paired phone
    or no contact for longer; error — the receiver does not work.
    """
    if error:
        return "error", f"Ошибка: {error}"
    packet = f"; последний пакет {_fmt_local(last_receive_ms)}" if last_receive_ms else "; пакетов ещё не было"
    contact = max(t for t in (last_contact_ms, last_receive_ms, 0) if t is not None) or None
    if paired == 0:
        level, text = "waiting", "Нет сопряжённого телефона — «Сопрячь телефон…»"
    elif contact is None:
        level, text = "waiting", "Ждёт телефон: связи ещё не было" + packet
    elif now_ms - contact > CONTACT_STALE_MS:
        level, text = "waiting", f"Ждёт телефон: связь была {_fmt_local(contact)}" + packet
    else:
        level, text = "ok", f"Телефон на связи {_fmt_local(contact)}" + packet
    if mdns_state == "error":
        text += "; mDNS не работает"
    elif mdns_state == "no_network":
        text += "; нет локальной сети"
    return level, text


def describe_start_error(exc: BaseException, port: int) -> str:
    win_in_use = getattr(exc, "winerror", None) == 10048
    if isinstance(exc, OSError) and (win_in_use or exc.errno == errno.EADDRINUSE):
        return f"порт {port} занят — уже запущен другой приёмник (окно hb.ps1 receiver?)"
    return f"приёмник не запустился ({type(exc).__name__})"


def icon_image(level: str, size: int = 64):
    from PIL import Image, ImageDraw, ImageFont

    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.ellipse((2, 2, size - 3, size - 3), fill=COLORS.get(level, COLORS["error"]) + (255,))
    try:
        font = ImageFont.load_default(size=int(size * 0.62))
    except TypeError:  # Pillow < 10.1
        font = ImageFont.load_default()
    d.text((size / 2, size / 2), "H", fill=(255, 255, 255, 255), font=font, anchor="mm")
    return img


def _single_instance() -> bool:
    """False if another tray already runs (named mutex, Windows only)."""
    if sys.platform != "win32":
        return True
    import ctypes

    kernel32 = ctypes.windll.kernel32
    handle = kernel32.CreateMutexW(None, False, MUTEX_NAME)
    if not handle:
        return True
    if kernel32.GetLastError() == 183:  # ERROR_ALREADY_EXISTS
        kernel32.CloseHandle(handle)
        return False
    _single_instance.handle = handle  # keep it for the life of the process
    return True


def _open(path) -> None:
    if sys.platform == "win32":
        os.startfile(str(path))  # noqa: S606
    else:
        subprocess.Popen(["xdg-open", str(path)])


def run(settings: Settings) -> int:
    from healthbridge.receiver import Service, setup_logging

    setup_logging(settings)
    if not _single_instance():
        logger.info("tray already running, exiting")
        return 0
    try:
        import pystray
    except ImportError:
        logger.error("pystray is not installed (Windows only); use `healthbridge receiver`")
        print("Иконка в трее работает только в Windows; запустите healthbridge receiver.", file=sys.stderr)
        return 1

    svc: Service | None = None
    start_error: str | None = None
    try:
        svc = Service(settings)
    except Exception as exc:  # noqa: BLE001
        start_error = describe_start_error(exc, settings.port)
        logger.error("receiver failed to start: %s", exc)

    state = {"level": "", "text": "Запуск…"}
    stop = threading.Event()

    def current() -> tuple[str, str]:
        err = start_error
        if svc is not None and not svc.alive():
            err = "приёмник остановился — см. журнал"
        last = contact = None
        paired = 0
        if svc is not None and err is None:
            try:
                last = svc.last_receive_ms()
                paired, contact = svc.phone_contact()
            except Exception:  # noqa: BLE001
                err = "нет доступа к базе — см. журнал"
        mdns = svc.announcer.state if svc is not None and svc.announcer is not None else None
        return compute_status(err, last, int(time.time() * 1000), mdns, paired=paired, last_contact_ms=contact)

    def on_pair(icon, item) -> None:
        flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        subprocess.Popen([sys.executable, "-m", "healthbridge", "pair", "--window"], creationflags=flags)

    def on_log(icon, item) -> None:
        log = settings.log_dir / "receiver.log"
        _open(log if log.exists() else settings.log_dir)

    def on_exit(icon, item) -> None:
        stop.set()
        icon.stop()

    menu = pystray.Menu(
        pystray.MenuItem(lambda item: state["text"], None, enabled=False),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem("Сопрячь телефон…", on_pair, enabled=lambda item: svc is not None and svc.alive()),
        pystray.MenuItem("Открыть журнал", on_log),
        pystray.MenuItem("Выход", on_exit),
    )
    icon = pystray.Icon("healthbridge", icon_image("waiting"), "HealthBridge", menu)

    def refresh(icon) -> None:
        icon.visible = True
        while not stop.is_set():
            level, text = current()
            if (level, text) != (state["level"], state["text"]):
                state["level"], state["text"] = level, text
                icon.icon = icon_image(level)
                icon.title = f"HealthBridge — {text}"[:127]
                icon.update_menu()
            stop.wait(REFRESH_S)

    try:
        icon.run(setup=refresh)
    finally:
        stop.set()
        if svc is not None:
            svc.stop()
    return 0
