"""In-memory sliding-window limits for server mode (PROTOCOL.md, «Сервер на VPS»). Counts only, no values."""

from __future__ import annotations

import math
import threading
import time
from collections import deque


class Window:
    """At most `limit` events per `period` seconds per key (key None = one global counter)."""

    def __init__(self, limit: int, period: float, clock=time.monotonic):
        self.limit, self.period, self.clock = limit, period, clock
        self._events: dict[str | None, deque] = {}
        self._lock = threading.Lock()

    def _prune(self, key, now: float) -> deque:
        q = self._events.setdefault(key, deque())
        while q and q[0] <= now - self.period:
            q.popleft()
        return q

    def retry_after(self, key=None) -> int:
        """0 — allowed now; otherwise seconds until the oldest event leaves the window."""
        with self._lock:
            now = self.clock()
            q = self._prune(key, now)
            if len(q) < self.limit:
                return 0
            return max(1, math.ceil(q[0] + self.period - now))

    def hit(self, key=None) -> None:
        with self._lock:
            now = self.clock()
            self._prune(key, now).append(now)
            if len(self._events) > 10000:  # many distinct addresses: drop the stale ones
                for k in [k for k, q in self._events.items() if not q or q[-1] <= now - self.period]:
                    self._events.pop(k, None)

    def try_hit(self, key=None) -> int:
        """Count an attempt if allowed; returns 0, or seconds to wait (the attempt is not counted)."""
        with self._lock:
            now = self.clock()
            q = self._prune(key, now)
            if len(q) >= self.limit:
                return max(1, math.ceil(q[0] + self.period - now))
            q.append(now)
            return 0


class Blocker:
    """After `limit` failures in `period` seconds from a key, block the key for `block` seconds."""

    def __init__(self, limit: int, period: float, block: float, clock=time.monotonic):
        self.window = Window(limit, period, clock)
        self.block, self.clock = block, clock
        self._until: dict[str, float] = {}
        self._lock = threading.Lock()

    def blocked(self, key: str) -> int:
        with self._lock:
            until = self._until.get(key)
            if until is None:
                return 0
            left = until - self.clock()
            if left <= 0:
                self._until.pop(key, None)
                return 0
            return max(1, math.ceil(left))

    def fail(self, key: str) -> bool:
        """Record a failure; True when the key has just become blocked."""
        self.window.hit(key)
        if self.window.retry_after(key):
            with self._lock:
                self._until[key] = self.clock() + self.block
            return True
        return False


class ServerLimits:
    """Receiver limits in server mode: pairing 5/min per address and 20/h in all; 10 bad tokens in 10 min → 10 min block."""

    def __init__(self, clock=time.monotonic):
        self.pair_per_ip = Window(5, 60, clock)
        self.pair_total = Window(20, 3600, clock)
        self.bad_tokens = Blocker(10, 600, 600, clock)

    def pair_attempt(self, ip: str) -> int:
        wait = self.pair_per_ip.retry_after(ip) or self.pair_total.retry_after(None)
        if wait:
            return wait
        self.pair_per_ip.hit(ip)
        self.pair_total.hit(None)
        return 0
