"""Protocol and persistence tests for the Hermes Mesh room."""

import asyncio
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from websockets.asyncio.client import connect
from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosedError, InvalidStatus

from server_b59ebc72 import History, Room, Web, handshake

ORIGIN = "http://hub.example.ts.net:8123"
OWNER = {"Tailscale-User-Login": "owner@example.com"}


async def receive(socket):
    return json.loads(await asyncio.wait_for(socket.recv(), 3))


async def send(socket, **message):
    await socket.send(json.dumps(message))


class MeshTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        files = tempfile.TemporaryDirectory()
        self.addCleanup(files.cleanup)
        self.path = Path(files.name) / "room.sqlite"
        self.history = History(self.path)
        self.addCleanup(self.history.close)
        self.room = Room(self.history, ["Alpha", "Beta"])
        web = Web(self.history, b"", None)
        self.server = await serve(
            self.room.connect, "127.0.0.1", 0,
            process_request=handshake("127.0.0.1", 0, web, ORIGIN, OWNER["Tailscale-User-Login"]),
        )
        self.addAsyncCleanup(self.stop_server)
        self.url = f"ws://127.0.0.1:{self.server.sockets[0].getsockname()[1]}/ws"

    async def stop_server(self):
        self.server.close()
        await self.server.wait_closed()

    def browser(self):
        return connect(self.url, origin=ORIGIN, additional_headers=OWNER)

    def agent(self):
        return connect(self.url, additional_headers=OWNER)

    async def test_group_reply_and_direct_follow_up(self):
        async with self.browser() as browser, self.agent() as alpha, self.agent() as beta:
            snapshot = await receive(browser)
            self.assertEqual(snapshot["participants"], [
                {"name": "Alpha", "online": False}, {"name": "Beta", "online": False},
            ])
            await send(alpha, type="presence", name="Alpha")
            self.assertEqual((await receive(browser))["type"], "room_roster")
            await send(beta, type="presence", name="Beta")
            self.assertTrue(all(agent["online"] for agent in (await receive(browser))["participants"]))

            await send(browser, sender="Operator", target="@all", body="@Alpha: First question\n@Beta: First question")
            question = await receive(browser)
            first = question["id"]
            self.assertEqual(question["delivery"], {"Alpha": "waiting", "Beta": "waiting"})
            self.assertEqual((await receive(alpha))["id"], first)
            self.assertEqual((await receive(beta))["id"], first)

            await send(alpha, type="reply", reply_to=first, body="Alpha answer")
            self.assertEqual((await receive(browser))["sender"], "Alpha")
            self.assertEqual((await receive(browser))["status"], "replied")
            await send(beta, type="reply", reply_to=first, body="Beta answer")
            self.assertEqual((await receive(browser))["sender"], "Beta")
            self.assertEqual((await receive(browser))["status"], "replied")

            await send(browser, sender="Operator", target="Alpha", body="Follow-up")
            question = await receive(browser)
            request = await receive(alpha)
            self.assertEqual(request["target"], "Alpha")
            self.assertEqual(request["id"], question["id"])
            self.assertEqual(request["context"], [
                {"sender": "Operator", "body": "@Alpha: First question\n@Beta: First question"},
                {"sender": "Alpha", "body": "Alpha answer"},
            {"sender": "Beta", "body": "Beta answer"},
            ])
            with self.assertRaises(TimeoutError):
                await asyncio.wait_for(beta.recv(), 0.05)
            await alpha.close()
            self.assertEqual((await receive(browser))["status"], "interrupted")
            self.assertFalse((await receive(browser))["participants"][0]["online"])

        reopened = History(self.path)
        try:
            messages = reopened.snapshot()
            self.assertEqual(messages[0]["delivery"], {"Alpha": "replied", "Beta": "replied"})
            self.assertEqual(messages[-1]["delivery"], {"Alpha": "interrupted"})
        finally:
            reopened.close()

    async def test_agent_mentions_use_the_shared_transcript_and_stop_at_the_handoff_limit(self):
        async with self.browser() as browser, self.agent() as alpha, self.agent() as beta:
            await receive(browser)
            await send(browser, sender="Operator", target="@all", body="An earlier room note")
            note = await receive(browser)
            await send(alpha, type="presence", name="Alpha", room_protocol=2)
            identity = await receive(alpha)
            self.assertEqual((await receive(alpha))["messages"], [note])
            await receive(alpha)

            await send(beta, type="presence", name="Beta", room_protocol=2,
                       room_id=identity["room_id"], cursor=note["sequence"])
            self.assertEqual((await receive(beta))["type"], "room_identity")
            self.assertEqual((await receive(beta))["type"], "room_roster")
            self.assertEqual((await receive(alpha))["type"], "room_roster")
            await receive(browser)
            await receive(browser)

            await send(browser, sender="Operator", target="@all", body="@Alpha: Start the discussion")
            question = await receive(browser)
            self.assertEqual(question["delivery"], {"Alpha": "waiting"})
            self.assertEqual((await receive(alpha))["message"], question)
            self.assertEqual((await receive(beta))["message"], question)
            request = await receive(alpha)
            active, passive = alpha, beta
            active_name, passive_name = "Alpha", "Beta"
            for step in range(7):
                await send(active, type="reply", reply_to=request["id"], body=f"@{passive_name}: Your turn.")
                reply = await receive(browser)
                self.assertEqual(reply["sender"], active_name)
                self.assertEqual(reply["reply_to"], request["id"])
                self.assertEqual((await receive(active))["message"], reply)
                self.assertEqual((await receive(passive))["message"], reply)
                self.assertEqual((await receive(browser))["status"], "replied")
                if step < 6:
                    self.assertEqual(reply["target"], passive_name)
                    request = await receive(passive)
                    self.assertEqual(request["sender"], active_name)
                    self.assertEqual(request["id"], reply["id"])
                    active, passive = passive, active
                    active_name, passive_name = passive_name, active_name
                else:
                    self.assertEqual(reply["delivery"], {})
                    with self.assertRaises(TimeoutError):
                        await asyncio.wait_for(passive.recv(), 0.08)

    async def test_archive_keeps_messages_older_than_the_browser_window(self):
        self.history.save(*[
            {"id": str(index), "sender": "Operator", "target": "@all", "body": str(index)}
            for index in range(210)
        ])
        self.assertEqual(len(self.history.snapshot()), 200)
        reopened = History(self.path)
        try:
            self.assertEqual(self.history.room_id, reopened.room_id)
            self.assertEqual(reopened.events_after(0)[0]["body"], "0")
        finally:
            reopened.close()

    async def next_where(self, socket, predicate):
        async with asyncio.timeout(3):
            while True:
                data = await receive(socket)
                if predicate(data):
                    return data

    async def group_setup(self, browser, alpha, beta):
        await receive(browser)
        await send(alpha, type="presence", name="Alpha", room_protocol=3)
        await self.next_where(alpha, lambda m: m["type"] == "room_roster")
        await send(beta, type="presence", name="Beta", room_protocol=3)
        await self.next_where(beta, lambda m: m["type"] == "room_roster")
        await send(browser, sender="Operator", target="@all", body="Which approach is best?")
        message = await self.next_where(browser, lambda m: m.get("sender") == "Operator")
        for peer in (alpha, beta):
            turn = await self.next_where(peer, lambda m: m["type"] == "request")
            self.assertEqual(turn["mode"], "consult")
            self.assertEqual(turn["id"], message["id"])
        return message

    async def test_room_talk_uses_nominations_and_has_one_spokesperson(self):
        async with self.browser() as browser, self.agent() as alpha, self.agent() as beta:
            root = await self.group_setup(browser, alpha, beta)
            await send(alpha, type="reply", reply_to=root["id"], nominee="Beta", body="The smaller design is safer.")
            note = await self.next_where(browser, lambda m: m["type"] == "discussion")
            self.assertEqual(note["sender"], "Alpha")
            self.assertEqual(note["discussion_of"], root["id"])
            await send(beta, type="pass", reply_to=root["id"], seen_through=note["sequence"])
            final = await self.next_where(beta, lambda m: m["type"] == "request")
            self.assertEqual(final["mode"], "final")
            self.assertEqual(final["body"], root["body"])
            self.assertEqual(final["team_notes"], [{"sender": "Alpha", "body": "The smaller design is safer."}])
            await send(beta, type="reply", reply_to=root["id"], body="I recommend the smaller design.")
            answer = await self.next_where(browser, lambda m: m["type"] == "reply")
            self.assertEqual(answer["sender"], "Beta")
            self.assertEqual(answer["reply_to"], root["id"])
            history = self.history.snapshot()
            self.assertEqual(history[0]["delivery"], {"Alpha": "contributed", "Beta": "passed"})
            self.assertEqual(len(history), 3)

    async def test_a_peer_can_reconsider_a_new_working_note_without_a_mention(self):
        async with self.browser() as browser, self.agent() as alpha, self.agent() as beta:
            root = await self.group_setup(browser, alpha, beta)
            await send(alpha, type="pass", reply_to=root["id"], seen_through=root["sequence"])
            await self.next_where(browser, lambda m: m.get("status") == "passed")
            await send(beta, type="reply", reply_to=root["id"], nominee="Beta",
                       body="Alpha, does the smaller design handle failures?")
            note = await self.next_where(browser, lambda m: m["type"] == "discussion")
            review = await self.next_where(alpha, lambda m: m["type"] == "request")
            self.assertEqual(review["mode"], "review")
            self.assertEqual(review["id"], note["id"])
            self.assertEqual(review["question"], root["body"])
            await send(alpha, type="reply", reply_to=review["id"], nominee="Beta",
                       body="Yes, if retries write the same event ID.", seen_through=note["sequence"])
            rebuttal = await self.next_where(browser, lambda m: m.get("sender") == "Alpha")
            self.assertEqual(rebuttal["discussion_of"], root["id"])
            review_back = await self.next_where(beta, lambda m: m["type"] == "request")
            self.assertEqual(review_back["mode"], "review")
            await send(beta, type="pass", reply_to=review_back["id"], seen_through=rebuttal["sequence"])
            final = await self.next_where(beta, lambda m: m["type"] == "request")
            self.assertEqual(final["mode"], "final")
            self.assertEqual(final["id"], root["id"])
            await send(beta, type="reply", reply_to=final["id"], body="Use the smaller design with stable retry IDs.")
            answer = await self.next_where(browser, lambda m: m["type"] == "reply")
            self.assertEqual(answer["reply_to"], root["id"])

    async def test_an_available_peer_can_answer_while_another_is_still_working(self):
        with patch("server_b59ebc72.SYNTHESIS_GRACE", 0.05):
            async with self.browser() as browser, self.agent() as alpha, self.agent() as beta:
                root = await self.group_setup(browser, alpha, beta)
                await send(alpha, type="reply", reply_to=root["id"], nominee="Beta", body="A useful observation.")
                await self.next_where(browser, lambda m: m["type"] == "discussion")
                final = await self.next_where(alpha, lambda m: m["type"] == "request")
                self.assertEqual(final["mode"], "final")
                await send(alpha, type="reply", reply_to=root["id"], body="Here is my answer.")
                await self.next_where(browser, lambda m: m["type"] == "reply")
                await send(beta, type="reply", reply_to=root["id"], nominee="Beta", body="An extra note.")
                await self.next_where(browser, lambda m: m["type"] == "discussion")
                with self.assertRaises(TimeoutError):
                    await asyncio.wait_for(self.next_where(beta, lambda m: m["type"] == "request"), 0.12)
                self.assertEqual(sum(m.get("type") == "reply" for m in self.history.snapshot()), 1)

    async def test_identity_and_origin_are_required(self):
        for headers, origin in (({}, ORIGIN), (OWNER, "https://elsewhere.example")):
            with self.assertRaises(InvalidStatus) as blocked:
                async with connect(self.url, origin=origin, additional_headers=headers):
                    self.fail("unauthorized socket connected")
            self.assertEqual(blocked.exception.response.status_code, 403)

    async def test_android_socket_joins_the_same_room(self):
        android = self.url + "/android"
        with self.assertRaises(InvalidStatus) as blocked:
            async with connect(android):
                self.fail("unauthorized Android client connected")
        self.assertEqual(blocked.exception.response.status_code, 403)
        async with self.browser() as browser, self.agent() as alpha:
            await receive(browser)
            await send(alpha, type="presence", name="Alpha")
            await receive(browser)
            async with connect(android, additional_headers=OWNER) as mobile:
                snapshot = await receive(mobile)
                self.assertTrue(snapshot["participants"][0]["online"])
                await send(mobile, sender="Android", target="Alpha", body="Hello from Android")
                prompt = await receive(mobile)
                request = await receive(alpha)
                self.assertEqual(request["id"], prompt["id"])
                self.assertEqual((await receive(browser))["body"], "Hello from Android")
                await send(alpha, type="reply", reply_to=prompt["id"], body="Hello phone")
                reply = await receive(mobile)
                self.assertEqual(reply["reply_to"], prompt["id"])
                self.assertEqual(reply["body"], "Hello phone")
                self.assertEqual((await receive(mobile))["status"], "replied")

    async def test_duplicate_name_cannot_answer_for_the_agent(self):
        async with self.browser() as browser, self.agent() as alpha, self.agent() as duplicate:
            await receive(browser)
            await send(alpha, type="presence", name="Alpha")
            await receive(browser)
            await send(duplicate, type="presence", name="Alpha")
            with self.assertRaises(ConnectionClosedError) as rejected:
                await receive(duplicate)
            self.assertEqual(rejected.exception.rcvd.code, 1008)


if __name__ == "__main__":
    unittest.main()
