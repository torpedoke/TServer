"""SDK-only integration test using isolated real official115 room workers.

Prerequisites: ./gradlew pluginSdk :server-launcher:installDist and a verified
TSERVER_TEST_ENGINE_DIR (or dist/dev/tserver/engine/official115). JDK 21 required.
Uses the current source API baseline for installDist, or verified release metadata
for a frozen candidate; the SDK must agree with that API level.
Builds the external plugin using only the distributed SDK and JDK, exercises
vanilla and explicit-Mod workers with empty, selective and default spawn policies.
Does not connect to production, does not prove client/effect ACK, and never
silently converts UNKNOWN or a failed step to success.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import time
import urllib.error
import urllib.request
import uuid
import zipfile

from release_common import MANIFEST_NAME, ReleaseError, parse_api_level, verify_package

ROOT = Path(__file__).resolve().parents[1]
PLUGIN_ID = "public-lobby-probe"


def reserve_candidate_port(used):
    # The listener will bind later; retrying a launch after a bind conflict is an
    # operator decision, not an excuse to replace another process or reuse it.
    while True:
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        if port not in used:
            used.add(port)
            return port


def rpc(port, token, target, operation):
    body = json.dumps({"version": 1, "requestId": uuid.uuid4().hex,
                       "op": operation, "target": target}).encode("utf-8")
    request = urllib.request.Request(
        f"http://127.0.0.1:{port}/v1/rooms", data=body,
        headers={"Authorization": "Bearer " + token,
                 "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=4) as response:
        return json.load(response)


def probe_api_level(install):
    # Never stamp the current source level onto an explicitly frozen older candidate.
    if install.resolve() == (ROOT / "server-launcher/build/install/tserver").resolve() and not (install / MANIFEST_NAME).exists():
        level = parse_api_level(ROOT)
    else:
        level = verify_package(install)["apiLevel"]
    current = level["current"]
    if type(current) is not int or current <= 0:
        raise ReleaseError("Probe API level must be a positive integer")
    return current


def build_probe(java_bin, sdk, install, run, api_level):
    source = ROOT / "scripts/probes/PublicLobbyProbe.java"
    classes = run / "probe-classes"
    classes.mkdir()
    command = [str(java_bin / ("javac.exe" if os.name == "nt" else "javac")),
               "-J-Dfile.encoding=UTF-8", "-J-Dstdout.encoding=UTF-8", "-J-Dstderr.encoding=UTF-8",
               "-encoding", "UTF-8", "-proc:none", "-classpath", str(sdk),
               "-d", str(classes), str(source)]
    subprocess.run(command, cwd=ROOT, check=True)
    descriptor = (
        f"id={PLUGIN_ID}\nname=SDK public capability probe\nversion=1\nauthor=TServer tests\n"
        f"api-version={api_level}\nmain=example.probe.PublicLobbyProbe\nlifecycle=room\n"
        "host-capabilities.required=core.room.automation,core.room.view,core.room.policies,core.events,core.gameplay\n"
        f"room.policy.providers.lobby_action_gates={PLUGIN_ID}:deny-nukes\n"
    )
    jar = run / "public-lobby-probe.jar"
    with zipfile.ZipFile(jar, "w", zipfile.ZIP_DEFLATED) as output:
        for path in sorted(classes.rglob("*.class")):
            output.write(path, path.relative_to(classes).as_posix())
        output.writestr("tserver-plugin.properties", descriptor.encode("utf-8"))
    with zipfile.ZipFile(jar) as packaged:
        assert not any(name.startswith(("tserver/", "com/corrodinggames/"))
                       for name in packaged.namelist()), "The test plugin must not embed host or engine classes"
    (run / "sdk-provenance.json").write_text(json.dumps({
        "jdk": str(java_bin.parent), "sdk": str(sdk), "apiLevel": api_level,
        "sdkSha256": hashlib.sha256(sdk.read_bytes()).hexdigest(),
        "sourceSha256": hashlib.sha256(source.read_bytes()).hexdigest(),
        "pluginSha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "compileClasspath": [str(sdk)],
        "installedJars": {p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                          for p in sorted((install / "lib").glob("*.jar"))},
    }, indent=2), encoding="utf-8")
    return jar


def exercise(capacity, spawn_policy, java_bin, engine, install, probe, run, api_level):
    home = run / f"capacity-{capacity}"
    (home / "config").mkdir(parents=True)
    plugin = home / "plugins" / PLUGIN_ID
    plugin.mkdir(parents=True)
    shutil.copy2(probe, home / "plugins/public-lobby-probe.jar")
    use_mod = spawn_policy != "empty"
    settings = ["room.auto_open=true", "mods.sync.enabled=true", "mods.sync.bind=127.0.0.1",
                "room.host_policy=none"]
    settings.extend(f"room.spec.writers.{domain}={PLUGIN_ID}"
                    for domain in ["teams", "settings", "members", "moderation"])
    settings.extend([
        f"room.spec.policies.lobby_action_gates={PLUGIN_ID}:deny-nukes",
        f"room.spec.grants.{PLUGIN_ID}.policy_domains=lobby_action_gates",
    ])
    if use_mod:
        shutil.copytree(ROOT / "test-mods/tserver-search-withdraw", home / "mods/tserver-search-withdraw")
        settings.append("mods.enabled=tserver-search-withdraw")
    if spawn_policy != "default":
        settings.append("gameplay.spawn_whitelist_enabled=true")
    if spawn_policy == "selective":
        settings.append("gameplay.spawn_units=swDeployHelper")
    (plugin / "probe.properties").write_text(f"api.level={api_level}\nspawn.policy={spawn_policy}\n", encoding="utf-8")
    (home / "config/server.properties").write_text("\n".join(settings) + "\n", encoding="utf-8")
    used = set()
    game, control, sync = (reserve_candidate_port(used) for _ in range(3))
    target = {"cluster": f"isolated-public-api{api_level}", "server": "local", "instance": f"capacity-{capacity}"}
    envelope = {**target, "spec": "smoke", "role": "GAME", "mode": "REDIRECT", "protocol": "official115",
                "content": "test-mod" if use_mod else "vanilla", "capacity": capacity,
                "controlPort": control, "pools": [], "endpoint": {"host": "127.0.0.1", "port": game}}
    env = os.environ.copy()
    token = uuid.uuid4().hex  # Never written to the evidence or source config.
    env.update(TSERVER_HOME=str(home), TSERVER_GAME_DIR=str(engine), TSERVER_ROOM_WORKER=json.dumps(envelope),
               TSERVER_WORKER_TOKEN=token, TSERVER_ROOM_PORT=str(game), TSERVER_ROOM_MOD_SYNC_PORT=str(sync),
               TSERVER_ROOM_PUBLIC_HOST="127.0.0.1", TSERVER_ROOM_SYNC_ID=f"api{api_level}-smoke-{capacity}")
    for key in ["TSERVER_ONCE", "TSERVER_DEPLOYMENT", "TSERVER_COORDINATOR"]:
        env.pop(key, None)
    held_connections = []
    with (home / "process.log").open("wb") as out:
        java = java_bin / ("java.exe" if os.name == "nt" else "java")
        process = subprocess.Popen(
            [str(java), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
             "-cp", str(install / "lib/*"), "tserver.launcher.MainKt"],
            cwd=ROOT, env=env, stdout=out, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
        try:
            deadline = time.monotonic() + 150
            lobby_ready = plugin / "lobby-ready"
            while time.monotonic() < deadline and process.poll() is None:
                if (plugin / "FAIL.txt").exists():
                    raise AssertionError((plugin / "FAIL.txt").read_text(encoding="utf-8"))
                if not lobby_ready.exists():
                    try:
                        initial = rpc(control, token, target, "snapshot").get("value") or {}
                    except urllib.error.HTTPError:
                        raise
                    except (urllib.error.URLError, ConnectionError, TimeoutError):
                        initial = {}
                    if (initial.get("ready") and initial.get("phase") == "LOBBY" and
                            initial.get("admission") == "OPEN" and initial.get("sampleRemainingNanos", 0) > 0):
                        assert initial["engineCapacity"] == initial["configuredCapacity"] == initial["limit"] == capacity
                        lobby_ready.touch()
                if (plugin / "PASS.txt").exists():
                    break
                time.sleep(0.2)
            assert (plugin / "PASS.txt").exists(), f"Probe incomplete; exit={process.poll()}; see {home / 'process.log'}"
            report = rpc(control, token, target, "snapshot").get("value", {})
            assert report["ready"] and report["phase"] == "IN_MATCH", report
            assert report["engineCapacity"] == report["configuredCapacity"] == report["limit"] == capacity, report
            with socket.create_connection(("127.0.0.1", game), timeout=3):
                pass  # Remote EOF retirement.
            # Also keep unregistered network workers blocked during local shutdown; this exercises
            # the patched SendWorker local-close tail, not just a completed EOF cleanup.
            for _ in range(3):
                held_connections.append(socket.create_connection(("127.0.0.1", game), timeout=3))
            with urllib.request.urlopen(f"http://127.0.0.1:{sync}/servers", timeout=4) as response:
                assert response.status == 200
            (home / "snapshot.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
            rpc(control, token, target, "stop")
            process.wait(timeout=30)
            assert process.returncode == 0, process.returncode
            print(f"PASS capacity={capacity} actual 2-AI READY + lobby plans + gate denial + history + tracked spawn; "
                  f"spawnPolicy={spawn_policy}", flush=True)
            return {"capacity": capacity, "apiLevel": api_level, "spawnPolicy": spawn_policy, "status": "PASS", "workerExit": 0}
        finally:
            if process.poll() is None:
                try:
                    rpc(control, token, target, "stop")
                    process.wait(timeout=15)
                except Exception:
                    process.terminate()
                    try:
                        process.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=5)
            for connection in held_connections:
                connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--engine-dir", type=Path,
                        default=Path(os.environ.get("TSERVER_TEST_ENGINE_DIR", ROOT / "dist/dev/tserver/engine/official115")))
    parser.add_argument("--install-dir", type=Path, default=ROOT / "server-launcher/build/install/tserver")
    parser.add_argument("--sdk", type=Path, default=ROOT / "dist/plugin-api/tserver-plugin-api-0.1.0.jar")
    parser.add_argument("--java-home", type=Path, default=Path(os.environ["JAVA_HOME"]) if os.getenv("JAVA_HOME") else None)
    parser.add_argument("--output-root", type=Path, default=ROOT / ".testlab/public-capabilities-20261103")
    args = parser.parse_args()
    if args.java_home is None:
        javac = shutil.which("javac")
        if not javac:
            parser.error("Set JAVA_HOME or --java-home to a JDK21 installation")
        java_bin = Path(javac).resolve().parent
    else:
        java_bin = args.java_home.resolve() / "bin"
    engine, install, sdk = args.engine_dir.resolve(), args.install_dir.resolve(), args.sdk.resolve()
    if not (engine / "game-lib.jar").is_file() or not (install / "lib").is_dir() or not sdk.is_file():
        parser.error("Build pluginSdk/installDist and provide an official115 engine directory first")
    run = args.output_root.resolve() / ("official-smoke-" + time.strftime("%Y%m%dT%H%M%S") + "-" + uuid.uuid4().hex[:6])
    run.mkdir(parents=True, exist_ok=False)
    print("EVIDENCE=" + str(run), flush=True)
    summary = []
    try:
        api_level = probe_api_level(install)
        probe = build_probe(java_bin, sdk, install, run, api_level)
        for capacity, policy in [(13, "empty"), (15, "default"), (16, "selective")]:
            summary.append(exercise(capacity, policy, java_bin, engine, install, probe, run, api_level))
    except Exception as error:
        summary.append({"status": "FAIL", "error": str(error)})
        raise
    finally:
        (run / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print("COMPLETE " + str(run), flush=True)


if __name__ == "__main__":
    main()
