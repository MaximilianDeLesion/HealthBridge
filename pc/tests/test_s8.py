"""S8: watch battery from the HealthBridge watch app (PROTOCOL.md, «Заряд часов»)."""

from conftest import batch, rec
from healthbridge.db import connect_ro
from healthbridge.queries import Queries

WATCH = {"type": "watch_battery", "source": "hb_watch", "ref": None, "unit": "pct",
         "points": [["2026-12-05T08:15:00+03:00", 64], ["2026-12-05T09:40:00+03:00", 59]]}


def test_hello_announces_watch_battery(phone):
    assert "watch_battery" in phone.hello()["features"]


def test_watch_series_accepted_and_idempotent(phone):
    r = phone.send(batch(series=[WATCH], batch_id="w1", device_id=phone.device_id))
    assert (r["accepted"], r["rejected"]) == (2, 0)
    r2 = phone.send(batch(series=[WATCH], batch_id="w2", device_id=phone.device_id))
    assert (r2["accepted"], r2["duplicates"]) == (0, 2)
    assert phone.status()["counts"]["watch_battery"] == 2


def test_hb_watch_records_also_allowed_unknown_source_still_rejected(phone):
    r = phone.send(batch([rec(rtype="note", rid="x", source="hb_watch", end=None, values={"v": 1}),
                          rec(rid="y", source="garmin")], batch_id="w3", device_id=phone.device_id))
    assert (r["accepted"], r["rejected"]) == (1, 1)


def test_mcp_lists_and_reads_watch_battery(phone, settings):
    phone.send(batch(series=[WATCH], batch_id="w4", device_id=phone.device_id))
    ro = connect_ro(settings.db_path)
    try:
        q = Queries(ro, settings)
        types = {t["type"]: t for t in q.list_data_types()["types"]}
        assert types["watch_battery"]["kind"] == "series" and types["watch_battery"]["unit"] == "pct"
        assert types["watch_battery"]["sources"] == ["hb_watch"]
        s = q.get_series("watch_battery", "2026-12-05", "2026-12-05", step_sec=60)
        assert s["count"] == 2
        assert [p[1] for p in s["points"]] == [64, 59]
    finally:
        ro.close()
