"""End to end: fake phone -> HTTPS receiver -> SQLite -> MCP server (stdio subprocess)."""

import asyncio
import json
import os
import sys

from conftest import fake_phone
from healthbridge import auth, tls
from healthbridge.cli import pair_uri


def _mcp_calls(home, calls):
    from mcp import Client
    from mcp.client.stdio import StdioServerParameters

    params = StdioServerParameters(command=sys.executable, args=["-m", "healthbridge", "mcp"],
                                   env={"HEALTHBRIDGE_HOME": str(home), "PYTHONIOENCODING": "utf-8"})

    async def go():
        out = {}
        async with Client(params) as client:
            tools = await client.list_tools()
            out["_tools"] = sorted(t.name for t in tools.tools)
            for name, args in calls:
                res = await client.call_tool(name, args)
                assert not res.is_error, res
                out[name] = json.loads(res.content[0].text)
        return out

    return asyncio.run(go())


def test_phone_to_receiver_to_mcp(server, conn, settings, tmp_path):
    _, port, fp = server
    uri = pair_uri("127.0.0.1", port, fp, auth.new_pair_key(conn), "TEST-PC")
    lines = []
    summary = fake_phone.run(fake_phone.parse_pair_uri(uri), tmp_path / "phone.json", repeat=2,
                             new_batch_id=True, days=3, out=lines.append, profile="hc")

    first, second = summary["records"]
    assert first["accepted"] > 0 and first["rejected"] == 0
    assert second == first  # same batch_id -> same answer
    again = summary["new_batch_id"]
    assert again["accepted"] == 0 and again["duplicates"] == first["accepted"]  # same records -> no duplicates
    s1, s2 = summary["series"]
    assert s1["accepted"] > 4000 and s2 == s1

    n_records = conn.execute("SELECT COUNT(*) FROM records").fetchone()[0]
    n_points = conn.execute("SELECT COUNT(*) FROM series").fetchone()[0]
    assert n_records == first["accepted"]
    assert n_points == s1["accepted"]
    assert conn.execute("SELECT COUNT(*) FROM workouts").fetchone()[0] == 3

    # the simulator remembers its token: a second run does not need a pair key
    pair = fake_phone.parse_pair_uri(uri)
    pair["key"] = None
    fake_phone.run(pair, tmp_path / "phone.json", repeat=1, days=3, out=lines.append, profile="hc")
    assert conn.execute("SELECT COUNT(*) FROM records").fetchone()[0] == n_records

    res = _mcp_calls(settings.home, [
        ("sync_status", {}),
        ("get_records", {"type": "steps", "limit": 5}),
        ("get_workouts", {"sport": "swim"}),
        ("get_series", {"type": "heart_rate"}),
        ("list_data_types", {}),
    ])
    assert res["_tools"] == sorted(["list_data_types", "get_records", "get_workouts", "get_workout", "get_series",
                                    "get_daily_summary", "get_period_summary", "sync_status"])
    st = res["sync_status"]
    assert st["receiver"] == "running"
    assert st["counts"]["steps"] == 45 and st["counts"]["heart_rate"] == n_points
    assert res["get_records"]["count"] == 5 and res["get_records"]["truncated"] is True
    assert len(res["get_workouts"]["workouts"]) == 2
    assert res["get_series"]["count"] <= 200
    assert settings.mcp_state_path.exists()
    assert tls.fingerprint((settings.tls_dir / tls.CERT_FILE).read_bytes()) == fp
    assert os.path.exists(settings.db_path)
