"""MCP server for Claude: stdio (Claude Desktop, local services) and Streamable HTTP (mcp_http.py, S10).
Read-only: no tool writes or deletes health data (TZ S-5)."""

import functools
import inspect
import json
from collections.abc import Callable
from typing import Annotated, Any, Literal

from mcp.server.mcpserver import MCPServer
from mcp.types import ToolAnnotations
from pydantic import Field

from healthbridge import __version__
from healthbridge.config import Settings, load_settings
from healthbridge.db import connect_ro
from healthbridge.queries import Queries, QueryError
from healthbridge.timeutil import now_iso

INSTRUCTIONS = (
    "Health data from the user's Samsung Health (via phone -> PC). Read-only. "
    "Start with list_data_types or sync_status. Times are ISO 8601; from/to accept YYYY-MM-DD "
    "(local day) or a datetime. Units are in field names (distance_m, duration_s, avg_hr_bpm). "
    "Every list is capped (default 200 items) and long series are downsampled. "
    "Sources: samsung_sdk (phone, main), health_connect (other apps), samsung_export (the Samsung Health "
    "archive imported on the PC: stress, HRV, respiratory rate, resting heart rate and older history; "
    "where the SDK has data the archive is hidden)."
)
RO = ToolAnnotations(readOnlyHint=True, destructiveHint=False, idempotentHint=True, openWorldHint=False)

From = Annotated[str | None, Field(alias="from", description="Start: YYYY-MM-DD or ISO 8601 datetime")]
To = Annotated[str | None, Field(description="End (inclusive day for YYYY-MM-DD): YYYY-MM-DD or ISO 8601 datetime")]
Limit = Annotated[int | None, Field(description="Max items (capped by the PC setting, default 200)")]


def _python_kwargs(fn):
    """MCP SDK passes arguments by alias ("from"); map them back to Python names ("from_")."""
    sig = inspect.signature(fn)

    @functools.wraps(fn)
    def wrapper(**kwargs):
        if "from" in kwargs:
            kwargs["from_"] = kwargs.pop("from")
        return fn(**kwargs)

    wrapper.__signature__ = sig
    return wrapper


def _dump(obj) -> str:
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))


def build_server(settings: Settings | None = None, *, on_call: Callable[[str], None] | None = None,
                 **server_kwargs: Any) -> MCPServer:
    """on_call(tool) runs before each tool (the HTTP server journals the call); server_kwargs go to MCPServer
    (auth settings and the OAuth provider for Streamable HTTP)."""
    settings = settings or load_settings()
    server = MCPServer(name="healthbridge", version=__version__, instructions=INSTRUCTIONS, **server_kwargs)

    def run(fn_name: str, *args) -> str:
        if on_call is not None:
            try:
                on_call(fn_name)
            except Exception:  # noqa: BLE001 — the journal must never break an answer
                pass
        try:
            settings.mcp_state_path.write_text(_dump({"last_call_at": now_iso(), "tool": fn_name}), encoding="utf-8")
        except OSError:
            pass
        if not settings.db_path.exists():
            return _dump({"error": "no_data", "message": "No data received yet: pair the phone and run a sync."})
        conn = connect_ro(settings.db_path)
        try:
            return _dump(getattr(Queries(conn, settings), fn_name)(*args))
        except QueryError as exc:
            return _dump({"error": "bad_request", "message": str(exc)})
        finally:
            conn.close()

    @server.tool(annotations=RO, structured_output=False)
    def list_data_types() -> str:
        """Which data types exist, how many records/points each has and for which period."""
        return run("list_data_types")

    @server.tool(annotations=RO, structured_output=False)
    @_python_kwargs
    def get_records(
        type: Annotated[str, Field(description="Data type, e.g. steps, sleep_session, stress, heart_rate_variability, "
                                          "respiratory_rate, resting_heart_rate (see list_data_types)")],
        from_: From = None,
        to: To = None,
        limit: Limit = None,
    ) -> str:
        """Records of one type for a period (steps, weight, blood pressure, sleep, stress score, HRV rmssd_ms/sdnn_ms,
        respiratory rate, resting heart rate and others). Latest first if capped."""
        return run("get_records", type, from_, to, limit)

    @server.tool(annotations=RO, structured_output=False)
    @_python_kwargs
    def get_workouts(
        from_: From = None,
        to: To = None,
        sport: Annotated[str | None, Field(description="Filter by sport, substring match (e.g. swim, running)")] = None,
        limit: Limit = None,
    ) -> str:
        """Workouts: id, sport, date, duration, distance, avg/max heart rate, calories; swimming: pace per 100 m,
        pool length and number of lengths (laps_count). Use get_workout for the lengths."""
        return run("get_workouts", from_, to, sport, limit)

    @server.tool(annotations=RO, structured_output=False)
    def get_workout(id: Annotated[str, Field(description="Workout id from get_workouts")]) -> str:
        """Full workout: totals, laps and segments. Pool swims: laps = pool lengths (duration_s, strokes, stroke
        style, pace_s_per_100m) and swim_summary (pool length, lengths, by_stroke totals, rest_s)."""
        return run("get_workout", id)

    @server.tool(annotations=RO, structured_output=False)
    @_python_kwargs
    def get_series(
        type: Annotated[str, Field(description="Series type, e.g. heart_rate, stress_bins, hrv_rmssd, hrv_sdnn, "
                                          "respiratory_rate_bins, watch_battery (Galaxy Watch charge, %) "
                                          "(see list_data_types)")],
        from_: From = None,
        to: To = None,
        step_sec: Annotated[int | None, Field(description="Bucket size in seconds; raised automatically if needed")] = None,
    ) -> str:
        """Sample series (heart rate etc.) downsampled to buckets: [t, avg, min, max, n]. Default: last 24 h of data."""
        return run("get_series", type, from_, to, step_sec)

    @server.tool(annotations=RO, structured_output=False)
    def get_daily_summary(date: Annotated[str | None, Field(description="YYYY-MM-DD, default today")] = None) -> str:
        """Day summary: steps, distance, active energy, sleep and sleep score, Energy score, resting heart rate,
        stress, HRV (rmssd), respiratory rate, heart rate, weight, workouts."""
        return run("get_daily_summary", date)

    @server.tool(annotations=RO, structured_output=False)
    @_python_kwargs
    def get_period_summary(
        from_: From = None,
        to: To = None,
        group_by: Annotated[Literal["week", "month"], Field(description="week or month")] = "week",
    ) -> str:
        """Totals and averages per week or month: steps, workouts, sleep, resting heart rate, stress, HRV,
        respiratory rate, weight."""
        return run("get_period_summary", from_, to, group_by)

    @server.tool(annotations=RO, structured_output=False)
    def sync_status() -> str:
        """Last sync time, last archive import, record counts per type, receiver status, paired devices,
        recent problems."""
        return run("sync_status")

    return server


def main() -> int:
    build_server().run("stdio")
    return 0
