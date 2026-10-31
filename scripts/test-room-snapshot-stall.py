"""Windows integration test: freeze only a test worker's room-loop thread.

Requires :server-launcher:installDist, a JDK with jcmd, and TSERVER_GAME_DIR.
The worker is resumed in finally; only processes launched by this script are stopped.
"""
import ctypes
from ctypes import wintypes
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid
import urllib.error
import urllib.request

spec = importlib.util.spec_from_file_location("deployment_smoke", Path(__file__).with_name("test-room-deployment.py"))
d = importlib.util.module_from_spec(spec)
spec.loader.exec_module(d)


def status(name):
    request = urllib.request.Request(f"http://127.0.0.1:{d.WEB_PORTS[name]}/admin/api/v1/status",
                                     headers={"Authorization": "Bearer " + d.TOKEN})
    with urllib.request.urlopen(request, timeout=5) as response:
        return json.load(response)


def worker_control_port(pid):
    text = subprocess.check_output(["netstat", "-ano", "-p", "tcp"], text=True, encoding="utf-8", errors="replace")
    for line in text.splitlines():
        fields = line.split()
        if len(fields) >= 5 and fields[-1] == str(pid) and fields[-2] == "LISTENING":
            try:
                port = int(fields[1].rsplit(":", 1)[1])
            except ValueError:
                continue
            if control_responds(port):
                return port
    return None


def control_responds(port):
    try:
        urllib.request.urlopen(f"http://127.0.0.1:{port}/v1/rooms", timeout=2)
    except urllib.error.HTTPError as error:
        return error.code == 401
    except OSError:
        return False
    return False


def main():
    if os.name != "nt":
        raise SystemExit("This test currently requires Windows thread suspension")
    assert os.getenv("TSERVER_GAME_DIR"), "Set TSERVER_GAME_DIR"
    a, b, entry, game = [d.port() for _ in range(4)]
    mode = "coordinator" if "--coordinator" in sys.argv else "peer"
    peer = dict(cluster="test", server="b", url=f"http://127.0.0.1:{b}", tokenEnv="TSERVER_SMOKE_TOKEN")
    processes = []
    handle = None
    suspended = False
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.OpenThread.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    kernel.OpenThread.restype = wintypes.HANDLE
    kernel.SuspendThread.argtypes = [wintypes.HANDLE]
    kernel.SuspendThread.restype = wintypes.DWORD
    kernel.ResumeThread.argtypes = [wintypes.HANDLE]
    kernel.ResumeThread.restype = wintypes.DWORD
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    try:
        coordinator_a = coordinator_b = None
        credentials = {}
        if mode == "coordinator":
            c = d.port()
            credentials = {"MEMBER_A": uuid.uuid4().hex + uuid.uuid4().hex,
                           "MEMBER_B": uuid.uuid4().hex + uuid.uuid4().hex}
            home = d.RUN / "coordinator"
            home.mkdir(parents=True)
            config = dict(id="test-coordinator", cluster="test", port=c, adminTokenEnv="TSERVER_SMOKE_TOKEN", members=[
                dict(server="a", url=f"http://127.0.0.1:{a}", tokenEnv="MEMBER_A"),
                dict(server="b", url=f"http://127.0.0.1:{b}", tokenEnv="MEMBER_B")])
            config_path = home / "coordinator.json"
            config_path.write_text(json.dumps(config), encoding="utf-8")
            classpath = os.pathsep.join(str(p) for p in (d.ROOT / "server-launcher/build/install/tserver/lib").glob("*.jar"))
            env = os.environ.copy()
            env.pop("TSERVER_DEPLOYMENT", None)
            env.update(credentials, TSERVER_HOME=str(home), TSERVER_COORDINATOR=str(config_path), TSERVER_SMOKE_TOKEN=d.TOKEN)
            log = open(home / "application.log", "ab")
            process = subprocess.Popen(["java", "-Dfile.encoding=UTF-8", "-cp", classpath, "tserver.launcher.MainKt"],
                                       env=env, cwd=d.ROOT, stdout=log, stderr=subprocess.STDOUT)
            processes.append((c, process, log))
            d.wait(lambda: d.rpc(c, "health")["status"] == "VALUE", 20)
            coordinator_a = dict(id="test-coordinator", url=f"http://127.0.0.1:{c}", tokenEnv="MEMBER_A")
            coordinator_b = dict(id="test-coordinator", url=f"http://127.0.0.1:{c}", tokenEnv="MEMBER_B")
        processes.append((b, *d.launch("b", b, [dict(id="game", port=game, content="base", pools=["default"])], [], coordinator_b, credentials)))
        processes.append((a, *d.launch("a", a, [dict(id="entry", port=entry, role="ENTRY", backend="PROTOCOL",
                                                       content="base", routePool="default")], [peer] if mode == "peer" else [], coordinator_a, credentials)))
        room = d.wait(lambda: next((r for r in d.rpc(b, "directory")["value"] if r["spec"] == "game-0"), None))
        d.wait(lambda: any(r["instance"] == room["instance"] for r in status("a")["rooms"]))
        port = d.wait(lambda: worker_control_port(room["pid"]))
        assert control_responds(port)
        dump = subprocess.check_output(["jcmd", str(room["pid"]), "Thread.print"], text=True, errors="replace")
        (d.RUN / "worker-thread-dump.txt").write_text(dump, encoding="utf-8")
        match = re.search(r'^"main".*?\bnid=(0x[0-9a-fA-F]+|[0-9]+)', dump, re.MULTILINE)
        assert match, "worker main thread not found in jcmd output"
        tid = int(match.group(1), 0)
        handle = kernel.OpenThread(0x0002, False, tid)
        if not handle:
            raise ctypes.WinError(ctypes.get_last_error())
        if kernel.SuspendThread(handle) == 0xFFFFFFFF:
            raise ctypes.WinError(ctypes.get_last_error())
        suspended = True
        d.wait(lambda: not any(r["instance"] == room["instance"] for r in d.rpc(b, "directory")["value"]), 20)
        assert control_responds(port), "worker HTTP did not stay responsive"
        state = d.wait(lambda: next((s for s in status("b")["roomStates"] if s["instance"] == room["instance"] and s["quality"] == "STALE"), None), 10)
        assert state["process"] == "ALIVE"
        rejected = d.rpc(b, "reserve", target={k: room[k] for k in ("cluster", "server", "instance")},
                         source={"cluster": "test", "server": "a", "instance": "test-source", "connection": "test-connection"},
                         transfer="stalled-reservation", protocol="official115", content="base", budgetMs=10000)
        assert rejected["status"] == "NOT_READY", rejected
        d.wait(lambda: not any(r["instance"] == room["instance"] for r in status("a")["rooms"]), 15)
        d.wait(lambda: any(s["instance"] == room["instance"] and s["process"] == "UNKNOWN"
                           for s in status("a")["roomStates"]), 15)
        if kernel.ResumeThread(handle) == 0xFFFFFFFF:
            raise ctypes.WinError(ctypes.get_last_error())
        suspended = False
        d.wait(lambda: any(r["instance"] == room["instance"] for r in d.rpc(b, "directory")["value"]), 20)
        d.wait(lambda: any(r["instance"] == room["instance"] for r in status("a")["rooms"]), 20)
        print(f"PASS: {mode} room loop stalled while worker HTTP stayed responsive; local and remote candidates expired and recovered")
        print("Artifacts:", d.RUN)
    finally:
        if suspended:
            kernel.ResumeThread(handle)
        if handle:
            kernel.CloseHandle(handle)
        for control, process, log in reversed(processes):
            try:
                try:
                    d.rpc(control, "shutdown")
                except OSError:
                    pass
                process.wait(timeout=30)
            except (OSError, subprocess.TimeoutExpired):
                subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                process.wait(timeout=30)
            finally:
                log.close()


if __name__ == "__main__":
    main()
