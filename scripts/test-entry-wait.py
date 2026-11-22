"""Exercise the bundled and an independent SDK-only entry policy over real sockets.

Requires :server-launcher:installDist and TSERVER_GAME_DIR. Uses isolated test homes
and local sockets; a synthetic client does not prove native client UI behavior.
"""
import importlib.util
import os
from pathlib import Path
import socket
import struct
import subprocess
import zipfile

from release_common import parse_api_level

spec = importlib.util.spec_from_file_location("deployment_smoke", Path(__file__).with_name("test-room-deployment.py"))
d = importlib.util.module_from_spec(spec)
spec.loader.exec_module(d)


def install_alternate_entry(home):
    classes = d.RUN / "probe-classes"
    classes.mkdir()
    sdk, = (p for p in (d.ROOT / "dist/plugin-api").glob("*.jar") if not p.name.endswith("-sources.jar"))
    source = d.ROOT / "scripts/probes/AlternateEntryProbe.java"
    subprocess.run(["javac", "-proc:none", "-encoding", "UTF-8", "-classpath", str(sdk),
                    "-d", str(classes), str(source)], check=True)
    plugins = home / "plugins"
    plugins.mkdir(parents=True)
    with zipfile.ZipFile(plugins / "entry-choice-probe.jar", "w") as jar:
        for path in classes.rglob("*.class"):
            jar.write(path, path.relative_to(classes).as_posix())
        api_level = parse_api_level(d.ROOT)["current"]
        jar.writestr("tserver-plugin.properties",
                     f"id=entry-choice-probe\nname=Practice entry\nversion=1\nauthor=TServer test\napi-version={api_level}\n"
                     "main=example.probe.AlternateEntryProbe\nroom-components=true\n"
                     "room.components.ids=entry-choice-probe.practice\n"
                     "room-capabilities.required=core.connection@1,core.entry.routing@1\n")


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
    assert "cancel" in text, f"question needs a cancellation option: {text!r}"
    return question


def answer(client, question, text):
    client.sendall(d.frame(118, struct.pack(">bi", 1, question) + d.utf(text)))


def main():
    assert os.getenv("TSERVER_GAME_DIR"), "Set TSERVER_GAME_DIR"
    a, b, c, entry, game, practice_entry, practice_game, bare_entry = [d.port() for _ in range(8)]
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
            answer(client, first, "default")
            next_question = waiting(client)
            assert next_question > first
            client.settimeout(4.5)
            try:
                kind, _ = d.receive(client)
                raise AssertionError(f"unexpected duplicate or packet while waiting: {kind}")
            except socket.timeout:
                pass
            processes.append((b, *d.launch("b", b, [dict(id="game", port=game, content="base", pools=["default"]),
                                                    dict(id="practice", port=practice_game, content="base", pools=["practice"])], [])))
            d.receive_managed_redirect(client, game)
            d.receive_managed_redirect(unanswered, game)
        print("PASS: answers produce a new question; unanswered questions stay stable; cancel disconnects; both clients redirect")
        install_alternate_entry(d.RUN / "c")
        config = ("plugins.disabled=tserver-entry-flow\n"
                  "room.spec.components=core.entry.services,entry-choice-probe.practice\n"
                  "room.spec.grants.entry-choice-probe.consume=core.connection@1,core.entry.routing@1\n")
        bare_config = "plugins.disabled=tserver-entry-flow,entry-choice-probe\n"
        processes.append((c, *d.launch("c", c, [dict(id="entry", port=practice_entry, role="ENTRY", backend="PROTOCOL",
                                                     content="base", routePool="unused"),
                                               dict(id="bare", port=bare_entry, role="ENTRY", backend="PROTOCOL",
                                                    content="base", routePool="practice")], [peer],
                                        room_configs={"entry-0": config, "bare-0": bare_config})))
        d.wait(lambda: {r["spec"] for r in d.rpc(c, "directory")["value"] if r["lifecycle"] == "READY"}
               == {"entry-0", "bare-0"})
        d.wait(lambda: d.source_has_game("c", "practice-0"))
        with connect(practice_entry) as client:
            d.receive_managed_redirect(client, practice_game)
        print("PASS: independent SDK-only entry selects practice with the default flow disabled and receives a managed redirect")
        with connect(bare_entry) as client:
            d.wait(lambda: any(r["spec"] == "bare-0" and len(r["connections"]) == 1
                               for r in d.rpc(c, "directory")["value"]))
            client.settimeout(2)
            try:
                kind, _ = d.receive(client)
                raise AssertionError(f"unexpected packet from listener-only entry: {kind}")
            except socket.timeout:
                pass
        print("PASS: listener-only entry registers connections without asking questions or redirecting")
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
