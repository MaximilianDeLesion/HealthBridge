"""Pairing keys, device tokens, revocation (TZ P-3, S-2). Only hashes are stored."""

from __future__ import annotations

import hashlib
import secrets
import sqlite3

from healthbridge.db import Tx, log
from healthbridge.timeutil import now_iso, now_ms

PAIR_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"  # no 0/O, 1/I
PAIR_KEY_LEN = 8
PAIR_KEY_TTL_MS = 5 * 60 * 1000


def sha256(s: str) -> str:
    return hashlib.sha256(s.encode()).hexdigest()


def new_pair_key(conn: sqlite3.Connection, ttl_ms: int = PAIR_KEY_TTL_MS) -> str:
    key = "".join(secrets.choice(PAIR_ALPHABET) for _ in range(PAIR_KEY_LEN))
    now = now_ms()
    with Tx(conn):
        conn.execute("DELETE FROM pair_keys WHERE expires_ms < ?", (now - 24 * 3600 * 1000,))
        conn.execute(
            "INSERT INTO pair_keys (key_sha256, created_ms, expires_ms) VALUES (?, ?, ?)",
            (sha256(key), now, now + ttl_ms),
        )
        log(conn, "pair", "info", "pair_key_created", "one-time key created")
    return key


def pair_key_used(conn: sqlite3.Connection, key: str) -> str | None:
    """device_id that used this key, or None."""
    row = conn.execute("SELECT device_id FROM pair_keys WHERE key_sha256=? AND used_ms IS NOT NULL",
                       (sha256(key),)).fetchone()
    return row["device_id"] if row else None


def pair(conn: sqlite3.Connection, pair_key, device_id, device_name) -> str | None:
    """Consume a one-time key and issue a device token. None if the key is invalid."""
    if not isinstance(pair_key, str) or not isinstance(device_id, str) or not device_id or len(device_id) > 128:
        return None
    name = device_name[:128] if isinstance(device_name, str) else None
    now = now_ms()
    with Tx(conn):
        row = conn.execute(
            "SELECT key_sha256 FROM pair_keys WHERE key_sha256=? AND used_ms IS NULL AND expires_ms >= ?",
            (sha256(pair_key.strip().upper()), now),
        ).fetchone()
        if row is None:
            log(conn, "pair", "warn", "pair_key_invalid", "invalid, used or expired key", device_id=device_id)
            return None
        conn.execute("UPDATE pair_keys SET used_ms=?, device_id=? WHERE key_sha256=?",
                     (now, device_id, row["key_sha256"]))
        token = secrets.token_urlsafe(32)
        conn.execute(
            "INSERT INTO devices (device_id, name, token_sha256, paired_at) VALUES (?, ?, ?, ?)"
            " ON CONFLICT(device_id) DO UPDATE SET name=excluded.name, token_sha256=excluded.token_sha256,"
            " paired_at=excluded.paired_at, revoked_at=NULL",
            (device_id, name, sha256(token), now_iso()),
        )
        log(conn, "pair", "info", "paired", "device paired", device_id=device_id)
    return token


def device_for_token(conn: sqlite3.Connection, token: str | None) -> str | None:
    if not token:
        return None
    row = conn.execute(
        "SELECT device_id FROM devices WHERE token_sha256=? AND revoked_at IS NULL", (sha256(token),)
    ).fetchone()
    return row["device_id"] if row else None


def touch(conn: sqlite3.Connection, device_id: str) -> None:
    conn.execute("UPDATE devices SET last_seen_at=? WHERE device_id=?", (now_iso(), device_id))


def list_devices(conn: sqlite3.Connection) -> list[dict]:
    return [dict(r) for r in conn.execute(
        "SELECT device_id, name, paired_at, last_seen_at, revoked_at FROM devices ORDER BY paired_at")]


def revoke(conn: sqlite3.Connection, device_id: str | None, *, purge: bool = False) -> int:
    """Revoke one device (or all when device_id is None). purge also deletes the data it sent."""
    with Tx(conn):
        if device_id is None:
            ids = [r["device_id"] for r in conn.execute("SELECT device_id FROM devices")]
        else:
            ids = [r["device_id"] for r in conn.execute("SELECT device_id FROM devices WHERE device_id=?",
                                                       (device_id,))]
        for d in ids:
            conn.execute("UPDATE devices SET revoked_at=? WHERE device_id=? AND revoked_at IS NULL", (now_iso(), d))
            if purge:
                conn.execute("DELETE FROM records WHERE device_id=?", (d,))
                conn.execute("DELETE FROM series WHERE device_id=?", (d,))
                conn.execute("DELETE FROM batches WHERE device_id=?", (d,))
            log(conn, "revoke", "info", "device_revoked", "data purged" if purge else "", device_id=d)
    return len(ids)
