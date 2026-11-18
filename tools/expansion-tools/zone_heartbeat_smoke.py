"""Test the unchanged Maker node plugin on a private official115 installation and a loopback platform."""
import argparse
import json
import os
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import secrets
import shutil
import socket
import socketserver
import struct
import subprocess
import tempfile
import threading
import time

import game_expansion as expansion
import socket_smoke as wire


PLUGIN_SHA = "034244bcbbbb4ebdb6667469b1999928283e2a86035516d7606b376ea1c7b7ff"
APP = "11111111-1111-1111-1111-111111111111"
ZONE = "loopback-zone"


class Platform:
    def __init__(self):
        self.secret = secrets.token_hex(32)
        self.private_values = [self.secret]
        self.heartbeats = []

    def request(self, method, path, body):
        if method == "POST" and path == f"/api/v1/games/{APP}/servers/{ZONE}/heartbeat":
            self.heartbeats.append(body)
            return dict(ok=True, game_app_id=APP, server_id=ZONE,
                        expires_at=int(time.time()) + 30, heartbeat_interval_seconds=1)
        if method == "PUT" and path.startswith("/api/v1/identity/rooms/") and path.endswith("/members"):
            return {}
        return None

    @contextmanager
    def serve(self):
        platform = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def handle_request(self):
                if (self.headers.get("X-Identity-Server") != ZONE
                        or self.headers.get("X-Identity-Secret") != platform.secret
                        or self.headers.get("X-Game-App-Id") != APP):
                    self.send_error(403)
                    return
                count = int(self.headers.get("Content-Length", "0"))
                if not 0 <= count <= 65536:
                    self.send_error(413)
                    return
                body = json.loads(self.rfile.read(count)) if count else None
                result = platform.request(self.command, self.path, body)
                if result is None:
                    self.send_error(400)
                    return
                data = json.dumps({"code": "ok", "data": result}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            do_POST = do_PUT = do_DELETE = handle_request

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                yield f"http://127.0.0.1:{server.server_port}"
            finally:
                server.shutdown()
                worker.join()


def prepare_expansion(home):
    theme = home / "theme"
    theme.mkdir()
    (theme / "theme.toml").write_text(
        '[theme]\nid="zone-probe"\nname="Probe"\nversion="1.0.0"\n'
        '[personalization]\nplatformPackId="22222222-2222-2222-2222-222222222222"\n'
        '[personalization.slots."room.player.frame".variants.gold]\nborderColor="#FFD700"\n', "utf-8")
    archive = home / "fixture.zip"
    expansion.build(argparse.Namespace(game_app_id=APP, name="Zone probe", version="1.0.0",
                                       mod=[], theme=str(theme), output=str(archive)))
    pointer = home / "spec.txt"
    expansion.prepare(argparse.Namespace(archive=str(archive), home=str(home),
                                         platform_url=None, spec_pointer=str(pointer)))
    return pointer.read_text("utf-8").strip(), expansion.sha(archive)


def arguments(description):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("--installation", type=Path, required=True, help="Built TServer distribution with lib/")
    parser.add_argument("--engine", type=Path, required=True, help="Official 1.15 runtime with game-lib.jar")
    parser.add_argument("--java", type=Path, required=True, help="JDK 21 java executable")
    parser.add_argument("--identity-jar", type=Path, required=True, help="Original Maker rwjs-uas-identity.jar")
    return parser.parse_args()


class FaultedManifest(socketserver.TCPServer):
    """Answer the plugin's loopback probe, preserving the real digest behind a non-ready status."""
    def __init__(self):
        super().__init__(("127.0.0.1", 0), self.Handler)
        self.game_port = None
        self.mode = "preparing"
        self.served = []

    class Handler(socketserver.StreamRequestHandler):
        def handle(self):
            self.connection.settimeout(2)
            expected = b"TXJSMD4\n" + struct.pack(">ii", 0, 1)
            if self.rfile.read(len(expected)) != expected:
                return
            mode = self.server.mode
            kind, data = 4, wire.string("BUSY")
            if mode != "error":
                try:
                    kind, data = wire.direct(self.server.game_port, 1)
                except OSError:
                    pass
                if kind == 2:
                    r = wire.Reader(data)
                    r.i()
                    r.s()
                    prefix = r.offset
                    scope, status = r.s(), r.s()
                    if mode == "preparing":
                        status = "preparing"
                    elif mode == "old-scope":
                        scope += "-old"
                    data = data[:prefix] + wire.string(scope) + wire.string(status) + data[r.offset:]
            self.wfile.write(struct.pack(">ii", len(data), kind) + data)
            self.server.served.append(mode)


@contextmanager
def running_zone(args, platform, *, with_expansion, probe=None):
    if expansion.sha(args.identity_jar) != PLUGIN_SHA:
        raise ValueError("Unexpected Maker identity plugin SHA-256")
    install, engine, java = (path.resolve() for path in (args.installation, args.engine, args.java))
    if not (engine / "game-lib.jar").is_file() or not any((install / "lib").glob("server-launcher-*.jar")):
        raise ValueError("Missing official engine or built distribution")
    with tempfile.TemporaryDirectory(prefix="tserver-maker-zone-") as directory, platform.serve() as url:
        root = Path(directory)
        home = root / "home"
        plugin_data = home / "plugins/rwjs-uas-identity"
        plugin_data.mkdir(parents=True)
        shutil.copyfile(args.identity_jar, plugin_data.with_suffix(".jar"))
        runtime = root / "runtime"
        shutil.copytree(engine / "assets", runtime / "assets", ignore=shutil.ignore_patterns("builtin_mods_enabled"))
        (runtime / "assets/builtin_mods_enabled").mkdir()
        with socket.socket() as available:
            available.bind(("127.0.0.1", 0))
            port = available.getsockname()[1]
        config = home / "config"
        config.mkdir()
        (config / "server.properties").write_text(
            f"server.port={port}\nroom.auto_open=true\nmods.sync.enabled=true\n"
            "mods.sync.http.enabled=false\nplugins.required=rwjs-uas-identity\n", "utf-8")
        (config / "web.properties").write_text("web.enabled=false\n", "utf-8")
        node = f"openPlatformUrl={url}\nserverId={ZONE}\nserverSecret={platform.secret}\ngameAppId={APP}\n"
        if with_expansion:
            direct_port = port
            if probe is not None:
                probe.game_port = port
                direct_port = probe.server_address[1]
            node += f"directGamePort={direct_port}\n"
        (plugin_data / "uas-identity.properties").write_text(node, "utf-8")
        env = {k: v for k, v in os.environ.items() if not k.upper().startswith("TSERVER_")}
        env.update(TSERVER_HOME=str(home), TSERVER_GAME_DIR=str(engine), TSERVER_ENGINE_WORKER="1")
        digest = None
        if with_expansion:
            env["TSERVER_PREPARED_CONTENT"], digest = prepare_expansion(home)
        cmd = [str(java), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
               "-cp", str(install / "lib/*"), "tserver.launcher.MainKt"]
        with (root / "process.log").open("wb") as log:
            proc = subprocess.Popen(cmd, env=env, cwd=runtime, stdin=subprocess.PIPE, stdout=log,
                                    stderr=subprocess.STDOUT, creationflags=wire.FLAGS)
            try:
                def manifest():
                    if proc.poll() is not None:
                        raise RuntimeError(f"Isolated TServer exited with code {proc.returncode}")
                    return wire.manifest(port)

                facts = wire.wait(manifest, lambda m: m["status"] == "ready" and m["phase"] == "lobby")
                if facts.get("sha256") != digest or facts["revision"] != (digest or ""):
                    raise AssertionError("Running Direct v4 manifest differs from the fixture content")
                yield port, facts
            finally:
                if proc.poll() is None:
                    try:
                        proc.stdin.write(b"shutdown\n")
                        proc.stdin.flush()
                        proc.wait(timeout=15)
                    except (OSError, subprocess.TimeoutExpired):
                        proc.kill()
                        proc.wait(timeout=10)
                proc.stdin.close()
                logs = [root / "process.log", *home.rglob("*.log"), *runtime.rglob("*.log")]
                for path in logs:
                    data = path.read_bytes()
                    if any(value.encode() in data for value in platform.private_values):
                        raise AssertionError(f"Private fixture value found in {path.name}")


def main():
    args = arguments(__doc__)
    for expanded in (False, True):
        platform = Platform()
        with running_zone(args, platform, with_expansion=expanded) as (_, facts):
            expected = {"available": True, "current_players": 0}
            if expanded:
                expected["loaded_expansion_sha256"] = facts["sha256"]
            wire.wait(lambda: len([h for h in platform.heartbeats if h == expected]) >= 2, timeout=25)
            if any("loaded_expansion_sha256" in h and h["loaded_expansion_sha256"] != facts.get("sha256")
                   for h in platform.heartbeats):
                raise AssertionError("Node reported an unobserved content digest")
            print("PASS", "expansion SHA-256" if expanded else "ordinary zone", "in repeated authenticated heartbeats")
    platform = Platform()
    with FaultedManifest() as probe:
        worker = threading.Thread(target=probe.serve_forever, daemon=True)
        worker.start()
        try:
            with running_zone(args, platform, with_expansion=True, probe=probe) as (_, facts):
                for mode in ("preparing", "ready", "old-scope", "error", "ready"):
                    probe.mode = mode
                    start = len(probe.served)
                    wire.wait(lambda: mode in probe.served[start:], timeout=15)
                    first = len(platform.heartbeats)
                    wire.wait(lambda: len(platform.heartbeats) >= first + 2, timeout=15)
                    expected = {"available": True, "current_players": 0}
                    if mode == "ready":
                        expected["loaded_expansion_sha256"] = facts["sha256"]
                    if any(h != expected for h in platform.heartbeats[first:]):
                        raise AssertionError(f"Unexpected expansion heartbeat for Direct {mode}")
            print("PASS non-ready, stale scope and Direct error omit the digest; matching ready restores it")
        finally:
            probe.shutdown()
            worker.join()


if __name__ == "__main__":
    main()
