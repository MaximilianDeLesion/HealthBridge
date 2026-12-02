"""S4: mDNS announcement, tray status, pairing window QR, background receiver service."""

import base64
import errno
import time

import pytest

from healthbridge import mdns, pairwin, tray
from healthbridge.cli import pair_uri

FP = "ab" * 32


# --- mDNS ------------------------------------------------------------------------------------------
def test_txt_properties():
    p = mdns.txt_properties("DESKTOP-X", FP.upper(), "9.9.9")
    assert p == {"proto": "1", "name": "DESKTOP-X", "fp": "ab" * 8, "ver": "9.9.9"}


def test_instance_name_sanitized():
    assert mdns.instance_name("pc.home\tlan") == "pc-home-lan"
    assert mdns.instance_name("") == "HealthBridge"
    long = mdns.instance_name("Ж" * 100)
    assert len(long.encode()) <= 63


def test_service_info():
    info = mdns.service_info("Мой ПК", 8765, FP, "192.168.1.20")
    assert info.type == "_healthbridge._tcp.local."
    assert info.name == "Мой ПК._healthbridge._tcp.local."
    assert info.port == 8765
    assert info.parsed_addresses() == ["192.168.1.20"]
    assert info.properties[b"fp"] == b"abababababababab"
    assert info.properties[b"proto"] == b"1"
    assert info.server == "healthbridge-abababab.local."


class FakeZeroconf:
    instances: list = []

    def __init__(self, interfaces=None, ip_version=None):
        self.interfaces = interfaces
        self.registered = []
        self.closed = False
        FakeZeroconf.instances.append(self)

    def register_service(self, info, allow_name_change=False):
        assert allow_name_change
        self.registered.append(info)

    def unregister_service(self, info):
        self.registered.remove(info)

    def close(self):
        self.closed = True


@pytest.fixture
def fake_zc(monkeypatch):
    import zeroconf

    FakeZeroconf.instances = []
    monkeypatch.setattr(zeroconf, "Zeroconf", FakeZeroconf)
    return FakeZeroconf


def test_announcer_reannounces_on_ip_change(fake_zc):
    ips = iter(["192.168.1.20", "192.168.1.20", "10.0.0.7", None])
    a = mdns.Announcer("PC", 8765, FP, ip_provider=lambda: next(ips))
    a.refresh()
    assert a.state == "ok" and a.ip == "192.168.1.20"
    first = fake_zc.instances[0]
    assert first.interfaces == ["192.168.1.20"] and len(first.registered) == 1
    a.refresh()  # same address: nothing changes
    assert len(fake_zc.instances) == 1
    a.refresh()  # new address: old one withdrawn, new one announced
    assert first.closed and first.registered == []
    second = fake_zc.instances[1]
    assert second.registered[0].parsed_addresses() == ["10.0.0.7"]
    a.refresh()  # no network
    assert a.state == "no_network" and second.closed
    a.stop()


def test_announcer_thread_survives_errors(monkeypatch):
    import zeroconf

    def boom(*a, **k):
        raise OSError("no multicast")

    monkeypatch.setattr(zeroconf, "Zeroconf", boom)
    a = mdns.Announcer("PC", 8765, FP, ip_provider=lambda: "192.168.1.20", check_every_s=0.05).start()
    deadline = time.time() + 2
    while a.state != "error" and time.time() < deadline:
        time.sleep(0.02)
    assert a.state == "error" and a.error == "OSError"
    a.stop()


# --- tray status -----------------------------------------------------------------------------------
def test_compute_status_levels():
    now = 1_800_000_000_000
    hour = 3600_000
    assert tray.compute_status("порт занят", None, now)[0] == "error"
    level, text = tray.compute_status(None, None, now, paired=0)
    assert level == "waiting" and "Нет сопряжённого" in text
    level, text = tray.compute_status(None, None, now)
    assert level == "waiting" and "связи ещё не было" in text
    # Связь — по hello тоже: пакетов давно не было, а телефон заходил 10 минут назад.
    level, text = tray.compute_status(None, now - 5 * hour, now, last_contact_ms=now - 600_000)
    assert level == "ok" and text.startswith("Телефон на связи") and "последний пакет" in text
    level, text = tray.compute_status(None, now - 3 * hour, now, last_contact_ms=now - 2 * hour)
    assert level == "waiting" and "связь была" in text
    assert tray.compute_status(None, now - 1000, now)[0] == "ok"  # пакет — тоже связь
    _, text = tray.compute_status(None, now - 1000, now, "error")
    assert "mDNS не работает" in text


def test_hello_with_token_marks_contact(settings):
    import json
    import ssl
    import urllib.request

    from healthbridge import auth
    from healthbridge.receiver import Service

    svc = Service(settings, "127.0.0.1", 0, mdns=False)
    try:
        assert svc.phone_contact() == (0, None)
        with svc.srv.db_lock:
            key = auth.new_pair_key(svc.srv.db)
            token = auth.pair(svc.srv.db, key, "dev-1", "Phone")
            svc.srv.db.execute("UPDATE devices SET last_seen_at=NULL")
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        req = urllib.request.Request(f"https://127.0.0.1:{svc.port}/v1/hello", headers={"Authorization": f"Bearer {token}"})
        with urllib.request.urlopen(req, context=ctx, timeout=5) as r:
            assert json.loads(r.read())["paired"] is True
        paired, contact = svc.phone_contact()
        assert paired == 1 and contact is not None
    finally:
        svc.stop()


def test_describe_start_error():
    e = OSError(errno.EADDRINUSE, "in use")
    assert "порт 8765 занят" in tray.describe_start_error(e, 8765)
    assert "ValueError" in tray.describe_start_error(ValueError(), 8765)


def test_icon_image():
    img = tray.icon_image("ok")
    assert img.size == (64, 64)
    assert img.getpixel((32, 6))[:3] == tray.COLORS["ok"]


# --- pairing window ---------------------------------------------------------------------------------
def test_qr_png():
    uri = pair_uri("192.168.1.20", 8765, FP, "K7M2QX9P", "Мой ПК")
    assert uri == f"healthbridge://pair?h=192.168.1.20&p=8765&fp={FP}&k=K7M2QX9P&n=%D0%9C%D0%BE%D0%B9%20%D0%9F%D0%9A"
    png = base64.b64decode(pairwin.qr_png_base64(uri))
    assert png[:8] == b"\x89PNG\r\n\x1a\n"


def test_group_fp():
    assert pairwin.group_fp("abcd1234ef") == "abcd 1234 ef"


# --- background service ------------------------------------------------------------------------------
def test_service_serves_and_stops(settings):

    from healthbridge.receiver import Service

    svc = Service(settings, "127.0.0.1", 0, mdns=False)
    try:
        assert svc.alive() and svc.announcer is None
        assert svc.last_receive_ms() is None
        import json
        import ssl
        import urllib.request

        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        with urllib.request.urlopen(f"https://127.0.0.1:{svc.port}/v1/hello", context=ctx, timeout=5) as r:
            assert json.loads(r.read())["server"] == "healthbridge"
    finally:
        svc.stop()
    assert not svc.alive()
