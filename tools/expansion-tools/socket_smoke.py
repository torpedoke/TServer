#!/usr/bin/env python3
"""Explicit local official115 fixture only. No production deployment or upstream credentials."""
import argparse
import base64
import json
import os
from pathlib import Path
import queue
import secrets
import shutil
import socket
import struct
import subprocess
import threading
import time
import urllib.error
import urllib.request

import game_expansion as tool

FLAGS = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0


def utf(value):
    data = value.encode("utf-8"); return struct.pack(">H", len(data)) + data


def java_text(data, offset=0):
    size = struct.unpack_from(">H", data, offset)[0]
    return data[offset + 2:offset + 2 + size].decode("utf-8"), offset + 2 + size


def string(value):
    data = value.encode("utf-8"); return struct.pack(">i", len(data)) + data


def exact(sock, count):
    out = b""
    while len(out) < count:
        data = sock.recv(count - len(out))
        if not data: raise OSError("Unexpected EOF")
        out += data
    return out


def direct(port, kind, body=b"", version=4):
    with socket.create_connection(("127.0.0.1", port), timeout=5) as connection:
        connection.sendall(f"TXJSMD{version}\n".encode("ascii") + struct.pack(">ii", len(body), kind) + body)
        length, result = struct.unpack(">ii", exact(connection, 8))
        assert 0 <= length <= tool.MAX_ARCHIVE + 48
        return result, exact(connection, length)


class Reader:
    def __init__(self, data): self.data, self.offset = data, 0
    def take(self, size):
        out = self.data[self.offset:self.offset + size]; assert len(out) == size; self.offset += size; return out
    def i(self): return struct.unpack(">i", self.take(4))[0]
    def q(self): return struct.unpack(">q", self.take(8))[0]
    def s(self): return self.take(self.i()).decode("utf-8")


def manifest(port):
    kind, data = direct(port, 1)
    if kind == 4: raise OSError(Reader(data).s())
    assert kind == 2
    r = Reader(data)
    version, game, scope, status = r.i(), r.s(), r.s(), r.s()
    lobby, checksum, count = r.take(1), r.q(), r.i()
    for _ in range(count): r.s(); r.q(); r.take(32)
    instance, phase, capabilities = r.s(), r.s(), r.i()
    revision = r.s()
    result = dict(version=version, game=game, scope=scope, status=status, lobby=lobby == b"\1", checksum=checksum,
                  instance=instance, phase=phase, capabilities=capabilities, revision=revision)
    if revision: result.update(name=r.s(), media=r.s(), package_version=r.s(), size=r.q(), sha256=r.take(32).hex())
    assert r.offset == len(data)
    return result


def wait(read, accept=lambda x: bool(x), timeout=60):
    until, last = time.monotonic() + timeout, None
    while time.monotonic() < until:
        try:
            last = read()
            if accept(last): return last
        except (OSError, ValueError): pass
        time.sleep(.1)
    raise AssertionError("Probe timed out: " + str(last))


class Client:
    def __init__(self, port, fingerprint=None):
        self.socket = socket.create_connection(("127.0.0.1", port), timeout=5)
        self.socket.settimeout(1)
        self.queue = queue.Queue(); self.saved = []; self.closed = False
        self.fingerprint = fingerprint or secrets.token_hex(16)
        self.thread = threading.Thread(target=self.read, daemon=True); self.thread.start()
    def send(self, kind, data): self.socket.sendall(struct.pack(">ii", len(data), kind) + data)
    def read(self):
        pending = b""
        try:
            while not self.closed:
                try: data = self.socket.recv(65536)
                except socket.timeout: continue
                if not data: return
                pending += data
                while len(pending) >= 8:
                    size, kind = struct.unpack_from(">ii", pending)
                    assert 0 <= size <= 2 * 1024 ** 2
                    if len(pending) < size + 8: break
                    body, pending = pending[8:size + 8], pending[size + 8:]
                    if kind == 108: self.send(109, body[:8] + b"\1\x3c")
                    else: self.queue.put((kind, body))
        except OSError: pass
    def take(self, kind, accept=lambda body: True):
        until = time.monotonic() + 10
        while time.monotonic() < until:
            try: found, body = self.queue.get(timeout=.1)
            except queue.Empty: continue
            if found == kind and accept(body): return body
        raise AssertionError(f"Native packet {kind} not received")
    def register(self, name, query, checksum, hashes):
        self.send(160, utf("com.corrodinggames.rts") + struct.pack(">iii", 4, 176, 2) +
                  (b"\1" + utf(query) if query else b"\0") + utf(name) + utf("en") + utf(""))
        body = self.take(161)
        _, offset = java_text(body)
        _, offset = java_text(body, offset + 12)
        _, offset = java_text(body, offset)
        one, two = struct.unpack_from(">ii", body, offset)
        first, second = hashes(one, two)
        self.send(110, utf("com.corrodinggames.rts") + struct.pack(">iii", 5, 176, 176) + utf(name) + b"\0" + utf("PC") +
                  utf(self.fingerprint) + struct.pack(">i", checksum) + utf(first) + utf(second))
    def close(self):
        self.closed = True
        try: self.socket.shutdown(socket.SHUT_RDWR)
        except OSError: pass
        self.socket.close(); self.thread.join(timeout=2)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--tserver", type=Path, required=True); p.add_argument("--engine", type=Path, required=True)
    p.add_argument("--java-home", type=Path, required=True)
    args = p.parse_args()
    source, engine, jdk = args.tserver.resolve(), args.engine.resolve(), args.java_home.resolve()
    run = source / "build" / ("expansion-socket-" + time.strftime("%Y%m%dT%H%M%S") + "-" + secrets.token_hex(3))
    run.mkdir(parents=True)
    print("EVIDENCE=" + str(run), flush=True)
    home, runtime = run / "server", run / "runtime"
    home.mkdir(); runtime.mkdir(); (home / "config").mkdir()
    with socket.socket() as available: available.bind(("127.0.0.1", 0)); port = available.getsockname()[1]
    with socket.socket() as available: available.bind(("127.0.0.1", 0)); http_port = available.getsockname()[1]
    mod = run / "mod"; mod.mkdir(); (mod / "mod-info.txt").write_text("[mod]\ntitle: Expansion socket\ndescription: Local probe\n", "utf-8")
    theme = run / "theme"; theme.mkdir()
    (theme / "theme.toml").write_text('[theme]\nid="probe-theme"\nname="Probe"\nversion="1.0.0"\n[personalization]\nplatformPackId="22222222-2222-2222-2222-222222222222"\n[personalization.slots."room.player.frame".variants.gold]\nborderColor="#FFD700"\n', "utf-8")
    archive = run / "content.zip"
    tool.build(type("Args", (), dict(game_app_id="11111111-1111-1111-1111-111111111111", name="Socket expansion", version="1.0.0", mod=["probe=" + str(mod)], theme=str(theme), output=str(archive)))())
    pointer = run / "spec.txt"
    tool.prepare(type("Args", (), dict(archive=str(archive), home=str(home), platform_url=None, spec_pointer=str(pointer)))())
    spec = pointer.read_text("utf-8").strip()
    (home / "config/server.properties").write_text(f"server.port={port}\nroom.auto_open=true\nmods.enabled=ordinary_only\nmods.sync.enabled=true\nmods.sync.bind=127.0.0.1\nmods.sync.port={http_port}\nmods.sync.advertise_host=127.0.0.1\nroom.return.empty_grace_seconds=0\nplugins.disabled=tserver-auto-start\n", "utf-8")
    shutil.copytree(engine / "assets", runtime / "assets", ignore=shutil.ignore_patterns("builtin_mods_enabled"))
    (runtime / "assets/builtin_mods_enabled").mkdir()
    classes = run / "classes"; classes.mkdir()
    extension = ".exe" if os.name == "nt" else ""
    java, javac = jdk / ("bin/java" + extension), jdk / ("bin/javac" + extension)
    subprocess.run([str(javac), "-d", str(classes), str(Path(__file__).with_name("HandshakeProbe.java"))], check=True, creationflags=FLAGS)
    def hashes(one, two):
        cp = os.pathsep.join((str(classes), str(engine / "game-lib.jar"), str(engine / "libs/*")))
        result = subprocess.run([str(java), "-cp", cp, "HandshakeProbe", str(one), str(two)], check=True, capture_output=True, text=True, creationflags=FLAGS)
        values = dict(line.split("=", 1) for line in result.stdout.splitlines() if line.startswith("HASH"))
        return [base64.b64decode(values[key]).decode() for key in ("HASH1", "HASH2")]
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith("TSERVER_")}
    env.update(TSERVER_HOME=str(home), TSERVER_GAME_DIR=str(engine), TSERVER_ENGINE_WORKER="1", TSERVER_PREPARED_CONTENT=spec)
    summary = dict(scope="real official115 engine and native TCP, independent expansion producer and generic prepared content", graphical_clients_tested=False, production_deployed=False, checks=[])
    clients = []
    with (run / "process.log").open("wb") as log:
        process = subprocess.Popen([str(java), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", str(source / "server-launcher/build/install/tserver/lib/*"), "tserver.launcher.MainKt"],
                                   env=env, cwd=runtime, stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT, creationflags=FLAGS)
        try:
            facts = wait(lambda: manifest(port), lambda m: m["status"] == "ready" and m["phase"] == "lobby")
            assert facts["revision"] == tool.sha(archive) == facts["sha256"] and facts["size"] == archive.stat().st_size
            assert facts["capabilities"] & 2
            summary["checks"].append("actual engine loads only prepared mod IDs despite conflicting ordinary mods.enabled; v4 ready exact archive/art/version")
            for old in (1, 2, 3):
                kind, body = direct(port, 1, version=old); assert kind == 4 and Reader(body).s() == "UPGRADE_REQUIRED"
            summary["checks"].append("old Direct versions cannot obtain a mod-only manifest")
            for api_path in ("/api/v1/rooms/probe", "/api/v1/rooms/probe/peers/probe", "/api/v1/files/" + facts["sha256"]):
                try:
                    urllib.request.urlopen(f"http://127.0.0.1:{http_port}" + api_path, timeout=5)
                    raise AssertionError("Legacy HTTP unexpectedly accepted required content")
                except urllib.error.HTTPError as error:
                    assert error.code == 409 and json.load(error)["error"] == "upgrade_required"
            summary["checks"].append("legacy HTTP manifest, Presence and individual-file paths all reject required content with upgrade_required")
            kind, data = direct(port, 3, bytes.fromhex(facts["sha256"]) + struct.pack(">q", 0)); assert kind == 5
            r = Reader(data); assert r.q() == facts["size"] and r.q() == 0 and r.take(32).hex() == facts["sha256"]
            assert r.take(facts["size"]) == archive.read_bytes()
            kind, data = direct(port, 3, bytes.fromhex(facts["sha256"]) + struct.pack(">q", 7)); assert kind == 5
            assert data[48:] == archive.read_bytes()[7:]
            summary["checks"].append("same game port streams verified whole archive and exact resumed offset")
            token = secrets.token_bytes(32); body = string(facts["scope"]) + token
            kind, reserved = direct(port, 6, body + string(facts["revision"])); assert kind == 7, Reader(reserved).s()
            client = Client(port); clients.append(client)
            client.register("NotReady", "txjsmd4_" + token.hex(), facts["checksum"], hashes)
            time.sleep(.5)
            kind, state = direct(port, 8, body); assert kind == 7
            r = Reader(state); r.s(); r.q(); r.q(); assert r.s() != "admitted"
            client.close(); clients.remove(client)
            direct(port, 9, body)
            summary["checks"].append("native register without CONTENT_READY cannot become admitted")
            bad_token = secrets.token_bytes(32); bad_body = string(facts["scope"]) + bad_token
            assert direct(port, 6, bad_body + string(facts["revision"]))[0] == 7
            assert direct(port, 13, bad_body + string(facts["revision"]))[0] == 7
            invalid = Client(port); clients.append(invalid)
            invalid.register("WrongChecksum", "txjsmd4_" + bad_token.hex(), facts["checksum"] ^ 1, hashes)
            time.sleep(.5)
            kind, state = direct(port, 8, bad_body)
            if kind == 7:
                r = Reader(state); r.s(); r.q(); r.q(); assert r.s() != "admitted"
            else: assert kind == 4
            invalid.close(); clients.remove(invalid); direct(port, 9, bad_body)
            summary["checks"].append("CONTENT_READY does not exempt original official unit checksum; mismatched native registration cannot be admitted")
            token = secrets.token_bytes(32); body = string(facts["scope"]) + token
            assert direct(port, 6, body + string(facts["revision"]))[0] == 7
            assert direct(port, 13, body + string(facts["revision"]))[0] == 7
            client = Client(port); clients.append(client)
            client.register("ExpansionReady", "txjsmd4_" + token.hex(), facts["checksum"], hashes)
            def admitted():
                kind, data = direct(port, 8, body)
                if kind != 7: return False
                r = Reader(data); r.s(); r.q(); r.q(); return r.s() == "admitted"
            wait(admitted)
            grant = wait(lambda: direct(port, 11, body), lambda result: result[0] == 12, timeout=10)
            grant_reader = Reader(grant[1]); assert grant_reader.s() == facts["instance"]
            resume_secret = grant_reader.take(32)
            summary["checks"].append("actual native register after exact ready receipt reaches ledger admitted and receives independent resume credential")
            client.send(140, utf("Expansion socket still works") + b"\0")
            client.take(141, lambda value: "Expansion socket still works" in java_text(value)[0])
            summary["checks"].append("ordinary game chat remains operational after required-content native admission")
            other_token = secrets.token_bytes(32); other_body = string(facts["scope"]) + other_token
            assert direct(port, 6, other_body + string(facts["revision"]))[0] == 7
            assert direct(port, 13, other_body + string(facts["revision"]))[0] == 7
            other = Client(port); clients.append(other)
            other.register("OtherPlayer", "txjsmd4_" + other_token.hex(), facts["checksum"], hashes)
            def other_admitted():
                kind, data = direct(port, 8, other_body)
                if kind != 7: return False
                r = Reader(data); r.s(); r.q(); r.q(); return r.s() == "admitted"
            wait(other_admitted)
            direct(port, 9, body); direct(port, 9, other_body)
            process.stdin.write(b"start\n"); process.stdin.flush()
            running = wait(lambda: manifest(port), lambda m: m["phase"] == "match", timeout=30)
            assert running["revision"] == facts["revision"]
            nonce = secrets.token_bytes(16)
            check_body = string(running["scope"]) + resume_secret + nonce
            assert direct(port, 14, check_body)[0] == 4
            early = Client(port, client.fingerprint); clients.append(early)
            early.register("ExpansionReady", "txjsmd4r_" + resume_secret.hex() + "_" + nonce.hex(), facts["checksum"], hashes)
            time.sleep(.5)
            assert direct(port, 14, check_body)[0] == 4
            early.close(); clients.remove(early)
            summary["checks"].append("new resume nonce cannot mistake the still-online previous connection for this attempt admission")
            fingerprint = client.fingerprint
            client.close(); clients.remove(client)
            time.sleep(.8)
            nonce = secrets.token_bytes(16)
            check_body = string(running["scope"]) + resume_secret + nonce
            restored = Client(port, fingerprint); clients.append(restored)
            restored.register("ExpansionReady", "txjsmd4r_" + resume_secret.hex() + "_" + nonce.hex(), facts["checksum"], hashes)
            def restored_admitted():
                kind, data = direct(port, 14, check_body)
                if kind != 7: return False
                r = Reader(data); r.s(); r.q(); r.q(); return r.s() == "admitted"
            wait(restored_admitted, timeout=20)
            assert direct(port, 14, string(running["scope"]) + resume_secret + secrets.token_bytes(16))[0] == 4
            summary["checks"].append("real native in-match restore reclaims original slot and CHECK_RESUME confirms only its completed nonce without ordinary reservation")
            summary["status"] = "PASS"
        finally:
            for client in clients: client.close()
            if process.poll() is None:
                try: process.stdin.write(b"shutdown\n"); process.stdin.flush(); process.wait(timeout=20)
                except (OSError, subprocess.TimeoutExpired): process.terminate(); process.wait(timeout=10)
            text = (run / "process.log").read_text("utf-8", errors="replace")
            assert "txjsmd4_" + (token.hex() if 'token' in locals() else "unavailable") not in text
            tool.atomic_json(run / "summary.json", summary)
    print(json.dumps(summary, ensure_ascii=False))


if __name__ == "__main__": main()
