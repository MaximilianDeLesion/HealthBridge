import importlib.util
import sys
import threading
from pathlib import Path

import pytest

from healthbridge import tls
from healthbridge.config import load_settings
from healthbridge.db import connect_rw

PC_DIR = Path(__file__).resolve().parents[1]


def _load_fake_phone():
    spec = importlib.util.spec_from_file_location("fake_phone", PC_DIR / "tools" / "fake_phone.py")
    mod = importlib.util.module_from_spec(spec)
    sys.modules["fake_phone"] = mod
    spec.loader.exec_module(mod)
    return mod


fake_phone = _load_fake_phone()


@pytest.fixture
def home(tmp_path, monkeypatch):
    h = tmp_path / "hb_home"
    h.mkdir()
    monkeypatch.setenv("HEALTHBRIDGE_HOME", str(h))
    return h


@pytest.fixture
def settings(home):
    return load_settings(home)


@pytest.fixture
def conn(settings):
    c = connect_rw(settings.db_path)
    yield c
    c.close()


@pytest.fixture
def server(settings):
    """Receiver on 127.0.0.1:<random port> in a thread."""
    from healthbridge.receiver import make_server, write_state

    srv = make_server(settings, "127.0.0.1", 0)
    write_state(settings, "127.0.0.1", srv.server_address[1])
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    port = srv.server_address[1]
    fp = tls.fingerprint((settings.tls_dir / tls.CERT_FILE).read_bytes())
    yield srv, port, fp
    srv.shutdown()
    srv.server_close()


@pytest.fixture
def phone(server, conn):
    """A paired fake phone."""
    from healthbridge import auth

    _, port, fp = server
    p = fake_phone.Phone("127.0.0.1", port, fp)
    p.device_id = "dev-test-1"
    p.pair(auth.new_pair_key(conn), p.device_id)
    return p


def rec(rtype="steps", rid="r1", start="2026-12-01T10:00:00+03:00", end="2026-12-01T11:00:00+03:00",
        values=None, source="health_connect", **extra):
    r = {"source": source, "type": rtype, "id": rid, "start": start, "values": values if values is not None else {"count": 100}}
    if end is not None:
        r["end"] = end
    r.update(extra)
    return r


def batch(records=(), series=(), batch_id="b1", device_id="dev-test-1"):
    return {"batch_id": batch_id, "device_id": device_id, "sent_at": "2026-12-02T20:15:00+03:00",
            "records": list(records), "series": list(series)}
