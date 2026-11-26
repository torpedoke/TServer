"""Real JVM/HTTP/TCP smoke test; intentionally does not count as a real game-client acceptance test.
Run after :server-launcher:installDist. TSERVER_GAME_DIR must name a prepared official115 engine.
"""
import json
import os
import pathlib
import socket
import struct
import subprocess
import time
import urllib.request
import uuid
import shutil

ROOT = pathlib.Path(__file__).resolve().parents[1]
RUN = ROOT / "build" / "deployment-smoke" / uuid.uuid4().hex
TOKEN = uuid.uuid4().hex + uuid.uuid4().hex
WEB_PORTS = {}


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def source_has_game(name, spec=None):
    request = urllib.request.Request(f"http://127.0.0.1:{WEB_PORTS[name]}/admin/api/v1/status",
                                     headers={"Authorization": "Bearer " + TOKEN})
    with urllib.request.urlopen(request, timeout=5) as response:
        rooms = json.load(response)["rooms"]
    return any(r["role"] == "GAME" and r["phase"] == "LOBBY" and r["admission"] == "OPEN"
               and (spec is None or r["specId"] == spec) for r in rooms)


def rpc(control_port, op, **body):
    body.update(version=1, op=op, requestId=str(uuid.uuid4()))
    request = urllib.request.Request(f"http://127.0.0.1:{control_port}/v1/rooms", json.dumps(body).encode(),
                                     {"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=3) as response:
        result = json.load(response)
    deadline = time.monotonic() + 12
    while result["status"] == "OUTCOME_UNKNOWN" and time.monotonic() < deadline:
        time.sleep(.15)
        query = dict(version=1, op="operation", requestId=str(uuid.uuid4()), operationId=body["requestId"])
        request = urllib.request.Request(f"http://127.0.0.1:{control_port}/v1/rooms", json.dumps(query).encode(),
                                         {"Authorization": "Bearer " + TOKEN})
        with urllib.request.urlopen(request, timeout=3) as response:
            result = json.load(response)
    return result


def wait(predicate, seconds=90):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            value = predicate()
            if value:
                return value
        except (OSError, ValueError, KeyError):
            pass
        time.sleep(.25)
    raise AssertionError("Timed out; inspect " + str(RUN))


def worker_plugins(control_port, room):
    target = {key: room[key] for key in ("cluster", "server", "instance")}

    def fresh_plugins():
        report = rpc(control_port, "room-diagnostics", target=target)["value"]
        if report["availability"] != "AVAILABLE" or report["quality"] != "FRESH":
            return None
        assert report["target"] == target and report["spec"] == room["spec"]
        snapshot, = report["rooms"]
        assert snapshot["room"] == target
        return {plugin["id"]: plugin for plugin in snapshot["plugins"]}

    return wait(fresh_plugins)


def launch(name, control, rooms, peers, coordinator=None, extra_environment=None, room_configs=None):
    home = RUN / name
    home.mkdir(parents=True, exist_ok=True)
    for spec_id, properties in (room_configs or {}).items():
        config = home / "rooms" / spec_id / "config"
        config.mkdir(parents=True, exist_ok=True)
        config_file = config / "server.properties"
        if not config_file.exists():
            config_file.write_text(properties, encoding="utf-8")
    web = port()
    WEB_PORTS[name] = web
    (home / "config").mkdir(exist_ok=True)
    (home / "config/web.properties").write_text(f"web.enabled=true\nweb.bind=127.0.0.1\nweb.port={web}\nweb.token={TOKEN}\n", encoding="utf-8")
    (home / "plugins").mkdir(exist_ok=True)
    admin = next((ROOT / "plugins/admin-panel/build/libs").glob("*.jar"))
    shutil.copy2(admin, home / "plugins" / admin.name)
    # These fixtures use the game listener; a single GAME template would also bind HTTP at gamePort + 2.
    templates = [({"modSyncPort": 0, **room} if room.get("backend", "OFFICIAL") == "OFFICIAL" else room)
                 for room in rooms]
    config = dict(cluster="test", server=name, publicHost="127.0.0.1", controlPort=control,
                  tokenEnv="TSERVER_SMOKE_TOKEN", rooms=templates, peers=peers)
    if coordinator is not None:
        config["coordinator"] = coordinator
    config_file = home / "deployment.json"
    config_file.write_text(json.dumps(config), encoding="utf-8")
    environment = os.environ.copy()
    environment.update(TSERVER_HOME=str(home), TSERVER_DEPLOYMENT=str(config_file), TSERVER_SMOKE_TOKEN=TOKEN)
    environment.update(extra_environment or {})
    classpath = os.pathsep.join(str(p) for p in (ROOT / "server-launcher/build/install/tserver/lib").glob("*.jar"))
    assert classpath, "Run :server-launcher:installDist first"
    log = open(home / "application.log", "ab")
    process = subprocess.Popen(["java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", classpath, "tserver.launcher.MainKt"],
                               env=environment, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT)
    return process, log


def frame(kind, body=b""):
    return struct.pack(">ii", len(body), kind) + body


def utf(text):
    data = text.encode("utf-8")
    return struct.pack(">H", len(data)) + data


def registration_frame():
    """Official schema 5 metadata for a non-auth probe; fixed ASCII, no password."""
    body = (utf("com.corrodinggames.rts") + struct.pack(">iii", 5, 176, 176)
            + utf("TServerProbe") + b"\x00" + utf("com.corrodinggames.rts.java")
            + utf("tserver-probe-fingerprint") + struct.pack(">i", 0)
            + utf("") + utf(""))
    return frame(110, body)


def receive(sock):
    def read(size):
        data = b""
        while len(data) < size:
            chunk = sock.recv(size - len(data))
            if not chunk:
                raise AssertionError("Entry closed before redirect")
            data += chunk
        return data
    size, kind = struct.unpack(">ii", read(8))
    return kind, read(size)


def receive_managed_redirect(client, *ports, allow_questions=False):
    deadline = time.monotonic() + 25
    expected = {f"127.0.0.1:{port}" for port in ports}
    while (remaining := deadline - time.monotonic()) > 0:
        client.settimeout(remaining)
        kind, body = receive(client)
        if kind == 178:
            length, = struct.unpack_from(">H", body, 10)
            assert length == len(body) - 12
            address, _, token = body[12:].decode("utf-8").partition("/")
            assert address in expected and token, "unexpected redirect address or missing handoff token"
            return
        if kind == 108:
            client.sendall(frame(109, body[:8] + bytes([1, 60])))
        elif kind != 117 or not allow_questions:
            raise AssertionError(f"unexpected packet while waiting for redirect: {kind}")
    raise AssertionError("timed out waiting for managed redirect")


def main():
    assert os.getenv("TSERVER_GAME_DIR"), "Set TSERVER_GAME_DIR"
    a, b, entry, game1, game2, lobby = [port() for _ in range(6)]
    peer = dict(cluster="test", server="b", url=f"http://127.0.0.1:{b}", tokenEnv="TSERVER_SMOKE_TOKEN")
    processes = []
    try:
        disabled = "tserver-room-messages,tserver-room-commands,tserver-auto-start,tserver-unit-commands"
        processes.append(launch("b", b, [dict(id="game1", port=game1, content="base", pools=["default"]),
                                          dict(id="game2", port=game2, content="base", pools=["default"]),
                                          dict(id="lobby", port=lobby, content="base", role="ENTRY", mode="LOBBY")], [],
                                room_configs={"game2-0": f"plugins.disabled={disabled}\n"}))
        processes.append(launch("a", a, [dict(id="entry", port=entry, role="ENTRY", backend="PROTOCOL",
                                              content="base", routePool="default")], [peer]))
        def ready_rooms():
            rooms = rpc(b, "directory")["value"]
            if (len(rooms) == 3 and all(r["lifecycle"] == "READY" for r in rooms)
                    and all(r["phase"] == "LOBBY" for r in rooms if r["role"] == "GAME")):
                return rooms

        rooms = wait(ready_rooms)
        builtin = {"tserver-room-messages.jar", "tserver-room-commands.jar", "tserver-auto-start.jar", "tserver-unit-commands.jar",
                   "tserver-entry-flow.jar", "tserver-rwjs-identity.jar", "tserver-rwjs-listing.jar"}
        assert builtin <= {path.name for path in (RUN / "b/plugins").glob("*.jar")}
        assert not list((RUN / "b/plugins").glob("tserver-search-withdraw*.jar"))
        game1_room = next(r for r in rooms if r["spec"] == "game1-0")
        game2_room = next(r for r in rooms if r["spec"] == "game2-0")
        plugins = worker_plugins(b, game1_room)
        for plugin_id in disabled.split(","):
            assert plugins[plugin_id]["enabled"] and plugins[plugin_id]["active"], plugins[plugin_id]
        print("PASS: fresh data home provisions and loads official room plugins, without example plugins")
        clean_plugins = worker_plugins(b, game2_room)
        assert clean_plugins["tserver-fixed-teams"]["active"], clean_plugins["tserver-fixed-teams"]
        for plugin_id in disabled.split(","):
            plugin = clean_plugins.get(plugin_id)
            assert plugin is None or (not plugin["enabled"] and not plugin["active"]), plugin
        print("PASS: room-specific disabled plugins leave a clean, usable official lobby")
        status_request = urllib.request.Request(f"http://127.0.0.1:{WEB_PORTS['b']}/admin/api/v1/status",
                                                headers={"Authorization": "Bearer " + TOKEN})
        with urllib.request.urlopen(status_request, timeout=5) as response:
            status = json.load(response)
        assert len(status["rooms"]) == 3 and status["room"] is None
        print("PASS: application admin plugin reports all actual workers through existing authenticated API")
        lobby_room = next(r for r in status["rooms"] if r["role"] == "ENTRY")
        admin_body = {"expectedHost": status["host"], "target": {k: lobby_room[k] for k in ("cluster", "server", "instance")}, "drain": True}
        admin_base = f"http://127.0.0.1:{WEB_PORTS['b']}/admin/api/v1/"
        request = urllib.request.Request(admin_base + "room/close", json.dumps(admin_body).encode(),
                                         {"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json", "Idempotency-Key": str(uuid.uuid4())})
        with urllib.request.urlopen(request, timeout=5) as response:
            operation = json.load(response)["operationId"]
        def admin_completed():
            query = urllib.request.Request(admin_base + f"operations/{operation['applicationId']}/{operation['sequence']}",
                                           headers={"Authorization": "Bearer " + TOKEN})
            with urllib.request.urlopen(query, timeout=5) as response:
                return json.load(response)["state"] == "COMPLETED"
        wait(admin_completed, 15)
        print("PASS: scoped admin operation drains one worker and confirms its observed state")
        wait(lambda: source_has_game("a"))
        with socket.create_connection(("127.0.0.1", entry), timeout=5) as client:
            client.settimeout(15)
            client.sendall(frame(160, utf("com.corrodinggames.rts") + struct.pack(">i", 4)))
            assert receive(client)[0] == 161
            client.sendall(registration_frame())
            receive_managed_redirect(client, game1, game2, allow_questions=True)
            print("PASS: real entry TCP -> remote HTTP reservation -> redirect packet (token hidden)")
        target = {k: game1_room[k] for k in ("cluster", "server", "instance")}
        result = rpc(b, "drain", target=target)
        assert result["status"] == "VALUE", result
        wait(lambda: any(r["instance"] == target["instance"] and r["lifecycle"] == "DRAINING" for r in rpc(b, "directory")["value"]))
        assert rpc(b, "drain", target={**target, "instance": "old-instance"})["status"] == "STALE_ROOM"
        print("PASS: drain reaches actual worker; stale instance rejected; second room remains ready")
        sibling = game2_room
        victim = game1_room
        if os.name == "nt":
            subprocess.run(["taskkill", "/PID", str(victim["pid"]), "/F"], check=True, stdout=subprocess.DEVNULL)
        else:
            import signal
            os.kill(victim["pid"], signal.SIGKILL)
        restarted = wait(lambda: next((r for r in rpc(b, "directory")["value"] if r["spec"] == victim["spec"] and r["instance"] != victim["instance"]), None))
        current = rpc(b, "directory")["value"]
        assert any(r["instance"] == sibling["instance"] for r in current)
        assert any(r["role"] == "ENTRY" and r["mode"] == "LOBBY" for r in current)
        assert rpc(b, "drain", target=target)["status"] == "STALE_ROOM"
        print("PASS: real worker killed and replaced; sibling and application survive; official lobby entry ready")
        print("Artifacts:", RUN)
    finally:
        # Termination uses Java shutdown hooks on POSIX; Windows force-stop also reaps descendants explicitly.
        for process, log in reversed(processes):
            control = a if process == processes[-1][0] else b
            try:
                try:
                    rpc(control, "shutdown")
                except OSError:
                    pass  # listener can close before the operation query; process exit is the confirmation
                process.wait(timeout=30)
                assert process.returncode == 0
                log.close()
                continue
            except (OSError, subprocess.TimeoutExpired):
                pass
            if os.name == "nt":
                subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            else:
                process.terminate()
            try:
                process.wait(timeout=30)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
            log.close()


if __name__ == "__main__":
    main()
