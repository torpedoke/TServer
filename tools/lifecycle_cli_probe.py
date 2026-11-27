"""独立端口、独立数据目录验证真实 launcher/官方引擎生命周期；不操作 dev 进程。"""
import argparse
import json
import os
from pathlib import Path
import queue
import shutil
import socket
import subprocess
import tempfile
import threading
import time


def port_free(port):
    for kind in (socket.SOCK_STREAM, socket.SOCK_DGRAM):
        with socket.socket(socket.AF_INET, kind) as sock:
            if os.name == "nt":
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            try:
                sock.bind(("0.0.0.0", port))
            except OSError:
                return False
    return True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--installation", type=Path, required=True)
    parser.add_argument("--engine-dir", type=Path, required=True)
    parser.add_argument("--java", type=Path, required=True)
    parser.add_argument("--port", type=int, default=5127)
    args = parser.parse_args()
    assert 1 <= args.port <= 65535 and port_free(args.port), "实验端口已占用"
    repo = Path(__file__).resolve().parents[1]
    probes = repo / ".testlab" / "probes"
    probes.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix="lifecycle-", dir=probes))
    home = root / "server"
    (home / "config").mkdir(parents=True)
    (home / "plugins").mkdir()
    (home / "config" / "server.properties").write_text(
        f"server.port={args.port}\nroom.allow_controller_return=true\nplugins.disabled=\n", encoding="utf-8")
    for jar in (args.installation.resolve() / "plugins").glob("*.jar"):
        shutil.copy2(jar, home / "plugins" / jar.name)
    env = os.environ.copy()
    for name in ("TSERVER_ENGINE_WORKER", "TSERVER_ENGINE_SUPERVISED", "TSERVER_ENGINE_CONTROL_DIR", "TSERVER_ONCE", "TSERVER_LOG_FILE", "TSERVER_COMMAND_PREFIXES", "TSERVER_SAMPLE"):
        env.pop(name, None)
    env.update(TSERVER_HOME=str(home), TSERVER_GAME_DIR=str(args.engine_dir.resolve()),
               TSERVER_PUBLIC_INFO_QUERY="false")
    command = [str(args.java.resolve()), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
               "-Dstderr.encoding=UTF-8", "-cp", str(args.installation.resolve() / "lib" / "*"),
               "tserver.launcher.MainKt"]
    report = {"port": args.port, "rooms": [], "runs": [], "passed": False,
              "scope": "真实官方引擎与CLI；未连接游戏客户端，未验证局内关房显示"}

    def run(ordinal, cycles):
        events = queue.Queue()
        log_path = root / f"run-{ordinal}.log"
        proc = subprocess.Popen(command, cwd=repo, env=env, stdin=subprocess.PIPE,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, encoding="utf-8", errors="replace", bufsize=1)
        run_info = {"parent_pid": proc.pid, "log": str(log_path), "worker_pid": None,
                    "worker_pids": [], "bindings": [], "diagnostics": []}
        report["runs"].append(run_info)

        def read():
            with log_path.open("w", encoding="utf-8") as log:
                for line in proc.stdout:
                    log.write(line)
                    log.flush()
                    events.put(line.rstrip())

        reader = threading.Thread(target=read, daemon=True)
        reader.start()

        def wait_for(fragment, timeout=60, alternatives=()):
            deadline = time.monotonic() + timeout
            while time.monotonic() < deadline:
                try:
                    line = events.get(timeout=0.25)
                except queue.Empty:
                    if proc.poll() is not None:
                        raise AssertionError(f"进程提前退出 {proc.returncode}；等待 {fragment}；日志 {log_path}")
                    continue
                if "[宿主] 进程=" in line:
                    run_info["worker_pid"] = int(line.split("[宿主] 进程=", 1)[1])
                    run_info["worker_pids"].append(run_info["worker_pid"])
                if "官方监听端口：" in line:
                    assert f"TCP={args.port} UDP={args.port}" in line, "TCP/UDP 实际端口与配置不一致"
                    run_info["bindings"].append(line)
                if fragment in line or any(other in line for other in alternatives):
                    return line
            raise AssertionError(f"等待超时：{fragment}；日志 {log_path}")

        def send(text):
            assert proc.poll() is None
            proc.stdin.write(text + "\n")
            proc.stdin.flush()

        def host_command(text, expected):
            stale = ("房间或对局已改变，命令未执行", "房间或对局已改变，请重新输入命令")
            for _ in range(4):
                send(text)
                line = wait_for(expected, alternatives=stale)
                if expected in line:
                    return line
                # The previous command can acknowledge before the new scope is published.
                time.sleep(0.1)
            raise AssertionError(f"宿主作用域未稳定：{text}；日志 {log_path}")

        opened_message = "[房间] 新房已开放；会话="

        def opened(line=None):
            line = line or wait_for(opened_message)
            identity = line.split("会话=", 1)[1]
            assert identity not in report["rooms"], "新房复用了旧会话身份"
            report["rooms"].append(identity)
            assert not port_free(args.port), "开房后没有实际绑定指定端口"
            with socket.create_connection(("127.0.0.1", args.port), timeout=3):
                pass  # 仅验证 TCP 可连接；不冒充游戏协议验收。
            return identity

        try:
            opened()
            wait_for("控制台：")
            send("status")
            wait_for("[命令] 阶段：战役室")
            if cycles:
                for text, expected in (
                    ("map", "缺少子命令"),
                    ("map ?", "未知子命令"),
                    ("map set custom", "缺少参数"),
                    ("map list custom abc", "无效"),
                    ("map list custom 1 extra", "参数过多"),
                    ('map set custom "unfinished', "引号未闭合"),
                    ("status extra", "参数过多"),
                ):
                    send(text)
                    wait_for(expected)
                    wait_for("↑")
                    run_info["diagnostics"].append(text)
                # 2026-10-25 契约：控制台裸 room 归一化为 room help，显示房间命令帮助与宿主状态。
                send("room")
                wait_for("[命令] 房间命令帮助")
                wait_for("宿主状态：房间运行中")
                run_info["diagnostics"].append("room")
                for text in ("room help", "/room help close"):
                    send(text)
                    wait_for("[命令] 房间命令帮助")
                    wait_for("宿主状态：房间运行中")
                    run_info["diagnostics"].append(text)
            for _ in range(cycles):
                host_command("room close", "[命令] 关闭当前房间：已完成")
                assert port_free(args.port), "关房后 TCP 或 UDP 端口未释放"
                assert proc.poll() is None, "关房错误地退出了宿主"
                host_command("host status", "[命令] 宿主状态：无房间")
                host_command("room close", "[命令] 当前没有房间，无需重复关闭")
                opened(host_command("room open", opened_message))
                wait_for("[命令] 创建新房：已完成")
            if cycles:
                previous_worker = run_info["worker_pid"]
                opened(host_command("room restart", opened_message))
                wait_for("[命令] 重建房间：已完成")
                assert run_info["worker_pid"] == previous_worker, "重建房间意外更换了 worker JVM"
                host_command("server restart", "[命令] 已提交服务端重启请求")
                wait_for(f"oldPid={previous_worker} exit=")
                opened()
                wait_for("控制台：")
                assert proc.poll() is None, "重启服错误地退出了 launcher"
                assert run_info["worker_pid"] != previous_worker, "重启服没有更换 worker JVM"
                send("status")
                wait_for("[命令] 阶段：战役室")
            send("server shutdown" if cycles else "shutdown")
            wait_for("[命令] 关闭服务端：已完成")
            assert proc.wait(timeout=20) == 0, "正常关服退出码非零"
            reader.join(timeout=2)
            assert port_free(args.port), "关服后端口仍被占用"
            assert len(run_info["bindings"]) == cycles + (3 if cycles else 1)
            run_info["exit_code"] = proc.returncode
        finally:
            if proc.poll() is None:
                try:
                    send("shutdown")
                    proc.wait(timeout=20)
                except (OSError, subprocess.TimeoutExpired):
                    # 仅处理此脚本创建的进程树，绝不按名称结束其他 Java 或 dev 实例。
                    if os.name == "nt":
                        subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"], capture_output=True)
                    else:
                        proc.kill()
                    proc.wait(timeout=10)
            reader.join(timeout=2)

    try:
        run(1, 3)
        run(2, 0)  # 关服后在同一端口、同一持久数据目录重启整个 launcher。
        report["passed"] = True
    finally:
        (root / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print(json.dumps(report, ensure_ascii=False, indent=2), flush=True)
        print(f"报告目录：{root}", flush=True)


if __name__ == "__main__":
    main()
