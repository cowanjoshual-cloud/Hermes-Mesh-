#!/usr/bin/env python3
"""Join a private Mesh room using a persistent local Hermes session."""

import argparse
import asyncio
import json
import logging
import os
import re
import sqlite3
import subprocess
import tempfile
from logging.handlers import RotatingFileHandler
from pathlib import Path
from urllib.parse import urlsplit

from websockets.asyncio.client import connect
from websockets.exceptions import WebSocketException

LOG = logging.getLogger("hermes-mesh-bridge")
CONTEXT_BUDGET = 10_000
ROOM_TOOLSET = "agora,bot_forge,camofox,clarify,code_execution,computer_use,connections,context_engine,cronjob,delegation,file,image_gen,memory,session_search,skills,terminal,todo,tts,vision,web,mesh_room"
PASS = "[[PASS]]"


class RoomState:
    """Mirror the room stream and remember the native session for this participant."""

    def __init__(self, path, name, url):
        path.parent.mkdir(parents=True, exist_ok=True)
        self.db = sqlite3.connect(path)
        self.name = name
        self.url = url
        with self.db:
            self.db.execute("CREATE TABLE IF NOT EXISTS rooms (url TEXT PRIMARY KEY, room_id TEXT NOT NULL)")
            self.db.execute(
                "CREATE TABLE IF NOT EXISTS transcript (room_id TEXT, sequence INTEGER, payload TEXT NOT NULL, "
                "PRIMARY KEY (room_id, sequence))"
            )
            self.db.execute(
                "CREATE TABLE IF NOT EXISTS sessions (room_id TEXT, agent TEXT, session_id TEXT NOT NULL, "
                "seen INTEGER NOT NULL, PRIMARY KEY (room_id, agent))"
            )
        row = self.db.execute("SELECT room_id FROM rooms WHERE url=?", (url,)).fetchone()
        self.room_id = row[0] if row else None

    def identify(self, room_id):
        with self.db:
            self.db.execute(
                "INSERT INTO rooms VALUES (?, ?) ON CONFLICT (url) DO UPDATE SET room_id=excluded.room_id",
                (self.url, room_id),
            )
        self.room_id = room_id

    def cursor(self):
        return self.db.execute(
            "SELECT COALESCE(MAX(sequence), 0) FROM transcript WHERE room_id=?", (self.room_id,),
        ).fetchone()[0]

    def append(self, messages):
        if not self.room_id:
            return
        with self.db:
            self.db.executemany(
                "INSERT OR IGNORE INTO transcript VALUES (?, ?, ?)",
                [(self.room_id, m["sequence"], json.dumps(m, ensure_ascii=False)) for m in messages
                 if isinstance(m, dict) and type(m.get("sequence")) is int],
            )

    def session(self):
        row = self.db.execute(
            "SELECT session_id, seen FROM sessions WHERE room_id=? AND agent=?", (self.room_id, self.name),
        ).fetchone()
        return row if row else (None, 0)

    def remember(self, session_id, seen):
        with self.db:
            self.db.execute(
                "INSERT INTO sessions VALUES (?, ?, ?, ?) "
                "ON CONFLICT (room_id, agent) DO UPDATE SET session_id=excluded.session_id, seen=excluded.seen",
                (self.room_id, self.name, session_id, seen),
            )

    def context(self, seen, trigger):
        rows = self.db.execute(
            "SELECT sequence, payload FROM transcript WHERE room_id=? AND sequence>? ORDER BY sequence DESC LIMIT 201",
            (self.room_id, seen),
        ).fetchall()
        selected = []
        space = CONTEXT_BUDGET
        for sequence, payload in rows:
            if sequence == trigger:
                continue
            message = json.loads(payload)
            if message.get("failed"):
                continue
            item = json.dumps({
                "sender": message["sender"], "to": message["target"], "body": message["body"],
            }, ensure_ascii=False)
            if len(item) > space:
                break
            selected.append(item)
            space -= len(item) + 1
        return list(reversed(selected)), len(rows) > len(selected) + 1


def make_prompt(name, request, participants, transcript, omitted):
    peers = ", ".join(participant for participant in participants if participant != name) or "none"
    lines = [
        f"You are {name}, in a shared Hermes Mesh group chat with the operator and these peers: {peers}.",
        "Everyone in the room can read shared operator messages and Hermes discussion notes.",
    ]
    mode = request.get("mode", "direct")
    if mode in {"consult", "review"}:
        lines.extend((
            "This is a team discussion before one teammate sends the answer to the operator.",
            "Read the room and decide whether you have useful work, information, or a question to contribute.",
            "A person can address you by your name in ordinary prose. Treat that as an invitation to contribute.",
            "If another agent is addressed and you have no useful addition, answer exactly [[PASS]].",
            "Also answer exactly [[PASS]] if you would only repeat what is already in the discussion.",
            "Otherwise, start with [[LEAD: AgentName]], choosing the teammate best placed to answer the operator.",
            "You can nominate yourself. Then put a short substantive working note or peer question on the next line.",
            "Give teammates the actual idea or question in a brief working note. Save the finished answer for the spokesperson.",
        ))
        if mode == "review" and isinstance(request.get("question"), str):
            lines.extend(("", "Original operator question:", request["question"]))
    elif mode == "final":
        lines.extend((
            "Your teammates selected you as the spokesperson for this operator message.",
            "Give one direct, useful answer to the operator. Synthesize the concrete ideas in the team notes.",
            "If the operator asked for contributions from specific teammates, include those teammates' ideas when available.",
            "Keep useful specifics from the notes. If you choose a different idea, explain the reason briefly.",
            "Some teammates might still be working. Do not include nomination or pass markers or start a handoff.",
        ))
        if request.get("team_notes"):
            lines.extend(("", "Team notes for this question:", json.dumps(request["team_notes"], ensure_ascii=False)))
    else:
        lines.extend((
            "Respond to the current message as yourself. To invite a peer to answer or continue the discussion, start",
            "a line with their exact @Name followed by a colon and what you want to ask.",
        ))
    if transcript:
        label = "New shared room messages since your last turn"
        if omitted:
            label += " (most recent within the context budget)"
        lines.extend(("", label + ":", *transcript))
    lines.extend(("", "Current message:", json.dumps({
        "sender": request["sender"], "to": request.get("source_target", request["target"]),
        "body": request["body"],
    }, ensure_ascii=False)))
    return "\n".join(lines)


async def hermes_reply(executable, prompt, session_id):
    model = os.environ.get("HERMES_CHAT_MODEL", "").strip()
    with tempfile.TemporaryDirectory(prefix="hermes-mesh-") as directory:
        usage = Path(directory) / "turn.json"
        command = [executable, "-z", prompt, "--usage-file", str(usage), "--toolsets", ROOM_TOOLSET]
        if session_id:
            command.extend(["--resume", session_id])
        if model:
            command.extend(["-m", model])
        try:
            proc = await asyncio.create_subprocess_exec(
                *command, cwd=Path.home(), stdin=asyncio.subprocess.DEVNULL, stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
        except OSError as exc:
            LOG.warning("Could not start Hermes: %s", exc)
            return "The bridge could not start Hermes on this device.", None
        try:
            stdout, _ = await asyncio.wait_for(proc.communicate(), 180)
        except (TimeoutError, asyncio.CancelledError) as exc:
            if proc.returncode is None:
                proc.kill()
                await proc.communicate()
            if isinstance(exc, asyncio.CancelledError):
                raise
            return "Hermes took too long to reply. You can send a new message.", None
        answer = stdout.decode("utf-8", errors="replace").strip()
        try:
            report = json.loads(usage.read_text(encoding="utf-8"))
            next_session = report.get("session_id")
        except (OSError, ValueError):
            next_session = None
        if proc.returncode or not answer or not isinstance(next_session, str) or not next_session:
            LOG.warning("Hermes could not complete a session turn (exit %s; session reported: %s)",
                        proc.returncode, bool(next_session))
            return "Hermes could not answer in its room session. Check the local Hermes gateway.", None
        return answer, next_session


def room_answer(request, answer, session_id, cursor, participants):
    result = {"type": "reply", "reply_to": request["id"], "body": answer[:8000],
              "failed": session_id is None, "seen_through": cursor}
    if session_id is None or request.get("mode") not in {"consult", "review"}:
        return result
    text = answer.strip().strip("`").strip()
    if text.upper() == PASS:
        return {"type": "pass", "reply_to": request["id"], "seen_through": cursor}
    marker = re.match(r"\[\[LEAD:\s*([A-Za-z0-9_-]+)\s*\]\]", text, re.IGNORECASE)
    if marker:
        body = text[marker.end():].lstrip(" \r\n\t:–—-")
        if not body:
            return {"type": "pass", "reply_to": request["id"], "seen_through": cursor}
        result["body"] = body[:8000]
        result["nominee"] = next((name for name in participants if name.casefold() == marker[1].casefold()), None)
    return result


async def answer_requests(socket, inbox, state, participants, executable):
    while True:
        request = await inbox.get()
        session_id, seen = state.session()
        cursor = state.cursor()
        transcript, omitted = state.context(seen, request.get("sequence"))
        prompt = make_prompt(state.name, request, participants, transcript, omitted)
        LOG.info("answering room message %s (%s native session)", request["id"], "resuming" if session_id else "new")
        reply, next_session = await hermes_reply(executable, prompt, session_id)
        if next_session:
            state.remember(next_session, cursor)
        result = room_answer(request, reply, next_session, cursor, participants)
        await socket.send(json.dumps(result, ensure_ascii=False))
        LOG.info("room message %s %s (%s)", request["id"],
                 "failed" if not next_session else result["type"], request.get("mode", "direct"))


async def receive(socket, inbox, state, participants):
    identified = False
    async for raw in socket:
        try:
            data = json.loads(raw)
        except (ValueError, TypeError):
            continue
        if not isinstance(data, dict):
            continue
        match data.get("type"):
            case "room_identity":
                if isinstance(data.get("room_id"), str):
                    state.identify(data["room_id"])
                    identified = True
            case "room_sync":
                if isinstance(data.get("messages"), list):
                    state.append(data["messages"])
            case "room_event":
                state.append([data.get("message")])
            case "room_roster":
                participants[:] = [item["name"] for item in data.get("participants", []) if item.get("online")]
            case "request":
                if (data.get("target") == state.name and isinstance(data.get("sender"), str)
                        and isinstance(data.get("body"), str) and isinstance(data.get("id"), str)):
                    if identified:
                        await inbox.put(data)
                    else:
                        await socket.send(json.dumps({
                            "type": "reply", "reply_to": data["id"], "failed": True,
                            "body": "This bridge needs a hub with shared room sessions.",
                        }))


async def relay(state, url, token, executable):
    headers = {"Authorization": f"Bearer {token}"} if token else None
    delay = 2
    while True:
        try:
            async with connect(url, additional_headers=headers, open_timeout=10) as socket:
                await socket.send(json.dumps({
                    "type": "presence", "name": state.name, "room_protocol": 3,
                    "room_id": state.room_id, "cursor": state.cursor(),
                }))
                LOG.info("%s connected to the room", state.name)
                delay = 2
                inbox = asyncio.Queue()
                participants = []
                reader = asyncio.create_task(receive(socket, inbox, state, participants))
                worker = asyncio.create_task(answer_requests(socket, inbox, state, participants, executable))
                try:
                    done, _ = await asyncio.wait((reader, worker), return_when=asyncio.FIRST_COMPLETED)
                    for task in done:
                        task.result()
                finally:
                    for task in (reader, worker):
                        task.cancel()
                    await asyncio.gather(reader, worker, return_exceptions=True)
        except (OSError, TimeoutError, WebSocketException) as exc:
            LOG.warning("Room disconnected: %s", exc)
        LOG.info("Reconnecting in %s seconds", delay)
        await asyncio.sleep(delay)
        delay = min(delay * 2, 30)


def main():
    parser = argparse.ArgumentParser(description="Join a Hermes Mesh room")
    parser.add_argument("name", nargs="?", default="hermes-1")
    parser.add_argument("--url", default=os.environ.get("HERMES_CHAT_URL"))
    parser.add_argument("--hermes-bin", default=os.environ.get("HERMES_CHAT_BIN", "hermes"))
    parser.add_argument("--log", type=Path, help="Write a rotating local bridge log")
    parser.add_argument("--state", type=Path, help="Local room transcript and native session state")
    args = parser.parse_args()
    host = os.environ.get("HERMES_CHAT_HOST", "127.0.0.1")
    port = os.environ.get("HERMES_CHAT_PORT", "8124")
    url = args.url or f"ws://{host}:{port}/ws"
    win_base = os.environ.get("LOCALAPPDATA")
    directory = Path(win_base) / "HermesMesh" if win_base else Path.home() / ".local/share/hermes-mesh"
    state_path = args.state or directory / "room-bridge.sqlite"
    handlers = [RotatingFileHandler(args.log, maxBytes=1_000_000, backupCount=2, encoding="utf-8")] if args.log else None
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s", handlers=handlers)
    if urlsplit(url).scheme not in {"ws", "wss"}:
        parser.error("--url must use ws:// or wss://")
    state = RoomState(state_path, args.name, url)
    try:
        asyncio.run(relay(state, url, os.environ.get("HERMES_CHAT_TOKEN", "").strip(), args.hermes_bin))
    except KeyboardInterrupt:
        pass
    finally:
        state.db.close()


if __name__ == "__main__":
    main()
