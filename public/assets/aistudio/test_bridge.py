"""Tests for the bridge's shared transcript and native-session bookkeeping."""

import tempfile
import unittest
from pathlib import Path

from bridge_181f97bf import RoomState, make_prompt, room_answer


class RoomStateTest(unittest.TestCase):
    def test_reconnect_retains_native_session_and_loads_news_from_everyone(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "room.sqlite"
            state = RoomState(path, "Alpha", "ws://room.example/ws")
            state.identify("first-room")
            state.append([
                {"sequence": 1, "sender": "Operator", "target": "@all", "body": "Shared note"},
                {"sequence": 2, "sender": "Beta", "target": "Alpha", "body": "@Alpha: Check the note"},
            ])
            state.remember("native-session-A", 1)
            state.db.close()

            reopened = RoomState(path, "Alpha", "ws://room.example/ws")
            try:
                self.assertEqual(reopened.room_id, "first-room")
                self.assertEqual(reopened.cursor(), 2)
                self.assertEqual(reopened.session(), ("native-session-A", 1))
                reopened.append([
                    {"sequence": 2, "sender": "Beta", "target": "Alpha", "body": "Duplicate event"},
                    {"sequence": 3, "sender": "Operator", "target": "@all", "body": "New room detail"},
                    {"sequence": 4, "sender": "Beta", "target": "Alpha", "body": "What changed?"},
                ])
                transcript, omitted = reopened.context(1, 4)
                self.assertFalse(omitted)
                self.assertEqual(len(transcript), 2)
                self.assertIn("Check the note", transcript[0])
                self.assertIn("New room detail", transcript[1])
                prompt = make_prompt("Alpha", {
                    "sender": "Beta", "target": "Alpha", "body": "What changed?",
                }, ["Alpha", "Beta"], transcript, omitted)
                self.assertIn("New room detail", prompt)
                self.assertIn('"sender": "Beta"', prompt)
                reopened.identify("different-room")
                self.assertEqual(reopened.cursor(), 0)
                self.assertEqual(reopened.session(), (None, 0))
            finally:
                reopened.db.close()

    def test_group_output_hides_passes_and_nomination_metadata(self):
        turn = {"id": "question", "mode": "consult"}
        self.assertEqual(room_answer(turn, "[[PASS]]", "session", 4, ["Beta"])["type"], "pass")
        result = room_answer(turn, "[[LEAD: beta]]\nA useful note.", "session", 4, ["Beta"])
        self.assertEqual(result["nominee"], "Beta")
        self.assertEqual(result["body"], "A useful note.")
        self.assertEqual(result["seen_through"], 4)
        for text in ("[[LEAD: Beta]]\r\nMy note.", "[[LEAD: Beta]] — My note."):
            result = room_answer(turn, text, "session", 4, ["Beta"])
            self.assertEqual(result["nominee"], "Beta")
            self.assertEqual(result["body"], "My note.")
