"""TServer Web 管理面独立黑盒实验（boot / official）。

约束：
- 只使用 Python 标准库；不连接、不结束任何现有开发服，不写安装目录。
- 每次实验在仓库 .testlab/web-probes 下创建独立临时目录，复制安装包 plugins/*.jar
  到自己的 home，使用独立端口和独立 token。
- boot 场景把 TSERVER_GAME_DIR 指向临时目录中不存在的路径，确保不加载游戏；
  official 场景只把实参交给 launcher 的 EngineProcess，由它创建 worker/CWD，
  本脚本不复制、不修改游戏文件。
- 所有 HTTP 断言都读取真实响应并解析 JSON；不以日志文字代替接口结果。
- 正常收尾只通过本进程 stdin 发送 shutdown；只有失败时才终止本脚本 Popen 的
  进程树，绝不按进程名或端口杀进程。

用法：
  python tools/web_cli_probe.py --installation <tserver安装目录> --java <java.exe> \
      --scenario boot
  python tools/web_cli_probe.py --installation <tserver安装目录> --java <java.exe> \
      --scenario official --engine-dir <official115目录>

--http-port / --game-port 默认 0，表示自动选择空闲端口；分别禁止 5124 / 5123。
"""

from __future__ import annotations

import argparse
from collections import deque
import datetime
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import traceback
import urllib.parse
import zipfile


ADMIN_PLUGIN_ID = "tserver-admin"
API_PREFIX = f"/plugins/{ADMIN_PLUGIN_ID}/api/v1"
UI_PREFIX = f"/plugins/{ADMIN_PLUGIN_ID}/ui"
STATUS_PATH = f"{API_PREFIX}/status"
OPEN_PATH = f"{API_PREFIX}/room/open"
CLOSE_PATH = f"{API_PREFIX}/room/close"
RESTART_PATH = f"{API_PREFIX}/room/restart"
RETURN_PATH = f"{API_PREFIX}/room/return"
STATIC_INDEX_PATH = f"{UI_PREFIX}/index.html"

REQUEST_TIMEOUT = 10.0
STARTUP_TIMEOUT = 300.0
OPEN_OPERATION_TIMEOUT = 240.0
CLOSE_OPERATION_TIMEOUT = 60.0
STATUS_WAIT_TIMEOUT = 60.0
SHUTDOWN_TIMEOUT = 90.0
TOTAL_TIMEOUT = 1800.0

MAX_RESPONSE_BYTES = 8 * 1024 * 1024
MAX_REQUEST_BODY = 64 * 1024
FORBIDDEN_HTTP_PORT = 5124
FORBIDDEN_GAME_PORT = 5123

TERMINAL_STATES = {"COMPLETED", "FAILED", "CANCELLED", "UNKNOWN"}
APPLICATION_STATES = {"STARTING", "READY", "STOPPING", "FAILED"}
ROOM_STATES = {"OPENING", "LOBBY", "IN_MATCH", "CLOSING", "CLEANUP_FAILED"}
PROBLEM_KINDS = {"APPLICATION_STARTUP", "ROOM_OPEN", "ROOM_CLEANUP", "INTERNAL"}

CONTRACT_POINTS = [
    "管理插件 id 为 tserver-admin；API 前缀 /plugins/tserver-admin/api/v1，静态前缀 /plugins/tserver-admin/ui。",
    "GET /status 返回 host{applicationId,revision}、state、room{context{sessionId,generation},state,players}、problem。",
    "POST /room/open|close|restart|return 使用 Bearer token、Idempotency-Key 和 expectedHost；return 还需要 expectedRoom。",
    "受理返回 202 与 operationId{applicationId,sequence}；查询 /operations/<applicationId>/<sequence> 返回 action/state/failure/detail。",
    "业务错误正文为 {error,message}，传输错误至少包含 {error}；本脚本断言 unauthorized、cross_origin_forbidden、invalid_json、payload_too_large、invalid_argument、KEY_CONFLICT、STALE_CONTEXT、NOT_FOUND。",
    "请求正文上限 64 KiB，超过时返回 413 payload_too_large。",
    "同 Idempotency-Key 同 action 返回原 operationId；同 Key 不同 action 返回 409 KEY_CONFLICT。",
    "Origin 只允许本机同源；伪造 Host 不会进入允许列表，恶意 Origin 与匹配伪造 Host 的 Origin 均为 403。",
    "静态 /plugins/tserver-admin/ui/index.html 为 Public，不需要 token。",
    "boot 场景中不存在的引擎目录使 open 操作最终 FAILED，problem.kind=ROOM_OPEN，Web 保持 READY。",
    "official 场景中 open/close 成功会推进 host.revision；同一进程内 applicationId 不变。",
    "ApplicationOperations 对 Pending 轮询有 30s 执行期限；同步 open/close 的终态由 backend 返回结果决定。",
    "控制台 shutdown 命令正常退出码为 0，并释放 HTTP/TCP/UDP 端口。",
]


class ProbeFailure(AssertionError):
    """实验断言失败；由顶层收尾统一记录并清理。"""


class RequestError(Exception):
    """连接或读取失败；启动轮询会把它当作暂态错误。"""


class SecretGuard:
    """把 token 从日志、证据和报告中即时移除，并记录是否曾经暴露。"""

    def __init__(self, token: str) -> None:
        self._token = token
        self._lock = threading.Lock()
        self.exposed = False

    def sanitize(self, value):
        if not isinstance(value, str):
            return value
        if not self._token or self._token not in value:
            return value
        with self._lock:
            self.exposed = True
        return value.replace(self._token, "<redacted>")

    def sanitize_tree(self, value):
        if isinstance(value, str):
            return self.sanitize(value)
        if isinstance(value, dict):
            return {self.sanitize(str(key)): self.sanitize_tree(item) for key, item in value.items()}
        if isinstance(value, list):
            return [self.sanitize_tree(item) for item in value]
        if isinstance(value, tuple):
            return [self.sanitize_tree(item) for item in value]
        return value


class HttpResponse:
    def __init__(self, status, reason, headers, body, elapsed_ms, send_error=None):
        self.status = status
        self.reason = reason
        self.headers = headers
        self.body = body
        self.elapsed_ms = elapsed_ms
        self.send_error = send_error

    def header(self, name):
        values = self.headers.get(name.lower())
        return values[-1] if values else None


def _now_iso() -> str:
    return datetime.datetime.now().astimezone().isoformat(timespec="seconds")


def _preview(data: bytes, limit: int = 2048) -> str:
    text = data[:limit].decode("utf-8", "replace")
    if len(data) > limit:
        text += f"...<{len(data)} bytes>"
    return text


def _is_int(value) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _can_bind(port: int, kind: int, host: str) -> bool:
    with socket.socket(socket.AF_INET, kind) as sock:
        if os.name == "nt":
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        try:
            sock.bind((host, port))
        except OSError:
            return False
    return True


def _can_rebind(port: int, kind: int, host: str) -> bool:
    """收尾检查用：允许复用 TIME_WAIT，避免把已释放端口误判为占用。"""
    with socket.socket(socket.AF_INET, kind) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind((host, port))
        except OSError:
            return False
    return True


def _read_plugin_properties(jar_path: Path):
    try:
        with zipfile.ZipFile(jar_path) as jar:
            try:
                raw = jar.read("tserver-plugin.properties")
            except KeyError:
                return None
    except (OSError, zipfile.BadZipFile):
        return None
    text = raw.decode("utf-8", "replace")
    properties = {}
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#") or stripped.startswith("!"):
            continue
        if "=" in stripped:
            key, value = stripped.split("=", 1)
        elif ":" in stripped:
            key, value = stripped.split(":", 1)
        else:
            continue
        properties[key.strip()] = value.strip()
    return properties


def _status_shape_problem(doc):
    if not isinstance(doc, dict):
        return "状态不是 JSON 对象"
    for key in ("host", "state", "room", "problem"):
        if key not in doc:
            return f"缺少字段 {key}"
    host = doc["host"]
    if not isinstance(host, dict):
        return "host 不是对象"
    if not isinstance(host.get("applicationId"), str) or not host["applicationId"]:
        return "host.applicationId 不是非空字符串"
    if not _is_int(host.get("revision")) or host["revision"] < 0:
        return "host.revision 不是非负整数"
    state = doc["state"]
    if not isinstance(state, str) or state not in APPLICATION_STATES:
        return f"state 未知：{state!r}"
    room = doc["room"]
    if room is not None:
        if not isinstance(room, dict):
            return "room 不是对象或 null"
        for key in ("context", "state", "players"):
            if key not in room:
                return f"room 缺少字段 {key}"
        context = room["context"]
        if not isinstance(context, dict):
            return "room.context 不是对象"
        if not isinstance(context.get("sessionId"), str) or not context["sessionId"]:
            return "room.context.sessionId 不是非空字符串"
        if not _is_int(context.get("generation")) or context["generation"] < 0:
            return "room.context.generation 不是非负整数"
        room_state = room["state"]
        if not isinstance(room_state, str) or room_state not in ROOM_STATES:
            return f"room.state 未知：{room_state!r}"
        if not isinstance(room["players"], list):
            return "room.players 不是数组"
        for player in room["players"]:
            if not isinstance(player, dict):
                return "room.players 元素不是对象"
            for key in ("playerId", "joinSequence", "name", "controller", "spectator"):
                if key not in player:
                    return f"room.players 缺少字段 {key}"
            if not isinstance(player["playerId"], str):
                return "player.playerId 不是字符串"
            if not _is_int(player["joinSequence"]):
                return "player.joinSequence 不是整数"
            if not isinstance(player["name"], str):
                return "player.name 不是字符串"
            if not isinstance(player["controller"], bool) or not isinstance(player["spectator"], bool):
                return "player.controller/spectator 不是布尔值"
    problem = doc["problem"]
    if problem is not None:
        if not isinstance(problem, dict):
            return "problem 不是对象或 null"
        kind = problem.get("kind")
        if not isinstance(kind, str) or kind not in PROBLEM_KINDS:
            return f"problem.kind 未知：{kind!r}"
        if not isinstance(problem.get("message"), str) or not problem["message"]:
            return "problem.message 不是非空字符串"
    return None


def _operation_shape_problem(doc):
    if not isinstance(doc, dict):
        return "操作不是 JSON 对象"
    for key in ("id", "action", "state", "createdAt", "updatedAt", "failure", "detail"):
        if key not in doc:
            return f"操作缺少字段 {key}"
    ident = doc["id"]
    if not isinstance(ident, dict):
        return "id 不是对象"
    if not isinstance(ident.get("applicationId"), str) or not ident["applicationId"]:
        return "id.applicationId 不是非空字符串"
    if not _is_int(ident.get("sequence")) or ident["sequence"] < 1:
        return "id.sequence 不是正整数"
    action = doc["action"]
    if not isinstance(action, dict) or not isinstance(action.get("type"), str):
        return "action.type 缺失"
    state = doc["state"]
    if not isinstance(state, str) or state not in {"PENDING", "RUNNING"} | TERMINAL_STATES:
        return f"操作 state 未知：{state!r}"
    if not isinstance(doc["createdAt"], str) or not isinstance(doc["updatedAt"], str):
        return "createdAt/updatedAt 不是字符串"
    if doc["failure"] is not None and not isinstance(doc["failure"], str):
        return "failure 不是字符串或 null"
    if doc["detail"] is not None and not isinstance(doc["detail"], str):
        return "detail 不是字符串或 null"
    return None


def _operation_id_problem(doc, expected_app_id):
    if not isinstance(doc, dict):
        return "受理响应不是 JSON 对象"
    ident = doc.get("operationId")
    if not isinstance(ident, dict):
        return "缺少 operationId 对象"
    if ident.get("applicationId") != expected_app_id:
        return f"operationId.applicationId 不一致：{ident.get('applicationId')!r}"
    if not _is_int(ident.get("sequence")) or ident["sequence"] < 1:
        return "operationId.sequence 不是正整数"
    return None


class Probe:
    def __init__(self, args):
        self.args = args
        repo = Path(__file__).resolve().parents[1]
        probes = repo / ".testlab" / "web-probes"
        probes.mkdir(parents=True, exist_ok=True)
        self.root = Path(tempfile.mkdtemp(prefix=f"web-{args.scenario}-", dir=str(probes))).resolve()
        self.home = self.root / "server"
        self.log_path = self.root / "tserver.log"
        self.evidence_path = self.root / "evidence.jsonl"
        self.report_path = self.root / "report.json"

        self.token = secrets.token_urlsafe(32)
        self.guard = SecretGuard(self.token)
        self.checks = []
        self.notes = []
        self.log_lines = deque(maxlen=200)
        self.log_lock = threading.Lock()
        self.evidence_file = None
        self.exchange_count = 0
        self.forced = False
        self.shutdown_sent = False
        self.kill_method = None
        self.proc = None
        self.reader_thread = None
        self.http_port = None
        self.game_port = None
        self.installation = None
        self.engine_dir = None
        self.java = None
        self.command = []
        self.env = {}
        self.app_id = None
        self.initial_revision = None
        self.deadline = time.monotonic() + TOTAL_TIMEOUT
        self.report = {
            "probe": "web_cli_probe",
            "scope": "独立目录/端口/进程的 Web 管理面黑盒实验；不连接现有开发服。",
            "scenario": args.scenario,
            "startedAt": _now_iso(),
            "finishedAt": None,
            "passed": False,
            "forced": False,
            "secret_exposed": False,
            "failure": None,
            "checks": [],
            "notes": [],
            "paths": {
                "root": str(self.root),
                "home": str(self.home),
                "log": str(self.log_path),
                "evidence": str(self.evidence_path),
                "report": str(self.report_path),
            },
            "ports": {
                "requestedHttp": args.http_port,
                "http": None,
                "requestedGame": args.game_port,
                "game": None,
            },
            "installation": None,
            "engineDir": None,
            "java": None,
            "command": [],
            "environment": {},
            "plugins": [],
            "process": {
                "parentPid": None,
                "workerPid": None,
                "exitCode": None,
                "shutdown": "stdin",
                "forced": False,
                "killMethod": None,
                "managementLine": None,
                "managementAddress": None,
            },
            "http": {"exchanges": 0},
            "port_evidence": {},
            "contract_points": list(CONTRACT_POINTS),
            "log_tail": [],
        }

    # ---------------------------------------------------------------- 基础记录

    def add_check(self, name, ok, detail=""):
        self.checks.append({
            "name": name,
            "ok": bool(ok),
            "detail": self.guard.sanitize(str(detail)),
        })
        return bool(ok)

    def check(self, name, condition, detail=""):
        ok = bool(condition)
        if not self.add_check(name, ok, "" if ok else detail):
            raise ProbeFailure(f"{name}：{detail}")

    def note(self, name, detail=""):
        self.notes.append({"name": name, "detail": self.guard.sanitize(str(detail))})

    def _check_budget(self):
        if time.monotonic() > self.deadline:
            raise ProbeFailure(f"实验总等待超时（{TOTAL_TIMEOUT:.0f}s）")

    # ---------------------------------------------------------------- 准备

    def prepare(self):
        self.evidence_file = open(self.evidence_path, "w", encoding="utf-8", newline="\n")

        installation = Path(self.args.installation).expanduser().resolve()
        self.installation = installation
        self.report["installation"] = str(installation)
        self.check("setup.installation", installation.is_dir(), f"安装目录不存在：{installation}")

        lib_dir = installation / "lib"
        plugin_dir = installation / "plugins"
        self.check("setup.lib", lib_dir.is_dir() and any(lib_dir.glob("*.jar")),
                   f"缺少 lib/*.jar：{lib_dir}")
        self.check("setup.plugins_dir", plugin_dir.is_dir(), f"缺少 plugins 目录：{plugin_dir}")

        source_jars = sorted(plugin_dir.glob("*.jar"))
        self.check("setup.plugins_jars", bool(source_jars), f"plugins 目录没有 jar：{plugin_dir}")
        self._check_admin_jar(source_jars)

        self.java = self._resolve_java()
        self.report["java"] = str(self.java)
        self.check("setup.java", self.java.is_file(), f"java 不存在：{self.java}")

        if self.args.scenario == "official":
            if self.args.engine_dir is None:
                raise ProbeFailure("official 场景必须提供 --engine-dir")
            engine_dir = Path(self.args.engine_dir).expanduser().resolve()
            self.check("setup.engine_dir", engine_dir.is_dir(), f"引擎目录不存在：{engine_dir}")
            self.check("setup.engine_assets", (engine_dir / "assets").is_dir(),
                       f"缺少 assets：{engine_dir / 'assets'}")
            self.check("setup.engine_libs", (engine_dir / "libs").is_dir(),
                       f"缺少 libs：{engine_dir / 'libs'}")
            self.check("setup.engine_game_lib", (engine_dir / "game-lib.jar").is_file(),
                       f"缺少 game-lib.jar：{engine_dir / 'game-lib.jar'}")
            self.engine_dir = engine_dir
            self.note("engine.mode",
                      "official：TSERVER_GAME_DIR 指向实参；worker 与 CWD 由 launcher EngineProcess 创建，脚本不复制/修改游戏文件。")
        else:
            # 关键：boot 必须让 launcher 看到不存在的引擎目录，不能回退到安装包内的引擎。
            engine_dir = (self.root / "absent-engine" / "official115").resolve()
            self.check("setup.boot_engine_absent", not engine_dir.exists(),
                       f"boot 的引擎目录不应存在：{engine_dir}")
            self.engine_dir = engine_dir
            self.note("engine.mode", "boot：TSERVER_GAME_DIR 指向临时目录内不存在的路径，确保不加载引擎。")
        self.report["engineDir"] = str(self.engine_dir)

        self._resolve_ports()
        self._write_config_and_copy(source_jars)

        self.env = {
            key: value for key, value in os.environ.items()
            if not key.upper().startswith("TSERVER_")
            and key.upper() not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"}
        }
        self.env["TSERVER_HOME"] = str(self.home)
        self.env["TSERVER_GAME_DIR"] = str(self.engine_dir)
        self.report["environment"] = {
            "TSERVER_HOME": str(self.home),
            "TSERVER_GAME_DIR": str(self.engine_dir),
        }

        self.command = [
            str(self.java),
            "-Dfile.encoding=UTF-8",
            "-Dstdout.encoding=UTF-8",
            "-Dstderr.encoding=UTF-8",
            "-cp",
            str(lib_dir / "*"),
            "tserver.launcher.MainKt",
        ]
        self.report["command"] = list(self.command)

    def _check_admin_jar(self, jars):
        matches = []
        for jar in jars:
            properties = _read_plugin_properties(jar)
            if properties is not None and properties.get("id") == ADMIN_PLUGIN_ID:
                matches.append((jar, properties))
        self.check("setup.admin_plugin", len(matches) == 1,
                   f"安装包 plugins 中应恰好有一个 id={ADMIN_PLUGIN_ID} 的 jar，实际 {len(matches)}")
        jar, properties = matches[0]
        self.check("setup.admin_lifecycle", properties.get("lifecycle") == "application",
                   f"{jar.name} 的 lifecycle={properties.get('lifecycle')!r}")
        access = {item.strip() for item in properties.get("server-access", "").split(",") if item.strip()}
        self.check("setup.admin_access", {"server.read", "room.manage"}.issubset(access),
                   f"{jar.name} 的 server-access={sorted(access)}")
        self.note("setup.admin_jar", f"{jar.name}")

    def _resolve_java(self):
        raw = Path(self.args.java).expanduser()
        if raw.is_file():
            return raw.resolve()
        found = shutil.which(str(self.args.java))
        if found:
            return Path(found).resolve()
        raise ProbeFailure(f"找不到 java 可执行文件：{self.args.java}")

    def _pick_free_port(self, for_game, exclude):
        for _ in range(200):
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
                probe.bind(("127.0.0.1", 0))
                port = probe.getsockname()[1]
            if port in exclude:
                continue
            if for_game:
                if port == FORBIDDEN_GAME_PORT:
                    continue
                if not _can_bind(port, socket.SOCK_STREAM, "0.0.0.0"):
                    continue
                if not _can_bind(port, socket.SOCK_DGRAM, "0.0.0.0"):
                    continue
            else:
                if port == FORBIDDEN_HTTP_PORT:
                    continue
                if not _can_bind(port, socket.SOCK_STREAM, "127.0.0.1"):
                    continue
            return port
        raise ProbeFailure("无法分配空闲端口")

    def _resolve_ports(self):
        http_requested = self.args.http_port
        game_requested = self.args.game_port
        self.check("setup.http_port_range", 0 <= http_requested <= 65535,
                   f"--http-port 超出范围：{http_requested}")
        self.check("setup.game_port_range", 0 <= game_requested <= 65535,
                   f"--game-port 超出范围：{game_requested}")
        self.check("setup.http_port_not_reserved", http_requested != FORBIDDEN_HTTP_PORT,
                   f"--http-port 禁止使用 {FORBIDDEN_HTTP_PORT}")
        self.check("setup.game_port_not_reserved", game_requested != FORBIDDEN_GAME_PORT,
                   f"--game-port 禁止使用 {FORBIDDEN_GAME_PORT}")
        if http_requested and game_requested:
            self.check("setup.ports_requested_distinct", http_requested != game_requested,
                       "HTTP 与游戏端口不能相同")

        if http_requested == 0:
            exclude = {FORBIDDEN_HTTP_PORT}
            if game_requested:
                exclude.add(game_requested)
            self.http_port = self._pick_free_port(False, exclude)
        else:
            self.check("setup.http_port_free",
                       _can_bind(http_requested, socket.SOCK_STREAM, "127.0.0.1"),
                       f"HTTP 端口已被占用：{http_requested}")
            self.http_port = http_requested

        if game_requested == 0:
            self.game_port = self._pick_free_port(True, {FORBIDDEN_GAME_PORT, self.http_port})
        else:
            self.check("setup.game_port_free",
                       _can_bind(game_requested, socket.SOCK_STREAM, "0.0.0.0")
                       and _can_bind(game_requested, socket.SOCK_DGRAM, "0.0.0.0"),
                       f"游戏 TCP/UDP 端口已被占用：{game_requested}")
            self.game_port = game_requested

        self.check("setup.ports_distinct", self.http_port != self.game_port,
                   f"HTTP/游戏端口冲突：{self.http_port}")
        self.check("setup.ports_not_reserved_actual",
                   self.http_port != FORBIDDEN_HTTP_PORT and self.game_port != FORBIDDEN_GAME_PORT,
                   f"实际端口命中保留值：http={self.http_port}, game={self.game_port}")
        self.report["ports"]["http"] = self.http_port
        self.report["ports"]["game"] = self.game_port

    def _write_config_and_copy(self, source_jars):
        config_dir = self.home / "config"
        plugins_dir = self.home / "plugins"
        config_dir.mkdir(parents=True, exist_ok=True)
        plugins_dir.mkdir(parents=True, exist_ok=True)

        server_properties = (
            f"server.port={self.game_port}\n"
            "room.auto_open=false\n"
            "room.allow_controller_return=true\n"
        )
        web_properties = (
            "web.enabled=true\n"
            "web.bind=127.0.0.1\n"
            f"web.port={self.http_port}\n"
            f"web.token={self.token}\n"
            f"web.plugin_grants.{ADMIN_PLUGIN_ID}=server.read,room.manage\n"
        )
        (config_dir / "server.properties").write_bytes(server_properties.encode("utf-8"))
        (config_dir / "web.properties").write_bytes(web_properties.encode("utf-8"))
        self.check("setup.server_properties", (config_dir / "server.properties").is_file(),
                   "server.properties 未写入")
        self.check("setup.web_properties", (config_dir / "web.properties").is_file(),
                   "web.properties 未写入")

        copied = []
        for jar in source_jars:
            target = plugins_dir / jar.name
            shutil.copy2(jar, target)
            copied.append({"file": jar.name, "bytes": target.stat().st_size})
        self.report["plugins"] = copied
        self.check("setup.plugins_copied",
                   len(list(plugins_dir.glob("*.jar"))) == len(source_jars),
                   f"复制插件数量不一致：源 {len(source_jars)}")
        self.note("setup.copy_scope", "只复制安装包 plugins 顶层 jar；PluginCatalog 不扫描子目录。")

    # ---------------------------------------------------------------- 进程与日志

    def start(self):
        self._check_budget()
        creationflags = 0
        start_new_session = False
        if os.name == "nt":
            creationflags = getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
        else:
            start_new_session = True
        try:
            self.proc = subprocess.Popen(
                self.command,
                cwd=str(self.root),
                env=self.env,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="replace",
                bufsize=1,
                creationflags=creationflags,
                start_new_session=start_new_session,
            )
        except OSError as error:
            raise ProbeFailure(f"启动 Java 失败：{error}") from error
        self.report["process"]["parentPid"] = self.proc.pid
        self.check("process.started", self.proc.pid > 0, f"pid={self.proc.pid}")
        self.reader_thread = threading.Thread(target=self._reader, name="tserver-log-reader", daemon=True)
        self.reader_thread.start()

    def _reader(self):
        try:
            with open(self.log_path, "w", encoding="utf-8", newline="\n", buffering=1) as log:
                assert self.proc is not None and self.proc.stdout is not None
                for raw_line in self.proc.stdout:
                    line = self.guard.sanitize(raw_line.rstrip("\r\n"))
                    log.write(line + "\n")
                    log.flush()
                    with self.log_lock:
                        self.log_lines.append(line)
                    self._parse_log_line(line)
        except Exception as error:  # 读日志失败不能拖死主流程
            self.note("log.reader_error", f"{type(error).__name__}: {error}")

    def _parse_log_line(self, line):
        if "[宿主] 进程=" in line:
            try:
                value = line.split("[宿主] 进程=", 1)[1].strip().split()[0]
                self.report["process"]["workerPid"] = int(value)
            except (ValueError, IndexError):
                pass
        if "管理面：" in line:
            self.report["process"]["managementLine"] = line
            match = re.search(r"http://([^\s（(]+)", line)
            if match:
                self.report["process"]["managementAddress"] = match.group(1)

    def _log_tail(self, limit=40):
        with self.log_lock:
            return list(self.log_lines)[-limit:]

    def wait_ready(self):
        deadline = time.monotonic() + STARTUP_TIMEOUT
        missing_since = None
        last = "尚未连接"
        while True:
            self._check_budget()
            if self.proc is not None and self.proc.poll() is not None:
                raise ProbeFailure(
                    f"进程提前退出，exit={self.proc.returncode}；日志尾部：{self._log_tail()}")
            try:
                response = self.http("startup-probe", "GET", STATUS_PATH, auth=True,
                                     timeout=3.0, evidence=False)
                if response.status == 200:
                    doc = self._decode_json(response, "startup")
                    problem = _status_shape_problem(doc)
                    if problem is None and doc["state"] == "READY":
                        self.add_check("process.ready", True,
                                       f"GET /status 200；applicationId={doc['host']['applicationId']}")
                        self.report["process"]["readyAt"] = _now_iso()
                        return doc
                    last = f"状态结构无效：{problem}" if problem is not None else f"state={doc['state']}"
                elif response.status in (401, 403):
                    raise ProbeFailure(
                        f"管理面已监听但认证失败：HTTP {response.status}；"
                        f"body={_preview(response.body)}")
                elif response.status == 404:
                    now = time.monotonic()
                    if missing_since is None:
                        missing_since = now
                    if now - missing_since > 15.0:
                        raise ProbeFailure(
                            "管理面已监听但 /status 路由持续 404；请检查 admin 插件是否加载。")
                    last = "HTTP 404（/status 尚未注册）"
                else:
                    last = f"HTTP {response.status}；body={_preview(response.body, 300)}"
            except RequestError as error:
                last = str(error)
            if time.monotonic() > deadline:
                raise ProbeFailure(
                    f"等待管理面就绪超时（{STARTUP_TIMEOUT:.0f}s）；最后：{last}；"
                    f"日志尾部：{self._log_tail()}")
            time.sleep(0.25)

    # ---------------------------------------------------------------- HTTP

    def http(self, label, method, path, *, auth=False, headers=None, body=b"",
             host_header=None, timeout=REQUEST_TIMEOUT, evidence=True):
        self._check_budget()
        request_headers = {}
        if headers:
            request_headers.update(headers)
        if auth:
            request_headers["Authorization"] = f"Bearer {self.token}"
        if host_header is None:
            host_header = f"127.0.0.1:{self.http_port}"

        started = time.monotonic()
        send_error = None
        connection = http.client.HTTPConnection("127.0.0.1", self.http_port, timeout=timeout)
        try:
            connection.putrequest(method, path, skip_host=True, skip_accept_encoding=True)
            connection.putheader("Host", host_header)
            for name, value in request_headers.items():
                if isinstance(value, (list, tuple)):
                    for item in value:
                        connection.putheader(name, item)
                else:
                    connection.putheader(name, value)
            connection.putheader("Connection", "close")
            if body is not None and method in ("POST", "PUT", "PATCH"):
                connection.putheader("Content-Length", str(len(body)))
            connection.endheaders()
            if body:
                try:
                    connection.send(body)
                except OSError as error:
                    # 服务端可能在读取大正文前就已返回 413；继续尝试读取响应。
                    send_error = f"{type(error).__name__}: {error}"
            raw = connection.getresponse()
            response_body = raw.read(MAX_RESPONSE_BYTES + 1)
            response_headers = {}
            for name, value in raw.getheaders():
                response_headers.setdefault(name.lower(), []).append(value)
            response = HttpResponse(
                status=raw.status,
                reason=raw.reason,
                headers=response_headers,
                body=response_body[:MAX_RESPONSE_BYTES],
                elapsed_ms=int((time.monotonic() - started) * 1000),
                send_error=send_error,
            )
        except (OSError, http.client.HTTPException) as error:
            raise RequestError(f"{method} {path} 失败：{type(error).__name__}: {error}") from error
        finally:
            try:
                connection.close()
            except OSError:
                pass

        self.exchange_count += 1
        if evidence:
            self._write_evidence(label, method, path, host_header, request_headers, body, response)
        return response

    def _write_evidence(self, label, method, path, host_header, request_headers, body, response):
        safe_headers = {}
        for name, value in request_headers.items():
            if name.lower() == "authorization":
                safe_headers[name] = "Bearer <redacted>"
            else:
                safe_headers[name] = value
        parsed = None
        content_type = (response.header("content-type") or "").lower()
        if content_type.startswith("application/json") and len(response.body) <= 65536:
            try:
                parsed = json.loads(response.body.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                parsed = None
        entry = {
            "time": _now_iso(),
            "label": label,
            "request": {
                "method": method,
                "path": path,
                "hostHeader": host_header,
                "headers": safe_headers,
                "bodyBytes": len(body or b""),
                "bodyPreview": _preview(body or b"", 1024),
            },
            "response": {
                "status": response.status,
                "reason": response.reason,
                "headers": response.headers,
                "bodyBytes": len(response.body),
                "bodyPreview": _preview(response.body),
                "json": parsed,
                "elapsedMs": response.elapsed_ms,
                "sendError": response.send_error,
            },
        }
        if self.evidence_file is not None:
            self.evidence_file.write(json.dumps(self.guard.sanitize_tree(entry), ensure_ascii=False) + "\n")
            self.evidence_file.flush()

    def _decode_json(self, response, label):
        content_type = (response.header("content-type") or "").lower()
        if not content_type.startswith("application/json"):
            raise ProbeFailure(
                f"{label}：期望 JSON，实际 Content-Type={content_type!r}；"
                f"body={_preview(response.body)}")
        try:
            return json.loads(response.body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as error:
            raise ProbeFailure(
                f"{label}：JSON 解析失败：{error}；body={_preview(response.body)}") from error

    def expect_error(self, response, label, status, code):
        self.check(f"{label}.status", response.status == status,
                   f"期望 HTTP {status}，实际 {response.status}；body={_preview(response.body)}")
        doc = self._decode_json(response, label)
        self.check(f"{label}.error", doc.get("error") == code,
                   f"期望 error={code}，实际 {doc.get('error')!r}")
        return doc

    # ---------------------------------------------------------------- 状态与操作

    def read_status(self, label, evidence=True):
        response = self.http(label, "GET", STATUS_PATH, auth=True, evidence=evidence)
        self.check(f"{label}.http", response.status == 200,
                   f"期望 200，实际 {response.status}；body={_preview(response.body)}")
        doc = self._decode_json(response, label)
        problem = _status_shape_problem(doc)
        self.check(f"{label}.shape", problem is None, problem or "")
        return doc

    def fetch_status(self, label, evidence=False):
        response = self.http(label, "GET", STATUS_PATH, auth=True, evidence=evidence)
        if response.status != 200:
            raise ProbeFailure(
                f"{label}：期望 200，实际 {response.status}；body={_preview(response.body)}")
        doc = self._decode_json(response, label)
        problem = _status_shape_problem(doc)
        if problem is not None:
            raise ProbeFailure(f"{label}：状态结构无效：{problem}")
        return doc

    def wait_status(self, label, predicate, timeout=STATUS_WAIT_TIMEOUT):
        deadline = time.monotonic() + timeout
        last = None
        while True:
            self._check_budget()
            doc = self.fetch_status(f"{label}-poll", evidence=False)
            last = doc
            if predicate(doc):
                return self.fetch_status(label, evidence=True)
            if time.monotonic() > deadline:
                raise ProbeFailure(
                    f"{label}：等待状态超时（{timeout:.0f}s）；"
                    f"最后={json.dumps(last, ensure_ascii=False)[:800]}")
            time.sleep(0.25)

    def host_context(self, doc):
        return {
            "applicationId": doc["host"]["applicationId"],
            "revision": doc["host"]["revision"],
        }

    def action_body(self, host_context, extra=None):
        obj = {"expectedHost": host_context}
        if extra:
            obj.update(extra)
        return json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")

    def submit(self, label, path, key, body, expect=202):
        headers = {
            "Content-Type": "application/json",
            "Idempotency-Key": key,
        }
        response = self.http(label, "POST", path, auth=True, headers=headers, body=body)
        self.check(f"{label}.status", response.status == expect,
                   f"期望 HTTP {expect}，实际 {response.status}；body={_preview(response.body)}")
        doc = self._decode_json(response, label)
        if expect == 202:
            problem = _operation_id_problem(doc, self.app_id)
            self.check(f"{label}.operation_id", problem is None, problem or "")
            return doc["operationId"]
        return doc

    def fetch_operation(self, app_id, sequence, label, evidence=False):
        path = f"{API_PREFIX}/operations/{urllib.parse.quote(app_id, safe='')}/{sequence}"
        response = self.http(label, "GET", path, auth=True, evidence=evidence)
        if response.status != 200:
            raise ProbeFailure(
                f"{label}：期望 200，实际 {response.status}；body={_preview(response.body)}")
        doc = self._decode_json(response, label)
        problem = _operation_shape_problem(doc)
        if problem is not None:
            raise ProbeFailure(f"{label}：操作结构无效：{problem}")
        ident = doc["id"]
        if ident["applicationId"] != app_id or ident["sequence"] != sequence:
            raise ProbeFailure(
                f"{label}：操作 id 不一致，期望 {app_id}/{sequence}，"
                f"实际 {ident['applicationId']}/{ident['sequence']}")
        return doc

    def poll_operation(self, app_id, sequence, label, timeout, expected_action=None):
        deadline = time.monotonic() + timeout
        last = None
        while True:
            self._check_budget()
            doc = self.fetch_operation(app_id, sequence, f"{label}-poll", evidence=False)
            last = doc
            if doc["state"] in TERMINAL_STATES:
                final = self.fetch_operation(app_id, sequence, label, evidence=True)
                if expected_action is not None:
                    self.check(f"{label}.action", final["action"].get("type") == expected_action,
                               f"期望 action={expected_action}，实际 {final['action'].get('type')!r}")
                return final
            if time.monotonic() > deadline:
                raise ProbeFailure(
                    f"{label}：操作等待超时（{timeout:.0f}s）；最后 state={last['state']}，"
                    f"failure={last.get('failure')!r}，detail={last.get('detail')!r}")
            time.sleep(0.25)

    # ---------------------------------------------------------------- 公共断言

    def common_suite(self):
        doc = self.read_status("status.initial")
        self.check("status.initial.ready", doc["state"] == "READY",
                   f"实际 state={doc['state']!r}")
        self.check("status.initial.room_null", doc["room"] is None,
                   f"实际 room={json.dumps(doc['room'], ensure_ascii=False)[:300]}")
        self.check("status.initial.problem_null", doc["problem"] is None,
                   f"实际 problem={doc['problem']!r}")
        self.app_id = doc["host"]["applicationId"]
        self.initial_revision = doc["host"]["revision"]
        host = self.host_context(doc)

        response = self.http("auth.no_token", "GET", STATUS_PATH)
        self.expect_error(response, "auth.no_token", 401, "unauthorized")

        response = self.http(
            "auth.wrong_token", "GET", STATUS_PATH,
            headers={"Authorization": f"Bearer {secrets.token_urlsafe(32)}"},
        )
        self.expect_error(response, "auth.wrong_token", 401, "unauthorized")

        response = self.http("static.index", "GET", STATIC_INDEX_PATH)
        self.check("static.index.status", response.status == 200,
                   f"期望 200，实际 {response.status}；body={_preview(response.body)}")
        content_type = (response.header("content-type") or "").lower()
        self.check("static.index.content_type", content_type.startswith("text/html"),
                   f"实际 Content-Type={content_type!r}")
        text = response.body.decode("utf-8", "replace")
        self.check("static.index.body", "TServer Admin" in text,
                   "静态页正文缺少 TServer Admin 标识")

        same_origin = f"http://127.0.0.1:{self.http_port}"
        response = self.http("origin.same_origin", "GET", STATUS_PATH, auth=True,
                             headers={"Origin": same_origin})
        self.check("origin.same_origin.status", response.status == 200,
                   f"期望 200，实际 {response.status}；body={_preview(response.body)}")
        self.check("origin.same_origin.shape",
                   _status_shape_problem(self._decode_json(response, "origin.same_origin")) is None,
                   "同源状态 JSON 结构无效")

        response = self.http("origin.malicious", "GET", STATUS_PATH, auth=True,
                             headers={"Origin": "http://evil.example"})
        self.expect_error(response, "origin.malicious", 403, "cross_origin_forbidden")

        forged_host = f"attacker.example:{self.http_port}"
        response = self.http(
            "origin.forged_host", "GET", STATUS_PATH, auth=True,
            host_header=forged_host,
            headers={"Origin": f"http://attacker.example:{self.http_port}"},
        )
        self.expect_error(response, "origin.forged_host", 403, "cross_origin_forbidden")

        response = self.http(
            "input.invalid_json", "POST", OPEN_PATH, auth=True,
            headers={"Content-Type": "application/json", "Idempotency-Key": "invalid-json"},
            body=b'{"expectedHost":',
        )
        self.expect_error(response, "input.invalid_json", 400, "invalid_json")

        # 只要超过 64 KiB 就会在读取正文前被拒绝；用最小超限体避免客户端写入阻塞。
        oversize_body = b"a" * (MAX_REQUEST_BODY + 1)
        response = self.http(
            "input.oversize", "POST", OPEN_PATH, auth=True,
            headers={"Content-Type": "application/json", "Idempotency-Key": "oversize"},
            body=oversize_body, timeout=30.0,
        )
        self.expect_error(response, "input.oversize", 413, "payload_too_large")

        body = self.action_body(host)
        response = self.http(
            "input.missing_idempotency", "POST", CLOSE_PATH, auth=True,
            headers={"Content-Type": "application/json"}, body=body,
        )
        self.expect_error(response, "input.missing_idempotency", 400, "invalid_argument")

        response = self.http(
            "input.return_missing_room", "POST", RETURN_PATH, auth=True,
            headers={"Content-Type": "application/json", "Idempotency-Key": "return-missing-room"},
            body=body,
        )
        self.expect_error(response, "input.return_missing_room", 400, "invalid_argument")

        close_key = "close-empty-key"
        close_id = self.submit("close_empty.submit", CLOSE_PATH, close_key, body)
        close_doc = self.poll_operation(
            self.app_id, close_id["sequence"], "close_empty.operation",
            CLOSE_OPERATION_TIMEOUT, expected_action="CLOSE_ROOM",
        )
        self.check("close_empty.completed", close_doc["state"] == "COMPLETED",
                   f"实际 state={close_doc['state']!r}，failure={close_doc.get('failure')!r}")
        self.check("close_empty.failure_null", close_doc["failure"] is None,
                   f"实际 failure={close_doc['failure']!r}")

        repeat_id = self.submit("close_empty.repeat", CLOSE_PATH, close_key, body)
        self.check("close_empty.same_key_same_action_same_id", repeat_id == close_id,
                   f"原 {close_id}，重复 {repeat_id}")

        conflict = self.submit("close_empty.conflict", RESTART_PATH, close_key, body, expect=409)
        self.check("close_empty.same_key_different_action_409",
                   conflict.get("error") == "KEY_CONFLICT",
                   f"实际 error={conflict.get('error')!r}")

        after = self.read_status("status.after_close_empty")
        self.check("close_empty.revision_unchanged",
                   after["host"]["revision"] == self.initial_revision,
                   f"期望 {self.initial_revision}，实际 {after['host']['revision']}")
        self.check("close_empty.room_still_null", after["room"] is None,
                   f"实际 room={after['room']!r}")

        unknown_path = f"{API_PREFIX}/operations/{urllib.parse.quote(self.app_id, safe='')}/999999"
        response = self.http("operation.unknown", "GET", unknown_path, auth=True)
        self.expect_error(response, "operation.unknown", 404, "NOT_FOUND")

    # ---------------------------------------------------------------- boot

    def boot_suite(self):
        before = self.read_status("boot.before_open")
        self.check("boot.before_open.room_null", before["room"] is None,
                   f"实际 room={before['room']!r}")
        host = self.host_context(before)
        body = self.action_body(host)

        first_id = self.submit("boot.open1.submit", OPEN_PATH, "boot-open-1", body)
        first_doc = self.poll_operation(
            self.app_id, first_id["sequence"], "boot.open1.operation",
            OPEN_OPERATION_TIMEOUT, expected_action="OPEN_ROOM",
        )
        self.check("boot.open1.failed", first_doc["state"] == "FAILED",
                   f"实际 state={first_doc['state']!r}，detail={first_doc.get('detail')!r}")
        self.check("boot.open1.failure_code", first_doc["failure"] == "EXECUTION_FAILED",
                   f"实际 failure={first_doc['failure']!r}")
        self.check("boot.open1.detail", isinstance(first_doc["detail"], str) and bool(first_doc["detail"]),
                   f"实际 detail={first_doc['detail']!r}")

        after = self.wait_status(
            "boot.after_open1",
            lambda doc: doc["problem"] is not None and doc["room"] is None,
            STATUS_WAIT_TIMEOUT,
        )
        self.check("boot.after_open1.ready", after["state"] == "READY",
                   f"实际 state={after['state']!r}")
        self.check("boot.after_open1.room_null", after["room"] is None,
                   f"实际 room={after['room']!r}")
        problem = after["problem"]
        self.check("boot.after_open1.problem", isinstance(problem, dict),
                   f"实际 problem={problem!r}")
        self.check("boot.after_open1.problem_kind", problem.get("kind") == "ROOM_OPEN",
                   f"实际 kind={problem.get('kind')!r}")
        self.check("boot.after_open1.problem_message",
                   isinstance(problem.get("message"), str) and bool(problem["message"]),
                   f"实际 message={problem.get('message')!r}")
        self.check("boot.after_open1.app_id", after["host"]["applicationId"] == self.app_id,
                   f"期望 {self.app_id}，实际 {after['host']['applicationId']}")
        boot_port = self._collect_game_port_evidence("boot.game_port")
        self.check("boot.game_port_tcp_closed", not boot_port["tcpConnected"],
                   f"未加载引擎时 TCP 不应可连接：{boot_port['tcpProbes']}")
        self.check("boot.game_port_udp_released", boot_port["udpReleasedEvidence"],
                   f"未加载引擎时 UDP 不应被占用：{boot_port['netstat']} / {boot_port['binds']}")

        alive = self.read_status("boot.web_alive_after_failure")
        self.check("boot.web_alive_after_failure.ready", alive["state"] == "READY",
                   f"实际 state={alive['state']!r}")

        second_host = self.host_context(after)
        second_body = self.action_body(second_host)
        second_id = self.submit("boot.open2.submit", OPEN_PATH, "boot-open-2", second_body)
        self.check("boot.open2.new_operation", second_id["sequence"] != first_id["sequence"],
                   f"第二次 open 复用了操作编号 {first_id}")
        second_doc = self.poll_operation(
            self.app_id, second_id["sequence"], "boot.open2.operation",
            OPEN_OPERATION_TIMEOUT, expected_action="OPEN_ROOM",
        )
        self.check("boot.open2.failed", second_doc["state"] == "FAILED",
                   f"实际 state={second_doc['state']!r}，detail={second_doc.get('detail')!r}")

        after2 = self.read_status("boot.after_open2")
        self.check("boot.after_open2.ready", after2["state"] == "READY",
                   f"实际 state={after2['state']!r}")
        self.check("boot.after_open2.problem", isinstance(after2["problem"], dict),
                   f"实际 problem={after2['problem']!r}")
        self.check("boot.after_open2.app_id", after2["host"]["applicationId"] == self.app_id,
                   f"期望 {self.app_id}，实际 {after2['host']['applicationId']}")
        self.check("boot.after_open2.room_null", after2["room"] is None,
                   f"实际 room={after2['room']!r}")

    # ---------------------------------------------------------------- official

    def official_suite(self):
        before = self.read_status("official.before_open")
        self.check("official.before_open.room_null", before["room"] is None,
                   f"实际 room={before['room']!r}")
        host0 = self.host_context(before)

        open1_key = "official-open-1"
        open1_body = self.action_body(host0)
        open1_id = self.submit("official.open1.submit", OPEN_PATH, open1_key, open1_body)
        open1_doc = self.poll_operation(
            self.app_id, open1_id["sequence"], "official.open1.operation",
            OPEN_OPERATION_TIMEOUT, expected_action="OPEN_ROOM",
        )
        self.check("official.open1.completed", open1_doc["state"] == "COMPLETED",
                   f"实际 state={open1_doc['state']!r}，failure={open1_doc.get('failure')!r}，"
                   f"detail={open1_doc.get('detail')!r}")
        self.check("official.open1.failure_null", open1_doc["failure"] is None,
                   f"实际 failure={open1_doc['failure']!r}")

        open1_status = self.wait_status(
            "official.open1.room",
            lambda doc: doc["room"] is not None and doc["room"]["state"] == "LOBBY",
            STATUS_WAIT_TIMEOUT,
        )
        self.check("official.open1.revision_advanced",
                   open1_status["host"]["revision"] > host0["revision"],
                   f"open 前 {host0['revision']}，open 后 {open1_status['host']['revision']}")
        self.check("official.open1.app_id", open1_status["host"]["applicationId"] == self.app_id,
                   f"期望 {self.app_id}，实际 {open1_status['host']['applicationId']}")
        self.check("official.open1.problem_null", open1_status["problem"] is None,
                   f"实际 problem={open1_status['problem']!r}")
        room = open1_status["room"]
        self.check("official.open1.room_state", room["state"] == "LOBBY",
                   f"实际 room.state={room['state']!r}")
        self.check("official.open1.players", isinstance(room["players"], list),
                   f"实际 players 类型={type(room['players']).__name__}")
        open1_port = self._wait_game_port_bound("official.open1.game_port", 15.0)
        self.check("official.open1.game_port_tcp", open1_port["tcpConnected"],
                   f"官方引擎 TCP 未可连接：{open1_port['tcpProbes']}；netstat={open1_port['netstat']}")
        self.check("official.open1.game_port_udp", open1_port["udpBoundEvidence"],
                   f"官方引擎 UDP 无绑定证据：{open1_port['netstat']} / {open1_port['binds']}")
        host1 = self.host_context(open1_status)

        repeat_id = self.submit("official.open1.repeat", OPEN_PATH, open1_key, open1_body)
        self.check("official.open1.repeat_same_id", repeat_id == open1_id,
                   f"原 {open1_id}，重复 {repeat_id}")
        repeat_doc = self.fetch_operation(
            self.app_id, repeat_id["sequence"], "official.open1.repeat.operation", evidence=True)
        self.check("official.open1.repeat_completed", repeat_doc["state"] == "COMPLETED",
                   f"实际 state={repeat_doc['state']!r}")

        close1_body = self.action_body(host1)
        close1_id = self.submit("official.close1.submit", CLOSE_PATH, "official-close-1", close1_body)
        close1_doc = self.poll_operation(
            self.app_id, close1_id["sequence"], "official.close1.operation",
            CLOSE_OPERATION_TIMEOUT, expected_action="CLOSE_ROOM",
        )
        self.check("official.close1.completed", close1_doc["state"] == "COMPLETED",
                   f"实际 state={close1_doc['state']!r}，failure={close1_doc.get('failure')!r}")

        close1_status = self.wait_status(
            "official.close1.room_absent", lambda doc: doc["room"] is None, STATUS_WAIT_TIMEOUT)
        self.check("official.close1.revision_advanced",
                   close1_status["host"]["revision"] > host1["revision"],
                   f"close 前 {host1['revision']}，close 后 {close1_status['host']['revision']}")
        self.check("official.close1.app_id", close1_status["host"]["applicationId"] == self.app_id,
                   f"期望 {self.app_id}，实际 {close1_status['host']['applicationId']}")
        self.check("official.close1.problem_null", close1_status["problem"] is None,
                   f"实际 problem={close1_status['problem']!r}")
        close1_port = self._wait_game_port_free_evidence("official.close1.game_port", 15.0)
        self.check("official.close1.game_port_tcp_closed", not close1_port["tcpConnected"],
                   f"关房后 TCP 仍可连接：{close1_port['tcpProbes']}")
        self.check("official.close1.game_port_udp_released", close1_port["udpReleasedEvidence"],
                   f"关房后 UDP 仍被占用：{close1_port['netstat']} / {close1_port['binds']}")

        after_close = self.read_status("official.after_close.web_alive")
        self.check("official.after_close.ready", after_close["state"] == "READY",
                   f"实际 state={after_close['state']!r}")
        self.check("official.after_close.room_null", after_close["room"] is None,
                   f"实际 room={after_close['room']!r}")
        host2 = self.host_context(after_close)

        stale_body = self.action_body(host1)
        stale = self.submit("official.stale_host", OPEN_PATH, "official-stale-host",
                            stale_body, expect=409)
        self.check("official.stale_host_409", stale.get("error") == "STALE_CONTEXT",
                   f"实际 error={stale.get('error')!r}")

        open2_body = self.action_body(host2)
        open2_id = self.submit("official.open2.submit", OPEN_PATH, "official-open-2", open2_body)
        open2_doc = self.poll_operation(
            self.app_id, open2_id["sequence"], "official.open2.operation",
            OPEN_OPERATION_TIMEOUT, expected_action="OPEN_ROOM",
        )
        self.check("official.open2.completed", open2_doc["state"] == "COMPLETED",
                   f"实际 state={open2_doc['state']!r}，failure={open2_doc.get('failure')!r}")
        open2_status = self.wait_status(
            "official.open2.room",
            lambda doc: doc["room"] is not None and doc["room"]["state"] == "LOBBY",
            STATUS_WAIT_TIMEOUT,
        )
        self.check("official.open2.revision_advanced",
                   open2_status["host"]["revision"] > host2["revision"],
                   f"open2 前 {host2['revision']}，open2 后 {open2_status['host']['revision']}")
        self.check("official.open2.app_id", open2_status["host"]["applicationId"] == self.app_id,
                   f"期望 {self.app_id}，实际 {open2_status['host']['applicationId']}")
        open2_port = self._wait_game_port_bound("official.open2.game_port", 15.0)
        self.check("official.open2.game_port_tcp", open2_port["tcpConnected"],
                   f"第二次开房后 TCP 未可连接：{open2_port['tcpProbes']}；netstat={open2_port['netstat']}")
        self.check("official.open2.game_port_udp", open2_port["udpBoundEvidence"],
                   f"第二次开房后 UDP 无绑定证据：{open2_port['netstat']} / {open2_port['binds']}")
        host3 = self.host_context(open2_status)

        close2_body = self.action_body(host3)
        close2_id = self.submit("official.close2.submit", CLOSE_PATH, "official-close-2", close2_body)
        close2_doc = self.poll_operation(
            self.app_id, close2_id["sequence"], "official.close2.operation",
            CLOSE_OPERATION_TIMEOUT, expected_action="CLOSE_ROOM",
        )
        self.check("official.close2.completed", close2_doc["state"] == "COMPLETED",
                   f"实际 state={close2_doc['state']!r}，failure={close2_doc.get('failure')!r}")
        close2_status = self.wait_status(
            "official.close2.room_absent", lambda doc: doc["room"] is None, STATUS_WAIT_TIMEOUT)
        self.check("official.close2.revision_advanced",
                   close2_status["host"]["revision"] > host3["revision"],
                   f"close2 前 {host3['revision']}，close2 后 {close2_status['host']['revision']}")
        self.check("official.final_app_id", close2_status["host"]["applicationId"] == self.app_id,
                   f"期望 {self.app_id}，实际 {close2_status['host']['applicationId']}")
        close2_port = self._wait_game_port_free_evidence("official.close2.game_port", 15.0)
        self.check("official.close2.game_port_tcp_closed", not close2_port["tcpConnected"],
                   f"第二次关房后 TCP 仍可连接：{close2_port['tcpProbes']}")
        self.check("official.close2.game_port_udp_released", close2_port["udpReleasedEvidence"],
                   f"第二次关房后 UDP 仍被占用：{close2_port['netstat']} / {close2_port['binds']}")

        final = self.read_status("official.final_web_alive")
        self.check("official.final_ready", final["state"] == "READY",
                   f"实际 state={final['state']!r}")
        self.check("official.final_room_null", final["room"] is None,
                   f"实际 room={final['room']!r}")

    def _local_ipv4_addresses(self):
        addresses = []
        try:
            for address in socket.gethostbyname_ex(socket.gethostname())[2]:
                if address not in addresses:
                    addresses.append(address)
        except OSError:
            pass
        return addresses

    def _tcp_probe(self, host, port, timeout=1.5):
        """真实 TCP 连接；成功即证明该地址上的监听 socket 正在 accept。"""
        started = time.monotonic()
        try:
            with socket.create_connection((host, port), timeout=timeout) as sock:
                sock.settimeout(min(0.5, timeout))
                initial = b""
                try:
                    initial = sock.recv(64)
                except socket.timeout:
                    pass
                except OSError:
                    pass
                return {
                    "host": host,
                    "connected": True,
                    "initialBytes": len(initial),
                    "initialHex": initial[:32].hex(),
                    "elapsedMs": int((time.monotonic() - started) * 1000),
                }
        except OSError as error:
            return {
                "host": host,
                "connected": False,
                "error": f"{type(error).__name__}: {error}",
                "elapsedMs": int((time.monotonic() - started) * 1000),
            }

    def _bind_probe(self, host, port, kind, *, exclusive=False, reuse=False, v6only=None):
        """记录绑定结果；只作为证据，不单独承担“已监听”的判定。"""
        family = socket.AF_INET6 if ":" in host else socket.AF_INET
        try:
            with socket.socket(family, kind) as sock:
                if family == socket.AF_INET6 and v6only is not None:
                    sock.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1 if v6only else 0)
                if exclusive and os.name == "nt":
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
                if reuse:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                sock.bind((host, port))
                return {"host": host, "ok": True}
        except OSError as error:
            return {"host": host, "ok": False,
                    "error": f"{getattr(error, 'winerror', '')}: {error}"}

    def _netstat_for_port(self, port):
        lines = []
        errors = []
        for protocol in ("tcp", "udp"):
            try:
                completed = subprocess.run(
                    ["netstat", "-ano", "-p", protocol],
                    capture_output=True, timeout=15,
                )
                encoding = "mbcs" if os.name == "nt" else "utf-8"
                text = completed.stdout.decode(encoding, "replace")
                matched = [line.strip() for line in text.splitlines() if f":{port}" in line]
                lines.extend(f"{protocol}: {line}" for line in matched)
                if completed.returncode != 0:
                    errors.append(f"{protocol} returncode={completed.returncode}")
            except (OSError, subprocess.TimeoutExpired) as error:
                errors.append(f"{protocol}: {type(error).__name__}: {error}")
        return {"lines": lines, "errors": errors}

    def _collect_game_port_evidence(self, label):
        """TCP 用真实连接，UDP 用 netstat + 绑定结果分别留证，避免 JVM 双栈误判。"""
        hosts = ["127.0.0.1", "::1"]
        for address in self._local_ipv4_addresses():
            if address not in hosts:
                hosts.append(address)
        tcp_probes = [self._tcp_probe(host, self.game_port) for host in hosts]
        binds = {
            "tcp_ipv4_exclusive": self._bind_probe(
                "0.0.0.0", self.game_port, socket.SOCK_STREAM, exclusive=True),
            "tcp_ipv4_reuse": self._bind_probe(
                "0.0.0.0", self.game_port, socket.SOCK_STREAM, reuse=True),
            "tcp_ipv6_exclusive": self._bind_probe(
                "::", self.game_port, socket.SOCK_STREAM, v6only=True),
            "tcp_ipv6_reuse": self._bind_probe(
                "::", self.game_port, socket.SOCK_STREAM, reuse=True, v6only=False),
            "udp_ipv4_exclusive": self._bind_probe(
                "0.0.0.0", self.game_port, socket.SOCK_DGRAM, exclusive=True),
            "udp_ipv4_reuse": self._bind_probe(
                "0.0.0.0", self.game_port, socket.SOCK_DGRAM, reuse=True),
            "udp_ipv6_exclusive": self._bind_probe(
                "::", self.game_port, socket.SOCK_DGRAM, v6only=True),
            "udp_ipv6_reuse": self._bind_probe(
                "::", self.game_port, socket.SOCK_DGRAM, reuse=True, v6only=False),
        }
        netstat = self._netstat_for_port(self.game_port)
        udp_lines = [line for line in netstat["lines"] if line.startswith("udp:")]
        tcp_lines = [line for line in netstat["lines"] if line.startswith("tcp:")]
        tcp_connected = any(probe["connected"] for probe in tcp_probes)
        # netstat 是 UDP 的主要证据；IPv4 独占绑定失败也说明已有 UDP socket。
        udp_bound = bool(udp_lines) or not binds["udp_ipv4_exclusive"]["ok"]
        udp_released = not udp_lines and binds["udp_ipv4_exclusive"]["ok"]
        evidence = {
            "label": label,
            "port": self.game_port,
            "tcpProbes": tcp_probes,
            "binds": binds,
            "netstat": netstat,
            "tcpConnected": tcp_connected,
            "tcpNetstatLines": tcp_lines,
            "udpNetstatLines": udp_lines,
            "udpBoundEvidence": udp_bound,
            "udpReleasedEvidence": udp_released,
        }
        self.report["port_evidence"][label] = evidence
        return evidence

    def _wait_game_port_bound(self, label, timeout):
        deadline = time.monotonic() + timeout
        hosts = ["127.0.0.1", "::1"]
        for address in self._local_ipv4_addresses():
            if address not in hosts:
                hosts.append(address)
        while True:
            self._check_budget()
            for host in hosts:
                probe = self._tcp_probe(host, self.game_port, timeout=1.0)
                if probe["connected"]:
                    return self._collect_game_port_evidence(label)
            if time.monotonic() > deadline:
                return self._collect_game_port_evidence(label)
            time.sleep(0.25)

    def _wait_game_port_free_evidence(self, label, timeout):
        deadline = time.monotonic() + timeout
        while True:
            self._check_budget()
            tcp_closed = not any(
                self._tcp_probe(host, self.game_port, timeout=0.8)["connected"]
                for host in ["127.0.0.1", "::1"]
            )
            bindable = (
                _can_bind(self.game_port, socket.SOCK_STREAM, "0.0.0.0")
                and _can_bind(self.game_port, socket.SOCK_DGRAM, "0.0.0.0")
            )
            if tcp_closed and bindable:
                return self._collect_game_port_evidence(label)
            if time.monotonic() > deadline:
                return self._collect_game_port_evidence(label)
            time.sleep(0.25)

    # ---------------------------------------------------------------- 收尾

    def do_shutdown(self):
        if self.proc is None:
            return
        if self.proc.poll() is not None:
            self.note("shutdown.skipped", f"进程已提前退出，exit={self.proc.returncode}")
            return
        try:
            if self.proc.stdin is not None:
                self.proc.stdin.write("shutdown\n")
                self.proc.stdin.flush()
                self.shutdown_sent = True
        except (OSError, ValueError) as error:
            self.note("shutdown.stdin_error", f"{type(error).__name__}: {error}")
        self.add_check("shutdown.stdin_sent", self.shutdown_sent,
                       "通过本进程 stdin 发送 shutdown" if self.shutdown_sent else "无法写入 stdin")

        if self.shutdown_sent:
            try:
                self.proc.wait(timeout=SHUTDOWN_TIMEOUT)
            except subprocess.TimeoutExpired:
                pass
        if self.proc.poll() is None:
            self.forced = True
            self._kill_own_tree()

    def _kill_own_tree(self):
        assert self.proc is not None
        if os.name == "nt":
            self.kill_method = "taskkill /PID <own pid> /T /F"
            try:
                subprocess.run(
                    ["taskkill", "/PID", str(self.proc.pid), "/T", "/F"],
                    capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=30,
                )
            except (OSError, subprocess.TimeoutExpired) as error:
                self.note("cleanup.taskkill_error", f"{type(error).__name__}: {error}")
        else:
            self.kill_method = "killpg(own process group)"
            try:
                os.killpg(os.getpgid(self.proc.pid), 9)
            except OSError as error:
                self.note("cleanup.killpg_error", f"{type(error).__name__}: {error}")
                try:
                    self.proc.kill()
                except OSError:
                    pass
        try:
            self.proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.note("cleanup.still_alive", f"pid={self.proc.pid} 仍未退出")

    def _check_ports_rebindable(self):
        if self.proc is not None and self.proc.poll() is None:
            self.add_check("shutdown.process_exited", False, "进程仍存活，无法检查端口释放")
            return
        http_ok = self._wait_bindable(
            self.http_port, socket.SOCK_STREAM, "127.0.0.1", 15.0, reuse=True)
        self.add_check("shutdown.http_port_rebindable", http_ok,
                       f"127.0.0.1:{self.http_port}")
        game_tcp_ok = self._wait_bindable(
            self.game_port, socket.SOCK_STREAM, "0.0.0.0", 15.0, reuse=True)
        self.add_check("shutdown.game_tcp_port_rebindable", game_tcp_ok,
                       f"0.0.0.0:{self.game_port} TCP")
        game_udp_ok = self._wait_bindable(
            self.game_port, socket.SOCK_DGRAM, "0.0.0.0", 15.0, reuse=True)
        self.add_check("shutdown.game_udp_port_rebindable", game_udp_ok,
                       f"0.0.0.0:{self.game_port} UDP")

    def _wait_bindable(self, port, kind, host, timeout, reuse=False):
        deadline = time.monotonic() + timeout
        while True:
            bindable = _can_rebind(port, kind, host) if reuse else _can_bind(port, kind, host)
            if bindable:
                return True
            if time.monotonic() > deadline:
                return False
            time.sleep(0.25)

    def _scrub_token_file(self):
        path = self.home / "config" / "web.properties"
        try:
            if not path.is_file():
                return
            text = path.read_text(encoding="utf-8")
            if self.token in text:
                path.write_bytes(text.replace(self.token, "<redacted>").encode("utf-8"))
                self.note("token_file_scrubbed", str(path))
        except OSError as error:
            self.note("token_file_scrub_failed", f"{type(error).__name__}: {error}")

    def finish(self, failure):
        if failure is not None:
            self.report["failure"] = self.guard.sanitize(
                f"{type(failure).__name__}: {failure}")
            self.add_check("experiment.no_failure", False, str(failure))
            self.note("failure.traceback", "".join(
                traceback.format_exception(type(failure), failure, failure.__traceback__))[-4000:])
        else:
            self.add_check("experiment.no_failure", True, "")

        try:
            self.do_shutdown()
        except Exception as error:
            self.note("shutdown.error", f"{type(error).__name__}: {error}")
            if self.proc is not None and self.proc.poll() is None:
                self.forced = True
                self._kill_own_tree()

        if self.proc is not None:
            try:
                exit_code = self.proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                exit_code = None
            self.report["process"]["exitCode"] = exit_code
            self.report["process"]["forced"] = self.forced
            self.report["process"]["killMethod"] = self.kill_method
            self.add_check("shutdown.exit_zero", exit_code == 0, f"exit={exit_code}")
            self._check_ports_rebindable()
            self.add_check("shutdown.no_forced_kill", not self.forced,
                           self.kill_method or "未强制终止")
        else:
            self.add_check("process.started", False, "进程未启动")

        if self.proc is not None and self.proc.stdin is not None:
            try:
                self.proc.stdin.close()
            except (OSError, ValueError):
                pass
        if self.reader_thread is not None:
            self.reader_thread.join(timeout=5)

        self._scrub_token_file()

        passed = (
            failure is None
            and bool(self.checks)
            and all(item["ok"] for item in self.checks)
            and not self.forced
        )
        self.report["passed"] = passed
        self.report["forced"] = self.forced
        self.report["secret_exposed"] = self.guard.exposed
        self.report["checks"] = self.checks
        self.report["notes"] = self.notes
        self.report["http"]["exchanges"] = self.exchange_count
        self.report["summary"] = {
            "checks": len(self.checks),
            "passedChecks": sum(1 for item in self.checks if item["ok"]),
            "failedChecks": sum(1 for item in self.checks if not item["ok"]),
            "httpExchanges": self.exchange_count,
        }
        self.report["log_tail"] = self._log_tail()
        self.report["finishedAt"] = _now_iso()
        self._write_report()

    def _write_report(self):
        clean = self.guard.sanitize_tree(self.report)
        clean["secret_exposed"] = self.guard.exposed
        clean["forced"] = self.forced
        clean["passed"] = bool(self.report.get("passed"))
        self.report_path.write_text(
            json.dumps(clean, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        if self.evidence_file is not None:
            try:
                self.evidence_file.close()
            except OSError:
                pass
            self.evidence_file = None


def build_parser():
    parser = argparse.ArgumentParser(
        description="TServer Web 管理面独立黑盒实验（不连接现有开发服）。")
    parser.add_argument("--installation", type=Path, required=True,
                        help="已安装 tserver 目录（含 lib/ 与 plugins/）")
    parser.add_argument("--java", type=Path, required=True,
                        help="java 可执行文件（或 PATH 中的命令名）")
    parser.add_argument("--http-port", type=int, default=0,
                        help="Web 端口；0 表示自动选空闲端口，禁止 5124")
    parser.add_argument("--game-port", type=int, default=0,
                        help="官方游戏 TCP/UDP 端口；0 表示自动选空闲端口，禁止 5123")
    parser.add_argument("--scenario", choices=("boot", "official"), required=True,
                        help="boot=不加载引擎；official=真实无头官方引擎")
    parser.add_argument("--engine-dir", type=Path, default=None,
                        help="official115 目录；official 场景必需")
    return parser


def _configure_stdio():
    """脚本统一按 UTF-8 输出；报告和证据文件本身始终显式 UTF-8。"""
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except (AttributeError, ValueError):
            pass


def main(argv=None):
    _configure_stdio()
    parser = build_parser()
    args = parser.parse_args(argv)
    probe = Probe(args)
    failure = None
    try:
        probe.prepare()
        probe.start()
        probe.wait_ready()
        probe.common_suite()
        if args.scenario == "boot":
            probe.boot_suite()
        else:
            probe.official_suite()
    except BaseException as error:  # 包括 KeyboardInterrupt；收尾仍需执行
        failure = error
    probe.finish(failure)

    status = "通过" if probe.report.get("passed") else "失败"
    print(f"实验{status}；scenario={args.scenario}；报告={probe.report_path}", flush=True)
    if probe.report.get("failure"):
        print(f"失败原因：{probe.report['failure']}", flush=True)
    print("契约待对齐点：", flush=True)
    for item in CONTRACT_POINTS:
        print(f"- {item}", flush=True)
    return 0 if probe.report.get("passed") else 1


if __name__ == "__main__":
    sys.exit(main())
