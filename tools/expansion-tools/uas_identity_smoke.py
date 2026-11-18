"""Exercise Maker room cosmetics with two native TCP connections, the original JAR and a local UAS fixture."""
import base64
from contextlib import ExitStack, closing
import os
from pathlib import Path
import secrets
import subprocess
import time
from urllib.parse import parse_qs, unquote, urlsplit

import socket_smoke as wire
from zone_heartbeat_smoke import Platform, arguments, running_zone


class IdentityPlatform(Platform):
    def __init__(self):
        super().__init__()
        self.publications = []
        self.revoked = []
        self.new_ticket()

    def new_ticket(self):
        self.nonce = secrets.token_hex(16)
        self.challenge = secrets.token_hex(32)
        self.observer_token = secrets.token_hex(32)
        self.ticket = secrets.token_hex(32)
        self.private_values.extend((self.ticket, self.observer_token))
        self.created = None
        self.consumed = False

    def request(self, method, path, body):
        if (method, path) == ("POST", "/api/v1/identity/challenges"):
            if (self.created or body.get("client_nonce") != self.nonce
                    or not body.get("room_instance_id") or not body.get("connection_id")):
                return None
            self.created = body
            return dict(challenge_id=self.challenge, observer_token=self.observer_token,
                        expires_at=int(time.time()) + 30)
        if (method, path) == ("POST", "/api/v1/identity/consume"):
            if not self.created or self.consumed or body != dict(challenge_id=self.challenge, ticket=self.ticket):
                return None
            self.consumed = True
            return dict(account_id="4815", expires_at=int(time.time()) + 90)
        parts = urlsplit(path)
        segments = [unquote(part) for part in parts.path.split("/")]
        if method == "PUT" and segments[:5] == ["", "api", "v1", "identity", "rooms"] and segments[6:] == ["members"]:
            self.publications.append((segments[5], body))
            return {}
        if method == "DELETE" and segments[:5] == ["", "api", "v1", "identity", "connections"] and len(segments) == 6:
            self.revoked.append((parse_qs(parts.query).get("room_instance_id", []), segments[5]))
            return {}
        return super().request(method, path, body)


def register(player, name, port, facts, args):
    token = secrets.token_bytes(32)
    lease = wire.string(facts["scope"]) + token
    content = lease + wire.string(facts["revision"])
    for operation in (6, 13):  # RESERVE followed by CONTENT_READY
        if wire.direct(port, operation, content)[0] != 7:
            raise AssertionError("Real v4 reservation/ready failed")

    def hashes(one, two):
        engine = args.engine.resolve()
        classpath = os.pathsep.join((str(engine / "game-lib.jar"), str(engine / "libs/*")))
        result = subprocess.run([str(args.java.resolve()), "-cp", classpath,
                                 str(Path(__file__).with_name("HandshakeProbe.java")), str(one), str(two)],
                                capture_output=True, check=True, text=True, creationflags=wire.FLAGS, timeout=20)
        fields = dict(line.split("=", 1) for line in result.stdout.splitlines() if line.startswith("HASH"))
        return [base64.b64decode(fields[key]).decode() for key in ("HASH1", "HASH2")]

    player.register(name, "txjsmd4_" + token.hex(), facts["checksum"], hashes)

    def admitted():
        kind, data = wire.direct(port, 8, lease)
        if kind != 7:
            return False
        state = wire.Reader(data)
        state.s()
        state.q()
        state.q()
        return state.s() == "admitted"

    wire.wait(admitted, timeout=15)


def chat(client, message):
    client.send(140, wire.utf(message) + b"\0")


def hello(owner, platform):
    chat(owner, ".txjsid hello " + platform.nonce)
    expected = f"[RWJSID1] {platform.nonce} {platform.challenge} {platform.observer_token}"
    owner.take(141, lambda data: wire.java_text(data)[0] == expected)


def prove(owner, platform):
    first = len(platform.publications)
    chat(owner, ".txjsid prove " + platform.ticket)
    wire.wait(lambda: any(body["members"] for _, body in platform.publications[first:]), timeout=15)
    room, verified = next((room, body) for room, body in platform.publications[first:] if body["members"])
    members = verified["members"]
    if (not platform.consumed or room != platform.created["room_instance_id"] or len(members) != 1
            or members[0].get("connection_id") != platform.created["connection_id"]
            or members[0].get("name") != "CosmeticOwner" or not isinstance(members[0].get("slot"), int)):
        raise AssertionError("Published appearance roster does not identify the verified connection")
    return room, verified["revision"]


def await_revocation(platform, room, revision, first):
    connection = platform.created["connection_id"]
    wire.wait(lambda: ([room], connection) in platform.revoked[first:] and
              any(r == room and b["revision"] > revision and not b["members"]
                  for r, b in platform.publications), timeout=15)


def main():
    args = arguments(__doc__)
    platform = IdentityPlatform()
    with running_zone(args, platform, with_expansion=True) as (port, facts), ExitStack() as clients:
        owner = clients.enter_context(closing(wire.Client(port)))
        register(owner, "CosmeticOwner", port, facts, args)
        guest = clients.enter_context(closing(wire.Client(port)))
        register(guest, "CosmeticGuest", port, facts, args)
        wire.wait(lambda: any(h.get("available") and h.get("current_players") == 2
                              and h.get("loaded_expansion_sha256") == facts["sha256"]
                              for h in platform.heartbeats), timeout=20)
        hello(owner, platform)
        if any(body["members"] for _, body in platform.publications):
            raise AssertionError("Unverified connection entered published appearance roster")

        # This connection has no challenge. Its marker also bounds the preceding TCP command.
        chat(guest, ".txjsid prove " + platform.ticket)
        marker = "loopback_" + secrets.token_hex(8)
        chat(guest, marker)

        def guest_barrier(data):
            text = wire.java_text(data)[0]
            if platform.observer_token in text or platform.ticket in text:
                raise AssertionError("Private identity data reached the guest")
            return text == marker

        guest.take(141, guest_barrier)
        if platform.consumed:
            raise AssertionError("Guest consumed another connection's challenge")
        room, revision = prove(owner, platform)
        first = len(platform.revoked)
        chat(owner, ".txjsid clear")
        await_revocation(platform, room, revision, first)
        # A fresh connection with the same nickname must obtain its own verified membership.
        owner.close()
        wire.wait(lambda: platform.heartbeats[-1].get("current_players") == 1, timeout=15)
        platform.new_ticket()
        rejoined = clients.enter_context(closing(wire.Client(port)))
        register(rejoined, "CosmeticOwner", port, facts, args)
        wire.wait(lambda: platform.heartbeats[-1].get("current_players") == 2, timeout=15)
        hello(rejoined, platform)
        if platform.publications[-1][1]["members"]:
            raise AssertionError("Reconnected nickname inherited its previous appearance")
        room, revision = prove(rejoined, platform)
        first = len(platform.revoked)
        rejoined.close()
        await_revocation(platform, room, revision, first)
    print("PASS private challenge, two-player heartbeat, proof, verified roster, clear, reconnect and disconnect")


if __name__ == "__main__":
    main()
