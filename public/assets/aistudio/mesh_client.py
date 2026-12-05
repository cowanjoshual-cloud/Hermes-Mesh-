"""Start a conversation on the private Hermes room and retrieve its reply."""

import argparse
import json
from pathlib import Path
import sys
import time
from uuid import uuid4

from websockets.exceptions import WebSocketException
from websockets.sync.client import connect


def request(config, payload):
    with connect(config["url"], open_timeout=7, close_timeout=2, max_size=128_000, proxy=None) as socket:
        socket.send(json.dumps({**payload, "agent": config["agent"], "token": config["token"]}))
        return json.loads(socket.recv(timeout=10))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="type", required=True)
    send = commands.add_parser("send", help="Send a message to another configured mesh node")
    send.add_argument("target")
    send.add_argument("body")
    send.add_argument("--id", default=None, help="Reuse the same ID to safely retry a submission")
    result = commands.add_parser("result", help="Look up a previously sent message")
    result.add_argument("id")
    result.add_argument("--wait", type=int, choices=range(0, 121), metavar="SECONDS", default=0)
    args = parser.parse_args()

    credential_path = Path.home() / ".config" / "hermes-mesh" / "agent.json"
    payload = {"type": args.type, "id": args.id or uuid4().hex}
    if args.type == "send":
        payload.update(target=args.target, body=args.body)
    try:
        config = json.loads(credential_path.read_text(encoding="utf-8"))
        deadline = time.monotonic() + getattr(args, "wait", 0)
        reply = request(config, payload)
        while reply.get("status") == "waiting" and time.monotonic() < deadline:
            time.sleep(min(3, max(0, deadline - time.monotonic())))
            reply = request(config, payload)
    except (KeyError, OSError, ValueError, WebSocketException) as error:
        # The receipt is available even if the response was lost after submission.
        print(json.dumps({"id": payload["id"], "status": "connection_error", "error": type(error).__name__}))
        return 2
    print(json.dumps(reply, ensure_ascii=False))
    return 1 if reply.get("type") == "agent_error" else 0


if __name__ == "__main__":
    sys.exit(main())
