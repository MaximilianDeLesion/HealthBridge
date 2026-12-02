"""mDNS announcement of the receiver (TZ P-2, docs/PROTOCOL.md "Поиск ПК (mDNS)").

One IPv4 address is announced: the one of the interface with the default route (virtual adapters such as
WSL/Hyper-V are left out). A background thread re-checks it and re-announces when it changes.
"""

from __future__ import annotations

import logging
import re
import socket
import threading
from typing import Callable

from healthbridge import PROTO, __version__, netutil

logger = logging.getLogger("healthbridge.mdns")
SERVICE_TYPE = "_healthbridge._tcp.local."
FP_PREFIX_LEN = 16
CHECK_EVERY_S = 30


def instance_name(name: str) -> str:
    """Instance label: the PC name without dots/control chars, at most 63 bytes of UTF-8."""
    label = re.sub(r"[\x00-\x1f.]", "-", name).strip() or "HealthBridge"
    while len(label.encode("utf-8")) > 63:
        label = label[:-1]
    return label


def txt_properties(name: str, fp: str, version: str = __version__) -> dict[str, str]:
    return {"proto": str(PROTO), "name": name, "fp": fp[:FP_PREFIX_LEN].lower(), "ver": version}


def service_info(name: str, port: int, fp: str, ip: str, version: str = __version__):
    from zeroconf import ServiceInfo

    return ServiceInfo(
        SERVICE_TYPE,
        f"{instance_name(name)}.{SERVICE_TYPE}",
        addresses=[socket.inet_aton(ip)],
        port=port,
        properties=txt_properties(name, fp, version),
        # Own host name: Windows answers mDNS for its computer name itself, a second owner would conflict.
        server=f"healthbridge-{fp[:8].lower()}.local.",
    )


class Announcer:
    """Keeps the service announced on the current LAN address. state: starting | ok | no_network | error."""

    def __init__(self, name: str, port: int, fp: str, ip_provider: Callable[[], str | None] = netutil.primary_lan_ip,
                 check_every_s: float = CHECK_EVERY_S):
        self.name, self.port, self.fp = name, port, fp
        self._ip_provider = ip_provider
        self._check_every = check_every_s
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._zc = None
        self._info = None
        self.ip: str | None = None
        self.state = "starting"
        self.error: str | None = None

    def start(self) -> "Announcer":
        self._thread = threading.Thread(target=self._loop, name="mdns", daemon=True)
        self._thread.start()
        return self

    def stop(self) -> None:
        self._stop.set()
        if self._thread:
            self._thread.join(timeout=5)
        self._unregister()

    def _loop(self) -> None:
        while not self._stop.is_set():
            try:
                self.refresh()
            except Exception as exc:  # noqa: BLE001 — keep the receiver alive whatever mDNS does
                self.state, self.error = "error", type(exc).__name__
                logger.warning("mDNS announce failed: %s", exc)
                self._unregister()
                self.ip = None
            self._stop.wait(self._check_every)

    def refresh(self) -> None:
        ip = self._ip_provider()
        if ip == self.ip and self._zc is not None:
            return
        self._unregister()
        self.ip = ip
        if ip is None:
            self.state, self.error = "no_network", None
            logger.info("mDNS: no LAN address, not announcing")
            return
        from zeroconf import IPVersion, Zeroconf

        zc = Zeroconf(interfaces=[ip], ip_version=IPVersion.V4Only)
        info = service_info(self.name, self.port, self.fp, ip)
        try:
            zc.register_service(info, allow_name_change=True)
        except Exception:
            zc.close()
            raise
        self._zc, self._info = zc, info
        self.state, self.error = "ok", None
        logger.info("mDNS: announced %s on %s:%s", info.name, ip, self.port)

    def _unregister(self) -> None:
        zc, info = self._zc, self._info
        self._zc = self._info = None
        if zc is None:
            return
        try:
            if info is not None:
                zc.unregister_service(info)
        except Exception:  # noqa: BLE001
            pass
        finally:
            zc.close()
