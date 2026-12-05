"""Peer configuration and durable public-room history for Hermes Mesh."""

from hashlib import sha256
import hmac
import re
import json
import sqlite3
import time
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4
from urllib.request import HTTPRedirectHandler, Request, build_opener


HISTORY_PAGE_BYTES = 512_000


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def mesh_config(path):
    config = json.loads(Path(path).read_text(encoding="utf-8-sig"))
    node = config["node"]
    peers = config["peers"]
    tokens = set()
    if not isinstance(node, str) or not node or node in peers:
        raise ValueError("Configure a unique local node name")
    for peer in peers.values():
        token = peer["token"]
        if len(token) < 32 or token in tokens or not token.isascii():
            raise ValueError("Use a distinct random token of at least 32 ASCII characters per peer")
        tokens.add(token)
        for field, schemes in (("http", ("http", "https")), ("ws", ("ws", "wss"))):
            parts = urlsplit(peer[field])
            if parts.scheme not in schemes or not parts.hostname or parts.username or parts.password:
                raise ValueError(f"Invalid peer {field} URL")
    participants = config.get("participants", {})
    if not isinstance(participants, dict):
        raise ValueError("Configure participant names and SHA-256 credential digests")
    identities = {}
    for name, digest in participants.items():
        key = name.casefold()
        if not name or name != name.strip() or len(name) > 80 or key in identities:
            raise ValueError("Participant names must be unique")
        if not isinstance(digest, str) or not re.fullmatch("[a-f0-9]{64}", digest):
            raise ValueError("Use a lowercase SHA-256 digest for every participant")
        if digest in identities.values():
            raise ValueError("Use a distinct credential for every participant")
        identities[key] = digest
    return node, peers, identities


def matches_identity(digest, credential):
    return (isinstance(credential, str) and 32 <= len(credential) <= 256
            and hmac.compare_digest(digest, sha256(credential.encode()).hexdigest()))


def request_peer(peer, path, payload=None):
    data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode()
    request = Request(peer["http"].rstrip("/") + path, data, {
        "Authorization": "Bearer " + peer["token"],
        "Content-Type": "application/json",
    })
    with build_opener(NoRedirect).open(request, timeout=3) as response:
        return json.loads(response.read(8_000_000))


def authorized_peer(peers, authorization):
    return next((name for name, peer in peers.items()
                 if hmac.compare_digest(("Bearer " + peer["token"]).encode(),
                                        authorization.encode())), None)


class Journal:
    def __init__(self, path, capacity=1000):
        self.path = path
        self.capacity = capacity
        self.db = sqlite3.connect(path, check_same_thread=False)
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("CREATE TABLE IF NOT EXISTS room "
                        "(id TEXT PRIMARY KEY, ts INTEGER NOT NULL, payload TEXT NOT NULL)")
        self.db.execute("CREATE TABLE IF NOT EXISTS relay (seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT UNIQUE)")
        self.db.execute("CREATE TABLE IF NOT EXISTS mesh_state (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        self.db.execute("CREATE TABLE IF NOT EXISTS seen (id TEXT PRIMARY KEY, received INTEGER NOT NULL)")
        self.db.execute("CREATE INDEX IF NOT EXISTS seen_received ON seen(received)")
        with self.db:
            if self.load_state("journal_id") is None:
                self.db.execute("INSERT OR IGNORE INTO relay(id) SELECT id FROM room ORDER BY ts, id")
                self.save_state("journal_id", str(uuid4()))
            self.db.execute("INSERT OR IGNORE INTO seen SELECT id, ? FROM room", (int(time.time()),))

    def load_state(self, key):
        row = self.db.execute("SELECT value FROM mesh_state WHERE key = ?", (key,)).fetchone()
        return json.loads(row[0]) if row else None

    def save_state(self, key, value):
        self.db.execute("INSERT OR REPLACE INTO mesh_state VALUES (?, ?)", (key, json.dumps(value)))

    def peer_page(self, after, epoch, limit=200):
        current_epoch = self.load_state("journal_id")
        floor, tail = self.db.execute("SELECT MIN(seq), MAX(seq) FROM relay").fetchone()
        reset = bool(epoch and epoch != current_epoch)
        if reset:
            after = 0
        rows = self.db.execute(
            "SELECT seq, payload FROM relay JOIN room USING(id) WHERE seq > ? ORDER BY seq LIMIT ?",
            (after, limit + 1),
        ).fetchall()
        messages = []
        cursor = after
        byte_count = 0
        for seq, payload in rows[:limit]:
            size = len(payload.encode())
            if messages and byte_count + size > HISTORY_PAGE_BYTES:
                break
            messages.append(json.loads(payload))
            byte_count += size
            cursor = seq
        return {"messages": messages, "cursor": cursor, "epoch": current_epoch,
                "more": len(messages) < len(rows), "remaining": max(0, (tail or cursor) - cursor),
                "gap": reset or (floor is not None and after < floor - 1)}

    def add(self, message):
        with self.db:
            return self._add(message)

    def apply_peer_page(self, events, key, state):
        with self.db:
            added = [event for event in events if self._add(event)]
            if state is not None:
                self.save_state(key, state)
            return added

    def _add(self, message):
        result = self.db.execute("INSERT OR IGNORE INTO seen VALUES (?, ?)",
                                 (message["id"], int(time.time())))
        if result.rowcount != 1:
            return False
        self.db.execute("INSERT INTO room VALUES (?, ?, ?)",
                        (message["id"], message["ts"], json.dumps(message, ensure_ascii=False)))
        self.db.execute("INSERT INTO relay(id) VALUES (?)", (message["id"],))
        cutoff = self.db.execute(
            "SELECT seq FROM relay ORDER BY seq DESC LIMIT 1 OFFSET ?", (self.capacity,)
        ).fetchone()
        if cutoff:
            self.db.execute("DELETE FROM room WHERE id IN (SELECT id FROM relay WHERE seq <= ?)", cutoff)
            self.db.execute("DELETE FROM relay WHERE seq <= ?", cutoff)
        self.db.execute("DELETE FROM seen WHERE received < ? AND id NOT IN (SELECT id FROM room)",
                        (int(time.time()) - 30 * 86400,))
        return True

    def snapshot(self, limit=200):
        rows = self.db.execute("SELECT payload FROM room ORDER BY ts DESC, id DESC LIMIT ?", (limit,))
        return [json.loads(row[0]) for row in reversed(rows.fetchall())]


def public_event(message):
    return (isinstance(message, dict) and message.get("target") in ("@all", "@room")
            and not message.get("direct") and message.get("contextMode") != "AGENT_DM"
            and message.get("type") in ("chat", "reply")
            and isinstance(message.get("id"), str) and 0 < len(message["id"]) <= 160
            and isinstance(message.get("body"), str) and 0 < len(message["body"]) <= 8192
            and isinstance(message.get("sender"), str) and 0 < len(message["sender"]) <= 80
            and type(message.get("ts")) is int and 0 < message["ts"] <= time.time() + 300)
