#!/usr/bin/env python3
"""PC 1.15 本地协议探针；仅显式执行时启动独立 installation，不是图形 UI 验收。

默认端口 5138，永远拒绝 5123。运行产物保留于 .testlab/kick-probe/。
仅依赖 Python 标准库。没有安装包构建、现有服务探测或按进程名清理。
握手依据 RWX NetworkEngine 的 160/161、110、108/109；聊天接收为 141。
不模拟官方客户端收到 150 后的主动退出，以便观察服务器后续 111/EOF。
"""

import argparse
import base64
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import uuid


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def utf(value):
    """Java DataOutputStream.writeUTF 的 modified UTF-8（包括 NUL/代理对）。"""
    result = bytearray()
    units = value.encode("utf-16-be", errors="surrogatepass")
    for (unit,) in struct.iter_unpack(">H", units):
        if 0 < unit < 128:
            result.append(unit)
        elif unit < 2048:
            result.extend((0xC0 | (unit >> 6), 0x80 | (unit & 63)))
        else:
            result.extend((0xE0 | (unit >> 12), 0x80 | ((unit >> 6) & 63), 0x80 | (unit & 63)))
    require(len(result) <= 65535, "writeUTF 内容过长")
    return struct.pack(">H", len(result)) + result


class Fields:
    def __init__(self, data):
        self.data, self.pos = data, 0

    def take(self, size):
        value = self.data[self.pos:self.pos + size]
        require(len(value) == size, "报文字段截断")
        self.pos += size
        return value

    def integer(self):
        return struct.unpack(">i", self.take(4))[0]

    def text(self):
        size = struct.unpack(">H", self.take(2))[0]
        # surrogatepass 将 Java 按 UTF-16 单元编码的代理对还原。
        raw = self.take(size).replace(b"\xc0\x80", b"\x00")
        text = raw.decode("utf-8", errors="surrogatepass")
        return text.encode("utf-16-be", errors="surrogatepass").decode("utf-16-be")


def i32(number):
    return (number + 2**31) % 2**32 - 2**31


def challenge(seed):
    # NetworkEngine.g(int)：Java 的 int 溢出与 Double.toString 科学计数格式。
    credits = (4000, 0, 1000, 2000, 5000, 10000, 50000, 100000, 200000)
    parts = [f"c:{seed}m:{i32(seed * 87 + 24)}"]
    for index, value in enumerate(credits):
        n = value * (index + 11)
        n = n + seed if index in (1, 3, 5) else n * seed
        parts.append(f"{index}:{i32(n)}")
    digits = str(44000 * seed)
    double_text = (digits[0] + "." + (digits[1:].rstrip("0") or "0") + "E" + str(len(digits) - 1)
                   if len(digits) >= 8 else digits + ".0")
    return "".join(parts) + f"t1:{double_text}d:{i32(5 * seed)}"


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


class Peer:
    def __init__(self, port, name, evidence):
        self.name = name
        self.events = evidence
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=5)
        self.sock.settimeout(0.5)
        self.lock = threading.Lock()
        self.stopping = False
        self.thread = threading.Thread(target=self.read, daemon=True)
        self.thread.start()

    def record(self, **event):
        self.events.append(dict(at=time.monotonic(), **event))

    def send(self, kind, payload):
        with self.lock:
            self.sock.sendall(struct.pack(">ii", len(payload), kind) + payload)
        self.record(direction="send", type=kind, length=len(payload))

    def read_exact(self, size):
        result = bytearray()
        while len(result) < size:
            try:
                chunk = self.sock.recv(size - len(result))
            except socket.timeout:
                if self.stopping:
                    raise EOFError("local cleanup")
                continue
            if not chunk:
                raise EOFError(f"remote EOF; partial={len(result)}/{size}")
            result.extend(chunk)
        return bytes(result)

    def read(self):
        try:
            while not self.stopping:
                size, kind = struct.unpack(">ii", self.read_exact(8))
                require(0 <= size <= 4 * 1024 * 1024, f"非法帧长度 {size}")
                data = self.read_exact(size)
                event = dict(direction="receive", type=kind, length=size)
                if kind in (150, 111, 141):
                    event["text"] = Fields(data).text()
                if kind in (150, 111, 161):
                    event["payload_base64"] = base64.b64encode(data).decode("ascii")
                self.record(**event)
                if kind == 108:
                    require(len(data) >= 9, "心跳 108 截断")
                    self.send(109, data[:8] + b"\x01\x3c")
                require(kind != 151, "该引擎要求额外 151 challenge；此最小工具不支持")
        except Exception as error:
            self.record(terminal="local_cleanup" if self.stopping else type(error).__name__, detail=str(error))

    def wait(self, predicate, timeout=10, start=0):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            for event in self.events[start:]:
                if predicate(event):
                    return event
            terminal = [e for e in self.events if "terminal" in e]
            require(not terminal, f"{self.name} 等待报文时断开：{terminal}")
            time.sleep(0.05)
        raise RuntimeError(f"{self.name} 等待报文超时；检查 report.json 的实际事件")

    def register(self, checksum, identity):
        self.send(160, utf("com.corrodinggames.rts") + struct.pack(">iii", 4, 176, 2)
                  + b"\x00" + utf(self.name) + utf("en") + utf(""))
        event = self.wait(lambda e: e.get("type") == 161 and e.get("direction") == "receive")
        fields = Fields(base64.b64decode(event["payload_base64"]))
        fields.text()
        version, game_version, build = fields.integer(), fields.integer(), fields.integer()
        fields.text()
        server_id = fields.text()
        require(version >= 2 and game_version == 176, f"仅支持 PC 1.15/176；实际 {game_version}")
        seed, extra = fields.integer(), fields.integer()
        fields.integer()
        # 无密码；同一身份字符串用于 B 重连，不发送伪造 team/slot。
        payload = (utf("com.corrodinggames.rts") + struct.pack(">iii", 5, game_version, build)
                   + utf(self.name) + b"\x00" + utf("com.corrodinggames.rts.java")
                   + utf(identity + server_id) + struct.pack(">i", checksum)
                   + utf(challenge(seed)) + utf(f"#{extra & 0xffffff:06X}"))
        self.send(110, payload)

    def joined(self):
        for kind in (106, 115):
            self.wait(lambda e: e.get("type") == kind and e.get("direction") == "receive")

    def alive(self):
        require(not any("terminal" in e or e.get("type") in (150, 111) for e in self.events),
                f"{self.name} 已断开或收到断开包")
        start = len(self.events)
        marker = "probe_alive_" + uuid.uuid4().hex[:10]
        self.send(140, utf(marker) + b"\x00")
        self.wait(lambda e: e.get("type") == 141 and marker in e.get("text", ""), start=start)

    def disconnect_evidence(self, start, seconds=4):
        # 即使已收 111 仍读到 EOF 或固定观察窗结束；不主动断开来制造 EOF。
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline and not any("terminal" in e for e in self.events[start:]):
            time.sleep(0.05)
        return [dict(e) for e in self.events[start:]
                if e.get("direction") == "receive" and e.get("type") in (150, 111) or "terminal" in e]

    def close(self):
        self.stopping = True
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.sock.close()
        self.thread.join(timeout=2)


class Console:
    def __init__(self, proc, log):
        self.proc, self.lines = proc, []
        def read():
            with log.open("w", encoding="utf-8") as out:
                for line in proc.stdout:
                    out.write(line)
                    out.flush()
                    self.lines.append(line.rstrip())
        self.thread = threading.Thread(target=read, daemon=True)
        self.thread.start()

    def wait(self, fragment, start=0, timeout=20):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            for line in self.lines[start:]:
                if fragment in line:
                    return line
            require(self.proc.poll() is None, f"launcher 提前退出 {self.proc.returncode}，等待 {fragment}")
            time.sleep(0.05)
        raise RuntimeError(f"控制台等待超时：{fragment}；详见 server.log")

    def send(self, text):
        require(self.proc.poll() is None, "launcher 已退出")
        start = len(self.lines)
        self.proc.stdin.write(text + "\n")
        self.proc.stdin.flush()
        return start

    def players(self):
        start = self.send("players 1")
        self.wait("[命令] 在线玩家 1/", start)
        barrier = self.send("status")
        self.wait("[命令] 阶段：战役室", barrier)
        text = "\n".join(self.lines[start:])
        rows = {}
        for number, name, slot in re.findall(r"#(\d+)\s+(KickProbe[AB])(?:\s+\[管理员\])?\s+槽位：(\d+)", text):
            require(name not in rows, f"玩家列表重复名称：{name}")
            rows[name] = dict(joinSequence=int(number), slot=int(slot))
        require(set(rows) == {"KickProbeA", "KickProbeB"}, f"未解析到两名实际玩家：{text}")
        return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--installation", type=Path, required=True)
    parser.add_argument("--engine-dir", type=Path, required=True)
    parser.add_argument("--java", type=Path, required=True)
    parser.add_argument("--port", type=int, default=5138)
    parser.add_argument("--units-checksum", type=int, help="可选官方 core units checksum；省略则由本工具服务的拒绝诊断读取一次")
    args = parser.parse_args()
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8")
    scratch = Path(__file__).resolve().parents[1] / ".testlab" / "kick-probe"
    scratch.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix="run-", dir=scratch))
    report = dict(scope="本地 PC 1.15 TCP 协议验收，不是官方图形 UI 验收；不验证局内玩法。",
                  not_covered=["普通玩家 .kick 权限拒绝", "旧 joinSequence kick 拒绝", "players 多页翻页"],
                  port=args.port, passed=False, clients={}, checks={}, cleanup={})
    proc, console, peers = None, None, []

    def connect(label, name, checksum, identity):
        evidence = []
        report["clients"][label] = evidence
        peer = Peer(args.port, name, evidence)
        peers.append(peer)
        peer.register(checksum, identity)
        return peer

    try:
        require(1 <= args.port <= 65535 and args.port != 5123, "必须使用独立端口；禁止 5123")
        require(port_free(args.port), "实验端口 TCP/UDP 已占用；不会连接或停止现有服务")
        installation, engine, java = args.installation.resolve(), args.engine_dir.resolve(), args.java.resolve()
        require(java.is_file() and any((installation / "lib").glob("*.jar")), "java 或 installation/lib/*.jar 不存在")
        require((engine / "game-lib.jar").is_file() and (engine / "assets").is_dir()
                and (engine / "libs").is_dir(), "engine-dir 缺少 game-lib.jar/assets/libs")
        home = root / "home"
        (home / "config").mkdir(parents=True)
        (home / "plugins").mkdir()
        (home / "config" / "server.properties").write_text(
            f"server.port={args.port}\nroom.allow_controller_return=true\nplugins.disabled=\n", encoding="utf-8")
        for jar in (installation / "plugins").glob("*.jar"):
            shutil.copy2(jar, home / "plugins" / jar.name)
        env = {k: v for k, v in os.environ.items() if not k.upper().startswith("TSERVER_")
               and k.upper() not in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")}
        env.update(TSERVER_HOME=str(home), TSERVER_GAME_DIR=str(engine), TSERVER_PUBLIC_INFO_QUERY="false")
        command = [str(java), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                   "-cp", str(installation / "lib" / "*"), "tserver.launcher.MainKt"]
        report.update(command=command, home=str(home), engine_dir=str(engine))
        require(port_free(args.port), "启动前端口已被其他程序占用")
        proc = subprocess.Popen(command, cwd=root, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace",
                                bufsize=1, start_new_session=os.name != "nt")
        report["owned_launcher_pid"] = proc.pid
        console = Console(proc, root / "server.log")
        binding = console.wait(f"官方监听端口：TCP={args.port} UDP={args.port}", timeout=90)
        console.wait("[房间] 新房已开放；会话=", timeout=90)
        console.wait("控制台：")
        report["binding"] = binding
        checksum = args.units_checksum
        if checksum is None:
            start = len(console.lines)
            calibration = connect("checksum_calibration", "KickProbeB", -1, uuid.uuid4().hex)
            line = console.wait("game.getAllUnitsChecksum():", start)
            match = re.search(r"game\.getAllUnitsChecksum\(\):\s*(-?\d+)", line)
            require(match is not None, "无法自动读取 checksum，请显式提供 --units-checksum")
            checksum = int(match.group(1))
            calibration.disconnect_evidence(0)
            calibration.close()
        report["units_checksum"] = checksum
        identity = uuid.uuid4().hex
        b = connect("B", "KickProbeB", checksum, identity)
        b.joined()
        a = connect("A", "KickProbeA", checksum, uuid.uuid4().hex)
        a.joined()
        a.alive()
        b.alive()
        before = console.players()
        report["players_before"] = before
        reason = "协议验收 中文 reason with spaces"
        start = len(b.events)
        mark = console.send(f"kick {before['KickProbeB']['joinSequence']} {reason}")
        console.wait("已提交踢出请求", mark)
        evidence = b.disconnect_evidence(start, seconds=8)
        types = [e["type"] for e in evidence if "type" in e]
        kick_ok = types == [150, 111] and evidence[0].get("text") == reason
        report["checks"]["kick"] = dict(passed=kick_ok, expected_reason=reason, observed=evidence,
                                              note="150 后缺少 111 时判失败；保留实际 EOF/超时，不补造报文")
        require(150 in types and next(e for e in evidence if e.get("type") == 150).get("text") == reason,
                "未收到正确 150 UTF reason，停止后续场景")
        a.alive()
        report["checks"]["A_survives_kick"] = dict(passed=True, evidence="新聊天 140 发出并实际收到 141 回显")
        b.close()
        new_b = connect("B_reconnected", "KickProbeB", checksum, identity)
        new_b.joined()
        new_b.alive()
        after = console.players()
        report["players_after"] = after
        report["checks"]["reconnect_number"] = dict(passed=(after["KickProbeB"]["joinSequence"] >
            before["KickProbeB"]["joinSequence"] and after["KickProbeA"] == before["KickProbeA"]))
        starts = {"A": len(a.events), "B_reconnected": len(new_b.events)}
        mark = console.send("room close")
        console.wait("[命令] 关闭当前房间：已完成", mark)
        for label, peer in (("A", a), ("B_reconnected", new_b)):
            observed = peer.disconnect_evidence(starts[label])
            received = [e["type"] for e in observed if "type" in e]
            report["checks"]["room_close_" + label] = dict(passed=received == [111], observed=observed)
        report["passed"] = all(check["passed"] for check in report["checks"].values())
    except Exception as error:
        report["error"] = f"{type(error).__name__}: {error}"
    finally:
        # 先 shutdown 且有界等待；只在自己创建且仍存活的 launcher 上做强制收尾。
        try:
            if proc is not None and proc.poll() is None:
                report["cleanup"]["graceful_requested"] = True
                try:
                    console.send("shutdown")
                    proc.wait(timeout=25)
                except (OSError, RuntimeError, subprocess.TimeoutExpired):
                    report["cleanup"]["forced_owned_tree"] = True
                    if proc.poll() is None:
                        if os.name == "nt":
                            result = subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                                                    capture_output=True, timeout=10)
                            report["cleanup"]["taskkill_exit_code"] = result.returncode
                        else:
                            os.killpg(proc.pid, signal.SIGTERM)
                            try:
                                proc.wait(timeout=5)
                            except subprocess.TimeoutExpired:
                                os.killpg(proc.pid, signal.SIGKILL)
                        proc.wait(timeout=10)
            if proc is not None:
                report["cleanup"]["exit_code"] = proc.returncode
                report["cleanup"]["port_released"] = port_free(args.port)
                require(proc.returncode == 0 and report["cleanup"]["port_released"]
                        and not report["cleanup"].get("forced_owned_tree"), "服务进程未正常退出或端口未释放")
        except Exception as error:
            report["cleanup"]["error"] = f"{type(error).__name__}: {error}"
            report["passed"] = False
        for peer in peers:
            peer.close()
        if console is not None:
            console.thread.join(timeout=2)
        path = root / "report.json"
        path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(f"passed={report['passed']}；报告：{path}", flush=True)
        if "error" in report:
            print(report["error"], file=sys.stderr)
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
