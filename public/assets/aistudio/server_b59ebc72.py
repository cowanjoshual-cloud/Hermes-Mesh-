#!/usr/bin/env python3
"""Serve the private Hermes Mesh room and route requests to its bridges."""

import argparse
import asyncio
import hashlib
import hmac
import json
import logging
import os
import re
import shutil
import sqlite3
import threading
import time
from collections import Counter, deque
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from uuid import uuid4

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

LOG = logging.getLogger("hermes-mesh")
ASSETS = Path(__file__).resolve().parent
HISTORY_LIMIT = 200
MESSAGE_LIMIT = 8000
SYNC_PAGE = 16
MAX_HANDOFFS = 6
SYNTHESIS_GRACE = 18
GROUP_TARGETS = {"@all", "@room", "@agents"}


class History:
    def __init__(self, path):
        self.lock = threading.Lock()
        self.db = None
        self.messages = deque(maxlen=HISTORY_LIMIT)
        self.room_id = uuid4().hex
        self.last_sequence = 0
        if path:
            path.parent.mkdir(parents=True, exist_ok=True)
            self.db = sqlite3.connect(path)
            with self.db:
                self.db.execute("CREATE TABLE IF NOT EXISTS messages (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
                self.db.execute("CREATE TABLE IF NOT EXISTS room_metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                self.db.execute("INSERT OR IGNORE INTO room_metadata VALUES ('room_id', ?)", (self.room_id,))
            self.room_id = self.db.execute("SELECT value FROM room_metadata WHERE key='room_id'").fetchone()[0]
            recent = self.db.execute(
                "SELECT rowid, payload FROM messages ORDER BY rowid DESC LIMIT ?", (HISTORY_LIMIT,),
            ).fetchall()
            for sequence, payload in reversed(recent):
                self.messages.append({**json.loads(payload), "sequence": sequence})
                self.last_sequence = sequence
            pending = self.db.execute(
                "SELECT messages.id, delivery.key FROM messages, "
                "json_each(messages.payload, '$.delivery') AS delivery WHERE delivery.value = 'waiting'"
            ).fetchall()
            for message_id, agent in pending:
                self.set_delivery(message_id, agent, "interrupted")

    def snapshot(self):
        with self.lock:
            return list(self.messages)

    def save(self, *messages):
        with self.lock:
            for message in messages:
                if "sequence" not in message:
                    self.last_sequence += 1
                    message["sequence"] = self.last_sequence
            if self.db is not None:
                with self.db:
                    self.db.executemany(
                        "INSERT INTO messages (rowid, id, payload) VALUES (?, ?, ?) "
                        "ON CONFLICT (id) DO UPDATE SET payload=excluded.payload",
                        [(m["sequence"], m["id"], json.dumps(m, ensure_ascii=False)) for m in messages],
                    )
            for message in messages:
                if self.messages and message["sequence"] < self.messages[0]["sequence"]:
                    continue
                for index, previous in enumerate(self.messages):
                    if previous["id"] == message["id"]:
                        self.messages[index] = message
                        break
                else:
                    self.messages.append(message)

    def events_after(self, sequence):
        with self.lock:
            if self.db is None:
                return [m for m in self.messages if m["sequence"] > sequence][:SYNC_PAGE]
            rows = self.db.execute(
                "SELECT rowid, payload FROM messages WHERE rowid > ? ORDER BY rowid LIMIT ?",
                (sequence, SYNC_PAGE),
            )
            return [{**json.loads(payload), "sequence": rowid} for rowid, payload in rows]

    def find(self, message_id):
        if self.db is not None:
            result = self.db.execute("SELECT rowid, payload FROM messages WHERE id = ?", (message_id,)).fetchone()
            return {**json.loads(result[1]), "sequence": result[0]} if result else None
        return next((m for m in self.snapshot() if m["id"] == message_id), None)

    def direct_reply(self, message_id, sender):
        if self.db is not None:
            result = self.db.execute(
                "SELECT payload FROM messages WHERE json_extract(payload, '$.reply_to') = ? "
                "AND json_extract(payload, '$.sender') = ? AND json_extract(payload, '$.type') = 'reply' "
                "ORDER BY rowid LIMIT 1",
                (message_id, sender),
            ).fetchone()
            return json.loads(result[0]) if result else None
        return next((m for m in self.snapshot() if m.get("reply_to") == message_id
                     and m["sender"] == sender and m.get("type") == "reply"), None)

    def with_delivery(self, message_id, agent, status):
        message = self.find(message_id)
        if message is not None and message.get("delivery", {}).get(agent) == "waiting":
            return {**message, "delivery": {**message["delivery"], agent: status}}
        return None

    def set_delivery(self, message_id, agent, status):
        updated = self.with_delivery(message_id, agent, status)
        if updated is not None:
            self.save(updated)
        return updated is not None

    def close(self):
        if self.db is not None:
            self.db.close()


class Exchange:
    def __init__(self, root, members=()):
        self.root = root
        self.members = members
        self.remaining_handoffs = MAX_HANDOFFS
        self.votes = {}
        self.team_notes = {}
        self.read_through = {}
        self.latest_note = {}
        self.reviewed = set()
        self.attempted = set()
        self.spokesperson = None
        self.finished = False
        self.grace_expired = False
        self.timer = None


class Room:
    def __init__(self, history, names, agent_hashes=None):
        self.history = history
        self.names = names
        self.agent_hashes = agent_hashes or {}
        self.browsers = set()
        self.agents = {}
        self.session_bridges = set()
        self.group_bridges = set()
        self.pending = {}
        self.turn_lock = asyncio.Lock()

    def roster(self):
        return [
            {"name": name, "online": name in self.agents}
            for name in dict.fromkeys([*self.names, *self.agents])
        ]

    @staticmethod
    async def send(client, message):
        try:
            await client.send(json.dumps(message, ensure_ascii=False))
            return True
        except ConnectionClosed:
            return False

    async def broadcast(self, message):
        for client in tuple(self.browsers):
            await self.send(client, message)

    async def announce_roster(self):
        event = {"type": "room_roster", "participants": self.roster()}
        await self.broadcast(event)
        for client in tuple(self.session_bridges):
            await self.send(client, event)

    async def publish_message(self, message):
        await self.broadcast(message)
        event = {"type": "room_event", "message": message}
        for client in tuple(self.session_bridges):
            await self.send(client, event)

    async def publish_delivery(self, message_id, agent, status):
        if self.history.set_delivery(message_id, agent, status):
            await self.broadcast({"type": "room_delivery", "id": message_id, "agent": agent, "status": status})

    def mentions(self, body, sender=None):
        names = {name.casefold(): name for name in dict.fromkeys([*self.names, *self.agents])}
        selected = []
        for match in re.finditer(r"(?m)^[ \t]*@([A-Za-z0-9_-]+)(?=[: ,\t]|\r?$)", body):
            name = names.get(match[1].casefold())
            if name and name != sender and name not in selected:
                selected.append(name)
        return selected

    def start_jobs(self, message, recipients, exchange, mode="direct", visible=True):
        bridges = {}
        for name in recipients:
            client = self.agents.get(name)
            if client is None:
                if visible:
                    message["delivery"][name] = "offline"
            else:
                if visible:
                    message["delivery"][name] = "waiting"
                self.pending[name][message["id"]] = (exchange, mode)
                bridges[name] = client
        return bridges

    async def dispatch(self, message, bridges):
        for name, client in bridges.items():
            turn = self.pending.get(name, {}).get(message["id"])
            if turn is None:
                continue
            exchange, mode = turn
            job = {
                "type": "request", "id": message["id"], "sender": message["sender"],
                "source_target": message["target"], "target": name, "body": message["body"],
                "sequence": message["sequence"], "mode": mode,
            }
            if mode == "review":
                job["question"] = exchange.root["body"]
            elif mode == "final":
                job["team_notes"] = [
                    {"sender": agent, "body": note[:1600]} for agent, note in exchange.team_notes.items()
                ]
            if client not in self.session_bridges:
                job["context"] = [
                    {"sender": item["sender"], "body": item["body"][:1200]}
                    for item in self.history.snapshot()[-13:]
                    if item["id"] != message["id"] and not item.get("failed")
                ]
            if self.agents.get(name) is not client or not await self.send(client, job):
                self.pending.get(name, {}).pop(message["id"], None)
                if exchange.spokesperson == name and mode == "final":
                    exchange.spokesperson = None
                await self.publish_delivery(message["id"], name, "offline")

    async def browser_message(self, client, data):
        sender, target, body = (data.get(key) for key in ("sender", "target", "body"))
        if not all(isinstance(value, str) and value.strip() for value in (sender, target, body)):
            return
        body = body.strip()
        if len(body) > MESSAGE_LIMIT:
            await self.send(client, {"type": "room_error", "body": "This message is too long."})
            return
        mentions = self.mentions(body) if target in GROUP_TARGETS else []
        is_group = target in GROUP_TARGETS and not mentions
        if mentions:
            recipients = mentions
            target = ", ".join(mentions)
        elif is_group:
            recipients = [name for name, bridge in self.agents.items() if bridge in self.group_bridges]
        else:
            recipients = [target[:64]]

        message = {
            "id": uuid4().hex, "sender": sender.strip()[:24], "target": target[:192],
            "body": body, "ts": int(time.time()), "delivery": {},
        }
        exchange = Exchange(message, tuple(recipients) if is_group else ())
        bridges = self.start_jobs(message, recipients, exchange, mode="consult" if is_group else "direct")
        self.history.save(message)
        await self.publish_message(message)
        await self.dispatch(message, bridges)

    async def browser(self, client):
        self.browsers.add(client)
        try:
            await self.send(client, {
                "type": "room_snapshot", "messages": self.history.snapshot(), "participants": self.roster(),
            })
            async for data in self.read_messages(client):
                async with self.turn_lock:
                    await self.browser_message(client, data)
        finally:
            self.browsers.discard(client)

    def agent_result(self, message):
        target = message["target"]
        status = message["delivery"].get(target, "interrupted")
        result = {
            "type": "agent_result", "id": message["id"], "sender": message["sender"],
            "target": target, "status": status,
        }
        if status in {"replied", "failed"}:
            reply = self.history.direct_reply(message["id"], target)
            if reply:
                result["reply"] = {"sender": reply["sender"], "body": reply["body"]}
        return result

    async def agent_request(self, request):
        sender, token = request.get("agent"), request.get("token")
        expected = self.agent_hashes.get(sender) if isinstance(sender, str) else None
        if not expected or not isinstance(token, str) or not re.fullmatch(r"[0-9a-f]{64}", token):
            return {"type": "agent_error", "body": "Unknown agent credential."}
        if not hmac.compare_digest(hashlib.sha256(token.encode("ascii")).hexdigest(), expected):
            return {"type": "agent_error", "body": "Unknown agent credential."}
        message_id = request.get("id")
        if not isinstance(message_id, str) or not re.fullmatch(r"[0-9a-f]{32}", message_id):
            return {"type": "agent_error", "body": "A 32-digit hexadecimal message ID is required."}
        existing = self.history.find(message_id)
        owned = existing and existing.get("agent_originated") is True and existing["sender"] == sender
        if request.get("type") == "result":
            if owned:
                return self.agent_result(existing)
            return {"type": "agent_error", "body": "Message not found for this agent."}
        if request.get("type") != "send":
            return {"type": "agent_error", "body": "Unknown agent request type."}
        target, body = request.get("target"), request.get("body")
        names = {name.casefold(): name for name in self.names}
        target = names.get(target.casefold()) if isinstance(target, str) else None
        if target is None or target == sender or not isinstance(body, str) or not body.strip() or len(body) > MESSAGE_LIMIT:
            return {"type": "agent_error", "body": "Choose another configured node and enter a message up to 8,000 characters."}
        body = body.strip()
        if existing:
            if owned and existing["target"] == target and existing["body"] == body:
                return self.agent_result(existing)
            return {"type": "agent_error", "body": "Message ID already in use."}
        message = {
            "id": message_id, "sender": sender, "target": target, "body": body,
            "ts": int(time.time()), "delivery": {}, "agent_originated": True,
        }
        bridges = self.start_jobs(message, [target], Exchange(message))
        self.history.save(message)
        await self.publish_message(message)
        await self.dispatch(message, bridges)
        return self.agent_result(self.history.find(message_id))

    async def agent_client(self, client):
        messages = self.read_messages(client)
        try:
            async with asyncio.timeout(8):
                request = await anext(messages, None)
        except TimeoutError:
            return
        if request is not None:
            async with self.turn_lock:
                result = await self.agent_request(request)
            await self.send(client, result)

    async def sync_bridge(self, client, hello):
        cursor = hello.get("cursor")
        if (
            hello.get("room_id") != self.history.room_id or type(cursor) is not int
            or not 0 <= cursor <= self.history.last_sequence
        ):
            cursor = 0
        if not await self.send(client, {"type": "room_identity", "room_id": self.history.room_id}):
            return False
        while page := self.history.events_after(cursor):
            if not await self.send(client, {"type": "room_sync", "messages": page}):
                return False
            cursor = page[-1]["sequence"]
        return True

    def discussing(self, exchange, name):
        return any(
            owner is exchange and mode in {"consult", "review"}
            for owner, mode in self.pending.get(name, {}).values()
        )

    async def review_notes(self, exchange):
        if exchange.finished or exchange.spokesperson is not None or exchange.grace_expired:
            return
        for name, note in exchange.latest_note.items():
            if (
                name not in exchange.reviewed and note["sequence"] > exchange.read_through.get(name, 0)
                and not self.discussing(exchange, name) and self.agents.get(name) in self.group_bridges
            ):
                exchange.reviewed.add(name)
                await self.dispatch(note, self.start_jobs(note, [name], exchange, mode="review", visible=False))

    async def close_consultation(self, exchange):
        async with self.turn_lock:
            exchange.grace_expired = True
            await self.choose_spokesperson(exchange)

    async def choose_spokesperson(self, exchange):
        if exchange.finished or exchange.spokesperson is not None or not exchange.votes:
            return
        busy = {name for name in exchange.members if self.discussing(exchange, name)}
        if busy and not exchange.grace_expired:
            return
        counts = Counter(exchange.votes.values())
        candidates = [
            name for name in (*counts, *exchange.votes)
            if name not in busy and name not in exchange.attempted and self.agents.get(name) in self.group_bridges
        ]
        while candidates and exchange.spokesperson is None:
            name = max(candidates, key=lambda n: counts[n])
            exchange.spokesperson = name
            exchange.attempted.add(name)
            await self.dispatch(
                exchange.root, self.start_jobs(exchange.root, [name], exchange, mode="final", visible=False),
            )
            candidates = [candidate for candidate in candidates if candidate != name]

    async def accept_consultation(self, exchange, mode, name, reply_to, data):
        reported = data.get("seen_through")
        if type(reported) is int:
            exchange.read_through[name] = max(
                exchange.read_through.get(name, 0), min(reported, self.history.last_sequence),
            )
        if data.get("failed") is True:
            if mode == "consult":
                await self.publish_delivery(reply_to, name, "unavailable")
        elif data.get("type") == "pass":
            if mode == "consult":
                await self.publish_delivery(reply_to, name, "passed")
        else:
            body = data["body"][:MESSAGE_LIMIT]
            nominee = data.get("nominee")
            exchange.votes[name] = nominee if nominee in exchange.members else name
            notes = exchange.team_notes.setdefault(name, "")
            exchange.team_notes[name] = (notes[:750] + "\n" + body[:840]).strip() if notes else body[:1600]
            note = {
                "id": uuid4().hex, "type": "discussion", "sender": name, "target": "Team discussion",
                "body": body, "discussion_of": exchange.root["id"], "ts": int(time.time()), "delivery": {},
            }
            self.history.save(note)
            await self.publish_message(note)
            if mode == "consult":
                await self.publish_delivery(reply_to, name, "contributed")
            for peer in exchange.members:
                if peer != name:
                    exchange.latest_note[peer] = note
            if exchange.timer is None:
                exchange.timer = asyncio.get_running_loop().call_later(
                    SYNTHESIS_GRACE, lambda: asyncio.create_task(self.close_consultation(exchange)),
                )
        await self.review_notes(exchange)
        await self.choose_spokesperson(exchange)

    async def accept_reply(self, client, name, data):
        reply_to, body, kind = data.get("reply_to"), data.get("body"), data.get("type")
        if not isinstance(reply_to, str) or kind not in {"reply", "pass"}:
            return
        turn = self.pending[name].get(reply_to)
        if turn is None:
            return
        exchange, mode = turn
        if kind == "pass":
            if mode not in {"consult", "review"}:
                return
        elif not isinstance(body, str) or not body.strip():
            return
        del self.pending[name][reply_to]
        if mode in {"consult", "review"}:
            await self.accept_consultation(exchange, mode, name, reply_to, data)
            return

        failed = data.get("failed") is True
        if mode == "final":
            if failed:
                exchange.spokesperson = None
                await self.choose_spokesperson(exchange)
                return
            exchange.finished = True
            if exchange.timer:
                exchange.timer.cancel()

        body = body[:MESSAGE_LIMIT]
        recipients = []
        if mode == "direct" and not failed and client in self.session_bridges:
            mentioned = [agent for agent in self.mentions(body, sender=name)
                         if self.agents.get(agent) in self.session_bridges]
            recipients = mentioned[:exchange.remaining_handoffs]
            exchange.remaining_handoffs -= len(recipients)
        result = {
            "id": uuid4().hex, "type": "reply", "sender": name,
            "target": ", ".join(recipients) or "@all", "body": body,
            "reply_to": reply_to, "ts": int(time.time()), "failed": failed, "delivery": {},
        }
        bridges = self.start_jobs(result, recipients, exchange)
        status = "failed" if failed else "replied"
        updated = self.history.with_delivery(reply_to, name, status)
        self.history.save(*([updated, result] if updated is not None else [result]))
        await self.publish_message(result)
        if updated is not None:
            await self.broadcast({"type": "room_delivery", "id": reply_to, "agent": name, "status": status})
        await self.dispatch(result, bridges)

    async def bridge(self, client):
        name = None
        messages = self.read_messages(client)
        try:
            async with asyncio.timeout(10):
                hello = await anext(messages, {})
            requested = hello.get("name")
            if (
                hello.get("type") != "presence" or not isinstance(requested, str)
                or not requested.strip() or len(requested) > 64 or requested.startswith("@")
                or (self.names and requested not in self.names) or requested in self.agents
            ):
                await client.close(1008, "Bridge name unavailable")
                return
            room_protocol = hello.get("room_protocol")
            shared_session = room_protocol in (2, 3)
            if shared_session and not await self.sync_bridge(client, hello):
                return
            if requested in self.agents:
                await client.close(1008, "Bridge name unavailable")
                return
            name = requested
            self.agents[name] = client
            self.pending[name] = {}
            if shared_session:
                self.session_bridges.add(client)
            if room_protocol == 3:
                self.group_bridges.add(client)
            LOG.info("bridge online: %s (room protocol %s)", name, room_protocol if shared_session else 1)
            await self.announce_roster()
            async for data in messages:
                async with self.turn_lock:
                    await self.accept_reply(client, name, data)
        except TimeoutError:
            await client.close(1008, "Bridge did not register")
        finally:
            if name is not None:
                del self.agents[name]
                self.session_bridges.discard(client)
                self.group_bridges.discard(client)
                pending = self.pending.pop(name)
                LOG.info("bridge offline: %s", name)
                async with self.turn_lock:
                    for message_id, (exchange, mode) in pending.items():
                        if mode == "final":
                            exchange.spokesperson = None
                        await self.publish_delivery(message_id, name, "interrupted")
                        await self.choose_spokesperson(exchange)
                    await self.announce_roster()

    @staticmethod
    async def read_messages(client):
        try:
            async for raw in client:
                try:
                    data = json.loads(raw)
                except (UnicodeError, ValueError, TypeError):
                    continue
                if isinstance(data, dict):
                    yield data
        except ConnectionClosed:
            pass

    async def connect(self, client):
        path = urlsplit(client.request.path).path
        if path == "/ws/agent":
            await self.agent_client(client)
        elif client.request.headers.get("Origin") or path == "/ws/android":
            await self.browser(client)
        else:
            await self.bridge(client)


class Web:
    def __init__(self, history, ui, ws_port):
        self.history = history
        self.ui = ui.replace(b"__HERMES_WS_PORT__", str(ws_port or "").encode("ascii"))

    def response(self, path):
        if path == "/":
            return HTTPStatus.OK, "text/html; charset=utf-8", self.ui
        if path == "/api/messages":
            messages = self.history.snapshot()
            body = json.dumps({"messages": messages, "count": len(messages)}).encode("utf-8")
            return HTTPStatus.OK, "application/json", body
        if path == "/health":
            return HTTPStatus.OK, "text/plain; charset=utf-8", b"ok\n"
        return HTTPStatus.NOT_FOUND, "text/plain; charset=utf-8", b"Not found\n"


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        status, content_type, body = self.server.web.response(urlsplit(self.path).path)
        self.send_response(status)
        for key, value in response_headers(content_type, body).items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)


class DownloadHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_apk(include_body=True)

    def do_HEAD(self):
        self.send_apk(include_body=False)

    def send_apk(self, include_body):
        if self.headers.get_all("Tailscale-User-Login") != [self.server.owner]:
            self.send_error(HTTPStatus.FORBIDDEN)
            return
        url = urlsplit(self.path)
        if url.path not in {"/", "/download/hermes-mesh.apk"}:
            self.send_error(HTTPStatus.NOT_FOUND)
            return
        private_edition = parse_qs(url.query).get("edition") == ["private"]
        apk_path = self.server.private_apk_path if private_edition else self.server.apk_path
        if apk_path is None:
            self.send_error(HTTPStatus.NOT_FOUND)
            return
        filename = "Hermes-Mesh-Private.apk" if private_edition else "Hermes-Mesh.apk"
        try:
            apk = apk_path.open("rb")
        except OSError:
            self.send_error(HTTPStatus.NOT_FOUND)
            return
        with apk:
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Length", str(os.fstat(apk.fileno()).st_size))
            self.send_header("Content-Disposition", "attachment; filename=" + filename)
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            if include_body:
                try:
                    shutil.copyfileobj(apk, self.wfile)
                except (BrokenPipeError, ConnectionResetError):
                    pass


def response_headers(content_type, body):
    return {
        "Content-Type": content_type, "Content-Length": str(len(body)),
        "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff",
        "Referrer-Policy": "no-referrer", "X-Frame-Options": "DENY",
    }


def handshake(host, port, web=None, proxy_origin=None, tailscale_user=None):
    def process_request(connection, request):
        if tailscale_user and request.headers.get_all("Tailscale-User-Login") != [tailscale_user]:
            return connection.respond(HTTPStatus.FORBIDDEN, "This room is private\n")

        path = urlsplit(request.path).path
        if path not in {"/ws", "/ws/android", "/ws/agent", "/"} or not request.headers.get("Upgrade"):
            if web is None:
                return connection.respond(HTTPStatus.NOT_FOUND, "WebSocket endpoint: /ws\n")
            status, content_type, body = web.response(path)
            response = connection.respond(status, "")
            response.body = body
            for key, value in response_headers(content_type, body).items():
                if key in response.headers:
                    del response.headers[key]
                response.headers[key] = value
            return response

        origins = request.headers.get_all("Origin")
        if not origins:
            return None
        if proxy_origin:
            allowed = origins == [proxy_origin]
        else:
            hosts = {host.lower()}
            if host == "127.0.0.1":
                hosts.add("localhost")
            allowed = len(origins) == 1 and origins[0] in {
                f"http://{name}{':' + str(port) if port != 80 else ''}" for name in hosts
            }
        if not allowed:
            return connection.respond(HTTPStatus.FORBIDDEN, "Unexpected browser origin\n")
        return None

    return process_request


async def run(args, ui, history):
    room = Room(history, args.agent, args.agent_hashes)
    proxy_mode = args.proxy_origin is not None
    ws_port = args.port if proxy_mode else (args.ws_port or args.port + 1)
    web = Web(history, ui, None if proxy_mode else ws_port)
    process_request = handshake(
        args.host, args.port, web if proxy_mode else None, args.proxy_origin, args.tailscale_user,
    )
    async with serve(room.connect, args.host, ws_port, process_request=process_request, max_size=128_000):
        if proxy_mode:
            LOG.info("room on %s:%d behind %s", args.host, args.port, args.proxy_origin)
            if args.android_apk is None:
                await asyncio.get_running_loop().create_future()
            else:
                with ThreadingHTTPServer(("127.0.0.1", args.android_download_port), DownloadHandler) as downloads:
                    downloads.owner = args.tailscale_user
                    downloads.apk_path = args.android_apk
                    downloads.private_apk_path = args.android_private_apk
                    worker = threading.Thread(target=downloads.serve_forever, daemon=True)
                    worker.start()
                    try:
                        await asyncio.get_running_loop().create_future()
                    finally:
                        downloads.shutdown()
                        worker.join()
            return
        with ThreadingHTTPServer((args.host, args.port), Handler) as httpd:
            httpd.web = web
            worker = threading.Thread(target=httpd.serve_forever, daemon=True)
            worker.start()
            LOG.info("room on %s (HTTP %d, WebSocket %d)", args.host, args.port, ws_port)
            try:
                await asyncio.get_running_loop().create_future()
            finally:
                httpd.shutdown()
                worker.join()


def main():
    parser = argparse.ArgumentParser(description="Hermes Mesh room")
    parser.add_argument("--port", type=int, default=int(os.environ.get("HERMES_CHAT_PORT", "8123")))
    parser.add_argument("--ws-port", type=int, help="WebSocket port (standalone default: --port + 1)")
    parser.add_argument("--host", default=os.environ.get("HERMES_CHAT_HOST", "127.0.0.1"))
    parser.add_argument("--history", type=Path, help="Archive room messages in this SQLite file")
    parser.add_argument("--agent", action="append", default=[], help="Known bridge name. Repeat per agent.")
    parser.add_argument("--proxy-origin", help="Serve HTTP and WebSockets on one loopback port behind this origin")
    parser.add_argument("--tailscale-user", default=os.environ.get("HERMES_CHAT_TAILSCALE_USER"))
    parser.add_argument("--android-apk", type=Path, help="Serve this APK to the authorized Tailscale account")
    parser.add_argument("--android-private-apk", type=Path, help="Optional side-by-side Android APK")
    parser.add_argument("--android-download-port", type=int, default=18125)
    args = parser.parse_args()
    if args.android_private_apk is not None and args.android_apk is None:
        parser.error("--android-private-apk requires --android-apk")
    if args.android_apk is not None and not args.proxy_origin:
        parser.error("Android downloads require private proxy mode")
    if args.proxy_origin:
        if args.host != "127.0.0.1" or args.ws_port is not None or not args.tailscale_user:
            parser.error("proxy mode requires loopback, one port, and an allowed Tailscale user")
        args.proxy_origin = args.proxy_origin.rstrip("/")
    elif args.tailscale_user:
        parser.error("Tailscale identity requires proxy mode")
    elif not 1 <= (args.ws_port or args.port + 1) <= 65535 or args.ws_port == args.port:
        parser.error("HTTP and WebSocket ports must be distinct and between 1 and 65535")
    if not 1 <= args.port <= 65535:
        parser.error("invalid HTTP port")

    args.agent_hashes = {}
    agent_credentials = ASSETS / "agent-key-hashes.json"
    if agent_credentials.is_file():
        try:
            hashes = json.loads(agent_credentials.read_text(encoding="utf-8"))
            if not args.proxy_origin or not isinstance(hashes, dict) or any(
                name not in args.agent or not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest)
                for name, digest in hashes.items()
            ):
                raise ValueError("Expected named agent credentials on a private room")
            args.agent_hashes = hashes
        except (OSError, ValueError) as error:
            parser.error(f"Cannot load agent credentials: {error}")

    ui_path = ASSETS / "ui_11551038.html"
    if not ui_path.is_file():
        ui_path = ASSETS / "ui.html"
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    history = History(args.history)
    try:
        asyncio.run(run(args, ui_path.read_bytes(), history))
    except KeyboardInterrupt:
        pass
    finally:
        history.close()


if __name__ == "__main__":
    main()
