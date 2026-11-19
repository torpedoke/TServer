"""Real coordinator + two Servers: durable reconciliation and authority restart smoke test.
Requires :server-launcher:installDist and TSERVER_GAME_DIR. Uses no public discovery service.
"""
import json
import os
import socket
import struct
import subprocess
import time
import uuid
import importlib.util
from pathlib import Path

spec = importlib.util.spec_from_file_location("deployment_smoke", Path(__file__).with_name("test-room-deployment.py"))
d = importlib.util.module_from_spec(spec)
spec.loader.exec_module(d)


def main():
    assert os.getenv("TSERVER_GAME_DIR"), "Set TSERVER_GAME_DIR"
    a, b, c, entry, game = [d.port() for _ in range(5)]
    credentials = {"MEMBER_A": uuid.uuid4().hex + uuid.uuid4().hex, "MEMBER_B": uuid.uuid4().hex + uuid.uuid4().hex}
    children = []
    coor_home = d.RUN / "coordinator"
    coor_home.mkdir(parents=True)
    configuration = dict(id="test-coordinator", cluster="test", port=c, adminTokenEnv="TSERVER_SMOKE_TOKEN", members=[
        dict(server="a", url=f"http://127.0.0.1:{a}", tokenEnv="MEMBER_A"),
        dict(server="b", url=f"http://127.0.0.1:{b}", tokenEnv="MEMBER_B")])
    config_path = coor_home / "coordinator.json"
    config_path.write_text(json.dumps(configuration), encoding="utf-8")
    classpath = os.pathsep.join(str(p) for p in (d.ROOT / "server-launcher/build/install/tserver/lib").glob("*.jar"))

    def coordinator():
        environment = os.environ.copy()
        environment.pop("TSERVER_DEPLOYMENT", None)
        environment.update(credentials, TSERVER_HOME=str(coor_home), TSERVER_COORDINATOR=str(config_path), TSERVER_SMOKE_TOKEN=d.TOKEN)
        log = open(coor_home / "application.log", "ab")
        child = subprocess.Popen(["java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                                  "-cp", classpath, "tserver.launcher.MainKt"], env=environment, cwd=d.ROOT,
                                 stdout=log, stderr=subprocess.STDOUT)
        children.append((c, child, log))
        d.wait(lambda: d.rpc(c, "health")["status"] == "VALUE", 20)
        return child

    def launch_a():
        process, log = d.launch("a", a, [dict(id="entry", port=entry, role="ENTRY", backend="PROTOCOL", content="base", routePool="default")], [],
                                dict(id="test-coordinator", url=f"http://127.0.0.1:{c}", tokenEnv="MEMBER_A"), credentials)
        children.append((a, process, log))
        return process

    def stop(control, process):
        if process.poll() is not None:
            return
        try:
            d.rpc(control, "shutdown")
        except OSError:
            pass
        process.wait(timeout=30)
        assert process.returncode == 0

    try:
        coor = coordinator()
        process, log = d.launch("b", b, [dict(id="game", port=game, content="base", pools=["default"])], [],
                                dict(id="test-coordinator", url=f"http://127.0.0.1:{c}", tokenEnv="MEMBER_B"), credentials)
        children.append((b, process, log))
        source = launch_a()
        d.wait(lambda: len(d.rpc(c, "directory")["value"]) == 2)
        game_before = d.rpc(b, "directory")["value"][0]
        with socket.create_connection(("127.0.0.1", entry), timeout=5) as client:
            client.settimeout(25)
            client.sendall(d.frame(160, d.utf("com.corrodinggames.rts") + struct.pack(">i", 4)))
            assert d.receive(client)[0] == 161
            client.sendall(d.registration_frame())
            d.receive_managed_redirect(client, game, allow_questions=True)
        transfer = d.wait(lambda: next((t for t in d.rpc(a, "transfers")["value"] if t["state"] == "AWAITING_ADMISSION"), None), 10)
        transfer_id = transfer["transfer"]
        old_generation = d.rpc(a, "cluster")["value"]["generation"]
        print("PASS: coordinator-authorized reservation -> actual entry redirect; source intent committed")
        stop(a, source)
        source = launch_a()
        d.wait(lambda: d.rpc(a, "cluster")["value"].get("problem") is None, 20)
        recovered = d.wait(lambda: d.rpc(a, "transfer-status", transfer=transfer_id).get("value"), 10)
        assert recovered["state"] == "UNKNOWN", recovered
        assert d.rpc(a, "cluster")["value"]["generation"] > old_generation
        assert len(d.rpc(a, "transfers")["value"]) == 1
        print("PASS: source application restarted; same transfer restored; no second redirect or reservation")
        # The TCP fixture deliberately does not register at the game target. Cancel its unclaimed reservation.
        assert d.rpc(b, "cancel", target=transfer["target"], transfer=transfer_id)["status"] == "VALUE"
        d.wait(lambda: d.rpc(a, "transfer-status", transfer=transfer_id).get("value", {}).get("state") == "REJECTED", 15)
        print("PASS: recovered transfer reconciles target cancellation using its original ID")
        old_epoch = d.rpc(c, "health")["value"]["epoch"]
        stop(c, coor)
        coor = coordinator()
        d.wait(lambda: len(d.rpc(c, "directory")["value"]) == 2, 20)
        assert d.rpc(c, "health")["value"]["epoch"] != old_epoch
        game_after = d.rpc(b, "directory")["value"][0]
        assert (game_before["pid"], game_before["instance"]) == (game_after["pid"], game_after["instance"])
        assert d.rpc(a, "transfer-status", transfer=transfer_id)["value"]["state"] == "REJECTED"
        print("PASS: coordinator restarted with persisted fences; members re-enrolled; game worker unaffected")
        stop(a, source)
        source = launch_a()
        d.wait(lambda: d.rpc(a, "transfer-status", transfer=transfer_id).get("value", {}).get("state") == "REJECTED", 20)
        print("PASS: terminal reconciliation result survives another source restart")
        print("Artifacts:", d.RUN)
    finally:
        errors = []
        for control, process, log in reversed(children):
            try:
                stop(control, process)
            except Exception as error:
                errors.append(type(error).__name__)
                if os.name == "nt":
                    subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                else:
                    process.kill()
                process.wait(timeout=10)
            finally:
                log.close()
        if errors:
            raise AssertionError("Cleanup failed: " + ",".join(errors))


if __name__ == "__main__":
    main()
