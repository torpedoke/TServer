"""Exercise the real protocol entry while no compatible game room is available.

Requires :server-launcher:installDist and TSERVER_GAME_DIR. Uses isolated test homes
and local sockets; a synthetic client does not prove native client UI behavior.
"""
import importlib.util
import os
from pathlib import Path
import socket
import struct
import subprocess

spec = importlib.util.spec_from_file_location("deployment_smoke", Path(__file__).with_name("test-room-deployment.py"))
d = importlib.util.module_from_spec(spec)
spec.loader.exec_module(d)


def connect(entry):
    client = socket.create_connection(("127.0.0.1", entry), timeout=5)
    client.settimeout(20)
    client.sendall(d.frame(160, d.utf("com.corrodinggames.rts") + struct.pack(">i", 4)))
    assert d.receive(client)[0] == 161
    client.sendall(d.registration_frame())
    return client


def waiting(client):
    kind, body = d.receive(client)
    assert kind == 117, f"expected waiting question, got {kind}"
    version, question, length = struct.unpack(">biH", body[:7])
    text = body[7:7 + length].decode("utf-8")
    assert version == 1 and question > 0
    assert "等待" in text and "cancel" in text
    return question


def answer(client, question, text):
    client.sendall(d.frame(118, struct.pack(">bi", 1, question) + d.utf(text)))


def redirected(client, game):
    client.settimeout(25)
    while True:
        kind, body = d.receive(client)
        if kind == 178:
            length = struct.unpack(">H", body[10:12])[0]
            address = body[12:12 + length].decode("utf-8")
            assert address.startswith(f"127.0.0.1:{game}/")
            return
        if kind == 108:
            client.sendall(d.frame(109, body[:8] + bytes([1, 60])))
        else:
            raise AssertionError(f"unexpected packet while waiting: {kind}")


def main():
    assert os.getenv("TSERVER_GAME_DIR"), "Set TSERVER_GAME_DIR"
    a, b, entry, game = [d.port() for _ in range(4)]
    peer = dict(cluster="test", server="b", url=f"http://127.0.0.1:{b}", tokenEnv="TSERVER_SMOKE_TOKEN")
    processes = []
    try:
        processes.append((a, *d.launch("a", a, [dict(id="entry", port=entry, role="ENTRY", backend="PROTOCOL",
                                                       content="base", routePool="default")], [peer])))
        d.wait(lambda: d.rpc(a, "directory")["value"])
        with connect(entry) as cancelled:
            question = waiting(cancelled)
            answer(cancelled, question, "cancel")
            assert cancelled.recv(1) == b"", "cancel did not close the entry connection"
        with connect(entry) as unanswered, connect(entry) as client:
            waiting(unanswered)
            first = waiting(client)
            answer(client, first, "hi")
            next_question = waiting(client)
            assert next_question > first
            client.settimeout(4.5)
            try:
                kind, _ = d.receive(client)
                raise AssertionError(f"unexpected duplicate or packet while waiting: {kind}")
            except socket.timeout:
                pass
            processes.append((b, *d.launch("b", b, [dict(id="game", port=game, content="base", pools=["default"])], [])))
            redirected(client, game)
            redirected(unanswered, game)
        print("PASS: answers produce a new question; unanswered questions stay stable; cancel disconnects; both clients redirect")
        print("Artifacts:", d.RUN)
    finally:
        for control, process, log in reversed(processes):
            try:
                try:
                    d.rpc(control, "shutdown")
                except OSError:
                    pass
                process.wait(timeout=30)
                assert process.returncode == 0
            except (OSError, subprocess.TimeoutExpired):
                if os.name == "nt":
                    subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                else:
                    process.terminate()
                process.wait(timeout=30)
            finally:
                log.close()


if __name__ == "__main__":
    main()
