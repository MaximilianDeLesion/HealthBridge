"""ISO 8601 helpers. Protocol times always carry a UTC offset."""

from __future__ import annotations

from datetime import date, datetime, time, timedelta, timezone


class TimeError(ValueError):
    pass


def parse_iso(value) -> datetime:
    """Parse a protocol timestamp; offset is mandatory."""
    if not isinstance(value, str) or not value:
        raise TimeError("time must be an ISO 8601 string")
    s = value.strip()
    if s.endswith(("Z", "z")):
        s = s[:-1] + "+00:00"
    try:
        dt = datetime.fromisoformat(s)
    except ValueError:
        raise TimeError("time is not ISO 8601") from None
    if dt.tzinfo is None or dt.utcoffset() is None:
        raise TimeError("time without UTC offset")
    return dt


def to_ms(dt: datetime) -> int:
    return int(round(dt.timestamp() * 1000))


def ms_to_iso(ms: int | None, tz=None) -> str | None:
    """UTC ms -> ISO string in local time (or given tz), seconds precision."""
    if ms is None:
        return None
    dt = datetime.fromtimestamp(ms / 1000, tz=timezone.utc).astimezone(tz)
    return dt.isoformat(timespec="seconds")


def now_iso() -> str:
    return datetime.now().astimezone().isoformat(timespec="seconds")


def now_ms() -> int:
    return to_ms(datetime.now(timezone.utc))


def local_tz():
    return datetime.now().astimezone().tzinfo


def parse_date(value: str) -> date:
    try:
        return date.fromisoformat(value.strip())
    except (AttributeError, ValueError):
        raise TimeError(f"bad date: {value!r} (expected YYYY-MM-DD)") from None


def day_bounds_ms(d: date, tz=None) -> tuple[int, int]:
    tz = tz or local_tz()
    start = datetime.combine(d, time.min).replace(tzinfo=tz)
    # recompute tz for DST correctness on the given day
    start = start.astimezone(tz)
    end = start + timedelta(days=1)
    return to_ms(start), to_ms(end)


def parse_bound(value: str | None, *, end: bool = False) -> int | None:
    """Query bound for MCP tools: date (local day), or datetime (local if no offset)."""
    if value is None or value == "":
        return None
    s = value.strip()
    if len(s) == 10:
        d = parse_date(s)
        lo, hi = day_bounds_ms(d)
        return hi if end else lo
    if s.endswith(("Z", "z")):
        s = s[:-1] + "+00:00"
    try:
        dt = datetime.fromisoformat(s)
    except ValueError:
        raise TimeError(f"bad time: {value!r} (expected YYYY-MM-DD or ISO 8601)") from None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=local_tz())
    return to_ms(dt)
