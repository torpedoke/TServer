#!/usr/bin/env python3
"""SDK-only / real official115 basic-room probe (JDK 21, Python 3.10+).

Uses a frozen release, never Gradle or an existing room home. Defaults to both
vanilla (capacity 13) and the explicit search-withdraw test Mod (capacity 16).
The API level comes from the verified release, not the current checkout.
The official two-player TMX is copied unchanged to a Chinese CUSTOM path.

Example (also accepts --java-home, or JAVA_HOME pointing to JDK 21):
  python scripts/test-basic-room-features.py --install-dir <frozen-tserver> \
      --engine-dir <frozen-tserver>/engine/official115 --sdk <published-sdk.jar>

The SDK-only compiler and worker wire protocol follow test-public-capabilities.py;
that runner/source are NOT imported, rewritten, or patched at runtime. The only
plugin classpath is the supplied SDK. PASS is server-side evidence, NOT PC/Android
Mod, map-download, packet, or gameplay-effect acknowledgement. No live-client ACK
is simulated. AI spectating is opt-in because the API has no AI-specific support
flag and this official115 snapshot enumerates AI only in ordinary slots. Enabling
--exercise-ai-spectator makes every spectator step mandatory; failure is not SKIP.
"""
import argparse
import configparser
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import secrets
import shutil
import socket
import stat
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile

from release_common import verify_package

ROOT = Path(__file__).resolve().parents[1]
PLUGIN_ID = "basic-room-features-probe"
CUSTOM_ID = "基础功能探针/官方 双人地图.tmx"
MOD_ROOT = ROOT / "test-mods/tserver-search-withdraw"
MOD_ID = "tserver-search-withdraw"
MAX_JSON = 1024 * 1024
MAX_DOWNLOAD = 16 * 1024 * 1024
JVM_ENV = {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "JAVA_OPTS",
           "CLASSPATH", "JAVA_HOME", "JDK_HOME"}
NOT_COVERED = [
    "PC/Android client ACK, actual client Mod/map transfer and client rendering",
    "Last night's dependency-heavy real custom map (only the unchanged official TMX fixture is used)",
    "Human reconnect/replacement/spectator behavior (members here are engine AI)",
    "Return-to-lobby/rematch and SAVED_GAME (not part of this bounded minimum chain)",
]
AI_SPECTATOR_GAP = (
    "AI spectator roundtrip NOT_COVERED by default: MOVE_PLAYER is not an AI-specific "
    "capability; official115 appendAiSlots enumerates player.c ordinary slots, not the extra "
    "spectator range. A stable observable AI incarnation there is not promised. "
    "--exercise-ai-spectator is a strict opt-in test, never a reject-to-skip fallback."
)


def require(condition, message):
    # Do not use Python assert: python -O must not turn this acceptance probe green.
    if not condition:
        raise AssertionError(message)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def json_bytes(value):
    return (json.dumps(value, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8")


def atomic_bytes(path, value):
    temporary = path.with_name(path.name + ".tmp")
    with temporary.open("wb") as stream:
        stream.write(value)
    os.replace(temporary, path)  # Both paths belong to this newly-created probe home.


def write_json(path, value):
    atomic_bytes(path, json_bytes(value))


def write_properties(path, values):
    def escape(value):
        return str(value).replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")
    atomic_bytes(path, ("\n".join(f"{key}={escape(value)}" for key, value in values.items()) + "\n").encode("utf-8"))


def plain(path):
    attributes = path.lstat()
    require(not path.is_symlink() and not (getattr(attributes, "st_file_attributes", 0) & 0x400),
            f"Symlink/junction/reparse input is not allowed: {path}")
    require(stat.S_ISDIR(attributes.st_mode) or stat.S_ISREG(attributes.st_mode), f"Special file: {path}")


def inventory(root):
    plain(root)
    result = {}
    for path in sorted(root.rglob("*")):
        plain(path)
        require(path.resolve().is_relative_to(root.resolve()), f"Path escaped root: {path}")
        if path.is_file():
            result[path.relative_to(root).as_posix()] = {"bytes": path.stat().st_size, "sha256": sha256(path)}
    return result


def clean_environment():
    # Blanket removal covers SHARED_HOME, ENGINE_WORKER, PARENT_*, LOG_FILE,
    # DEPLOYMENT, COORDINATOR, ONCE and future TSERVER_* switches, not just today’s list.
    return {key: value for key, value in os.environ.items()
            if not key.upper().startswith("TSERVER_") and key.upper() not in JVM_ENV}


def verify_inputs(args, run):
    install = args.install_dir.resolve(strict=True)
    engine = (args.engine_dir or install / "engine/official115").resolve(strict=True)
    sdk = args.sdk.resolve(strict=True)
    require(not run.is_relative_to(install) and not install.is_relative_to(run), "Evidence overlaps installation")
    require(not run.is_relative_to(engine) and not engine.is_relative_to(run), "Evidence overlaps engine")
    # Refuse an unmarked online/installDist room: all executable inputs must match
    # the explicit frozen release. Never copy its config, plugins, maps or mods.
    manifest_path = install / "release-manifest.json"
    verified = verify_package(install)
    release = json.loads(manifest_path.read_text(encoding="utf-8"))
    api_level = verified["apiLevel"]["current"]
    require(type(api_level) is int and api_level > 0, "Frozen release must declare a positive integer API level")
    frozen = {}
    for item in release["files"]:
        relative = PurePosixPath(item["path"])
        require(not relative.is_absolute() and ".." not in relative.parts and "\\" not in item["path"],
                "Unsafe release manifest path")
        require(item["path"] not in frozen, "Duplicate release manifest entry")
        frozen[item["path"]] = {"bytes": item["bytes"], "sha256": item["sha256"]}
    libraries, engine_files = inventory(install / "lib"), inventory(engine)
    require(libraries == {p[4:]: v for p, v in frozen.items() if p.startswith("lib/")},
            "Installation lib inventory/hash does not match frozen release")
    prefix = "engine/official115/"
    require(engine_files == {p[len(prefix):]: v for p, v in frozen.items() if p.startswith(prefix)},
            "Engine inventory/hash does not match this frozen release; do not use an old room")
    require("game-lib.jar" in engine_files and any(p.startswith("assets/maps/skirmish/") for p in engine_files),
            "Official engine and loose skirmish assets are required")
    api_jar = install / release["abi"]["serverApiJar"]
    require(api_jar.resolve().is_relative_to(install / "lib"), "Invalid release API jar path")
    with zipfile.ZipFile(sdk) as distributed, zipfile.ZipFile(api_jar) as installed:
        sdk_api = {n: distributed.read(n) for n in distributed.namelist() if n.startswith("tserver/api/") and n.endswith(".class")}
        host_api = {n: installed.read(n) for n in installed.namelist() if n.startswith("tserver/api/") and n.endswith(".class")}
        require(sdk_api and sdk_api == host_api, "SDK public classes differ from the frozen server API")
    map_root = engine / "assets/maps/skirmish"
    choices = sorted(p for p in map_root.rglob("*.tmx") if re.search(r"\[(?:[^\]]*;)?p2\]", p.name, re.I))
    preferred = map_root / "[p2]Small_Island (2p).tmx"
    source = (map_root / args.official_map) if args.official_map else (preferred if preferred in choices else next(iter(choices), None))
    require(source is not None, "Frozen engine contains no official [p2] loose TMX")
    source = source.resolve(strict=True)
    require(source.is_relative_to(map_root) and source in choices, "--official-map must name a frozen official [p2] TMX")
    fixture = {"source": str(source), "sourceSha256": sha256(source), "bytes": source.stat().st_size,
               "skirmishId": "maps/skirmish/" + source.relative_to(map_root).as_posix(),
               "customId": CUSTOM_ID, "copiedWithoutModification": True}
    require(fixture["sourceSha256"] == engine_files[source.relative_to(engine).as_posix()]["sha256"], "Fixture changed")
    write_json(run / "input-provenance.json", {
        "install": str(install), "engine": str(engine), "releaseManifestSha256": sha256(manifest_path),
        "releaseSource": release.get("source"), "apiLevel": release["apiLevel"],
        "installedJars": libraries, "engineFiles": engine_files, "fixture": fixture,
        "sdkApiClassCount": len(sdk_api), "sdkPublicClassesEqualFrozenApi": True,
    })
    return install, engine, sdk, fixture, api_level


def build_probe(args, install, sdk, run, api_level):
    home = args.java_home or (Path(os.environ["JAVA_HOME"]) if os.getenv("JAVA_HOME") else None)
    if home is None:
        compiler = shutil.which("javac")
        require(compiler is not None, "Set --java-home (or --jdk21) / JAVA_HOME to JDK21")
        home = Path(compiler).resolve().parent.parent
    java_bin = home.resolve(strict=True) / "bin"
    suffix = ".exe" if os.name == "nt" else ""
    java, javac = java_bin / ("java" + suffix), java_bin / ("javac" + suffix)
    versions = {}
    for tool in (java, javac):
        completed = subprocess.run([str(tool), "-version"], cwd=run, env=clean_environment(),
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=10, check=True)
        version = completed.stdout.decode("utf-8", errors="replace").strip()
        require(re.search(r'(?:version\s+"|javac\s+)21(?:[.\s"+\-]|$)', version), f"JDK21 required: {version}")
        versions[tool.stem] = version
    source = ROOT / "scripts/probes/BasicRoomFeaturesProbe.java"
    classes, empty_sourcepath = run / "probe-classes", run / "empty-sourcepath"
    classes.mkdir()
    empty_sourcepath.mkdir()
    command = [str(javac), "-J-Dfile.encoding=UTF-8", "-J-Dstdout.encoding=UTF-8", "-J-Dstderr.encoding=UTF-8",
               "--release", "21", "-encoding", "UTF-8", "-proc:none", "-implicit:none",
               "-sourcepath", str(empty_sourcepath), "-classpath", str(sdk), "-d", str(classes), str(source)]
    completed = subprocess.run(command, cwd=run, env=clean_environment(), stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, timeout=40)
    (run / "javac.log").write_bytes(completed.stdout)
    require(completed.returncode == 0, f"SDK-only javac failed: {run / 'javac.log'}")
    descriptor = (f"id={PLUGIN_ID}\nname=SDK basic room features probe\nversion=1\nauthor=TServer tests\n"
                  f"api-version={api_level}\nmain=example.probe.BasicRoomFeaturesProbe\nlifecycle=room\n"
                  "host-capabilities.required=core.room.automation,core.room.view,core.gameplay\n")
    jar = run / "basic-room-features-probe.jar"
    with zipfile.ZipFile(jar, "w", zipfile.ZIP_DEFLATED) as output:
        for path in sorted(classes.rglob("*.class")):
            name = path.relative_to(classes).as_posix()
            require(name.startswith("example/probe/BasicRoomFeaturesProbe"), f"Unexpected compiled class: {name}")
            output.write(path, name)
        output.writestr("tserver-plugin.properties", descriptor.encode("utf-8"))
    with zipfile.ZipFile(jar) as packaged:
        names = packaged.namelist()
        require("example/probe/BasicRoomFeaturesProbe.class" in names, "Missing probe main class")
        require(all(n == "tserver-plugin.properties" or n.startswith("example/probe/BasicRoomFeaturesProbe") for n in names),
                "Probe jar must not embed SDK/Kotlin/host/engine classes")
    write_json(run / "sdk-provenance.json", {
        "jdk": str(java_bin.parent), "versions": versions, "sdk": str(sdk), "sdkSha256": sha256(sdk),
        "source": str(source), "sourceSha256": sha256(source), "runnerSha256": sha256(Path(__file__)),
        "pluginJar": str(jar), "pluginSha256": sha256(jar), "pluginEntries": names,
        "compileClasspath": [str(sdk)], "javacCommand": command, "install": str(install), "apiLevel": api_level,
    })
    return java, jar


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise AssertionError("Probe HTTP must not redirect away from its local worker")


HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


def remaining(deadline, maximum=4):
    value = deadline - time.monotonic()
    require(value > 0, "Case deadline expired")
    return min(maximum, value)


def request_bytes(port, path, deadline, data=None, headers=None, limit=MAX_JSON):
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data, headers=headers or {})
    with HTTP.open(req, timeout=remaining(deadline)) as response:
        chunks, count = [], 0
        while True:
            remaining(deadline)
            chunk = response.read(min(65536, limit + 1 - count))
            if not chunk:
                break
            chunks.append(chunk)
            count += len(chunk)
            require(count <= limit, "HTTP body exceeds bounded probe limit")
        return response.status, dict(response.headers.items()), b"".join(chunks)


def get_json(port, path, deadline):
    status, _, body = request_bytes(port, path, deadline)
    require(status == 200, f"Unexpected HTTP {status}: {path}")
    return json.loads(body.decode("utf-8"))


def rpc(port, token, target, operation, deadline):
    body = json_bytes({"version": 1, "requestId": uuid.uuid4().hex, "op": operation, "target": target})
    _, _, result = request_bytes(port, "/v1/rooms", deadline, data=body,
                                  headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
    return json.loads(result.decode("utf-8"))


class ProcessLog:
    """Never persist a token, including one split across pipe reads; readline joins those reads."""
    def __init__(self, path, token):
        self.stream = path.open("wb")
        self.secret = token.encode("ascii")
        self.lock = threading.Lock()
        self.thread = None
        self.phase = "BOOT_LOBBY"
        self.notices = []
        self.error = None

    def mark(self, phase):
        with self.lock:
            self.phase = phase
            self.stream.write(f"\n[PROBE_PHASE] {phase}\n".encode("ascii"))
            self.stream.flush()

    def attach(self, process):
        def pump():
            try:
                for line in iter(process.stdout.readline, b""):
                    line = line.replace(self.secret, b"[REDACTED]")
                    with self.lock:
                        self.stream.write(line)
                        self.stream.flush()
                        low = line.lower()
                        if b"game running without a loaded level" in low or b"error getingameactivity" in low:
                            self.notices.append({"phase": self.phase, "line": line.decode("utf-8", "replace").strip()})
            except Exception as error:
                self.error = type(error).__name__
        self.thread = threading.Thread(target=pump, name="basic-room-log", daemon=True)
        self.thread.start()

    def close(self):
        if self.thread:
            self.thread.join(timeout=2)
            require(not self.thread.is_alive(), "Own process stdout did not close after shutdown")
        self.stream.close()
        require(self.error is None, f"Evidence log pump failed: {self.error}")


def reserved_ports():
    sockets = []
    try:
        for _ in range(3):
            sock = socket.socket()
            sockets.append(sock)
            if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            sock.bind(("0.0.0.0", 0))
        return sockets, [sock.getsockname()[1] for sock in sockets]
    except BaseException:
        for sock in sockets:
            sock.close()
        raise


def guard(process, plugin, deadline):
    remaining(deadline)
    if (plugin / "FAIL.json").exists():
        failure = json.loads((plugin / "FAIL.json").read_text(encoding="utf-8"))
        raise AssertionError(f"SDK probe failed: {failure}")
    require(process.poll() is None, f"Own worker exited early: {process.returncode}")


def wait_until(process, plugin, deadline, description, read):
    while True:
        guard(process, plugin, deadline)
        result = read()
        if result is not None:
            return result
        time.sleep(min(0.15, remaining(deadline)))


def worker_snapshot(process, plugin, control, token, target, capacity, game, deadline, phase):
    def read():
        try:
            response = rpc(control, token, target, "snapshot", deadline)
        except urllib.error.HTTPError:
            raise  # 401/403/wrong worker is never retried as a startup delay.
        except (urllib.error.URLError, ConnectionError, TimeoutError):
            return None
        require(response.get("status") == "VALUE", f"Control snapshot rejected: {response}")
        value = response.get("value") or {}
        if value.get("ready") is not True:
            return None
        require(all(value.get(k) == v for k, v in target.items()), "Authenticated snapshot names another room")
        require(value.get("endpoint", {}).get("host") == "127.0.0.1" and value["endpoint"].get("port") == game,
                "Worker endpoint differs from own random game port")
        require(value.get("configuredCapacity") == value.get("engineCapacity") == value.get("limit") == capacity,
                f"Capacity mismatch: {value}")
        require(value.get("phase") == phase, f"Unexpected worker phase (wanted {phase}): {value}")
        if value.get("sampleRemainingNanos", 0) <= 0:
            return None
        return value
    return wait_until(process, plugin, deadline, "worker snapshot", read)


def verify_modsync(process, plugin, home, sync, sync_id, game, expected_files, expected_name, deadline):
    def discover():
        listing = get_json(sync, "/servers", deadline)
        # RWList wraps serverList() in {"code": 0, "data": {...}}. The room
        # manifest is a different, unwrapped /api/v1 contract; do not unwrap it.
        write_json(home / "servers.json", listing)  # Preserve the real reply even if validation fails.
        require(isinstance(listing, dict) and type(listing.get("code")) is int and listing["code"] == 0,
                "Malformed real /servers envelope: expected code=0")
        payload = listing.get("data")
        require(isinstance(payload, dict), "Malformed real /servers reply: expected data object")
        entries = payload.get("list")
        require(isinstance(entries, list), "Malformed real /servers reply: expected data.list array")
        require(type(payload.get("total")) is int and payload["total"] == len(entries),
                "ModSync data.total differs from data.list length")
        if not entries:
            return None
        require(len(entries) == 1, "Isolated ModSync must publish exactly one room")
        entry = entries[0]
        require(isinstance(entry, dict), "Malformed ModSync data.list member")
        require(entry.get("server_id") == sync_id and entry.get("ip") == f"127.0.0.1:{game}",
                "ModSync /servers identity does not belong to this worker")
        require(entry.get("available") == "1", "ModSync room reports unavailable")
        # The key is derived from the actual list response, not guessed from the control target.
        room_key = "sid:" + entry["server_id"]
        return listing, room_key
    listing, room_key = wait_until(process, plugin, deadline, "ModSync /servers", discover)
    path = "/api/v1/rooms/" + urllib.parse.quote(room_key, safe="")

    def ready():
        manifest = get_json(sync, path, deadline)
        require(manifest.get("status") in ("ready", "preparing"), f"Bad ModSync manifest: {manifest}")
        return manifest if manifest["status"] == "ready" else None
    manifest = wait_until(process, plugin, deadline, "ready ModSync manifest", ready)
    mods = manifest.get("mods")
    require(isinstance(mods, list), "Manifest mods is not a list")
    require(len(mods) == (1 if expected_files else 0), "Vanilla must have an empty manifest; Mod case exactly its enabled artifact")
    required = json.loads(listing["data"]["list"][0]["required_mod"])
    require(required == ([{"modName": expected_name}] if expected_files else []), "List required_mod differs from enabled fixture")
    downloads = []
    for mod in mods:
        digest, size = mod.get("sha256"), mod.get("size")
        require(mod.get("name") == expected_name, "Manifest artifact name differs from explicit enabled test Mod")
        require(isinstance(digest, str) and re.fullmatch(r"[0-9a-f]{64}", digest), "Invalid artifact SHA256")
        require(type(size) is int and 0 < size <= MAX_DOWNLOAD, "Invalid artifact byte size")
        guard(process, plugin, deadline)
        status, headers, data = request_bytes(sync, "/api/v1/files/" + digest, deadline, limit=size)
        require(status == 200 and len(data) == size, "Downloaded artifact size/status mismatch")
        require(hashlib.sha256(data).hexdigest() == digest, "Downloaded artifact SHA256 mismatch")
        headers = {k.lower(): v for k, v in headers.items()}
        require(headers.get("content-length") == str(size), "Artifact Content-Length mismatch")
        archive = home / ("download-" + digest + ".rwmod")
        archive.write_bytes(data)
        with zipfile.ZipFile(archive) as packaged:
            names = packaged.namelist()
            require(len(names) == len(set(names)) and set(names) == set(expected_files), "ZIP entries differ from the explicit Mod source")
            for info in packaged.infolist():
                name = PurePosixPath(info.filename)
                require(not name.is_absolute() and ".." not in name.parts and "\\" not in info.filename,
                        "Unsafe ZIP entry")
                expected = expected_files[info.filename]
                require(not info.is_dir() and info.file_size == expected["bytes"], "ZIP entry size differs from source")
                require(hashlib.sha256(packaged.read(info)).hexdigest() == expected["sha256"], "ZIP content differs from source")
        last = min(127, size - 1)
        code, range_headers, fragment = request_bytes(sync, "/api/v1/files/" + digest, deadline,
                                                       headers={"Range": f"bytes=0-{last}"}, limit=last + 1)
        range_headers = {k.lower(): v for k, v in range_headers.items()}
        require(code == 206 and range_headers.get("content-range") == f"bytes 0-{last}/{size}" and fragment == data[:last + 1],
                "Real ModSync Range readback mismatch")
        downloads.append({"name": mod["name"], "sha256": digest, "bytes": size, "zipEntries": names,
                          "sourceContentEqual": True, "rangeVerified": True, "archive": str(archive)})
    require(get_json(sync, path, deadline) == manifest, "Manifest changed during validation")
    write_json(home / "servers.json", listing)
    write_json(home / "manifest.json", manifest)
    write_json(home / "modsync-proof.json", {"roomKey": room_key, "status": "VERIFIED", "downloads": downloads,
                                             "clientAcknowledgement": False})
    return manifest, room_key, downloads


def exercise(args, name, capacity, java, install, engine, jar, fixture, run, api_level):
    started = time.monotonic()
    deadline = started + args.case_seconds - 20  # Reserve bounded shutdown time inside the case budget.
    home = run / name
    home.mkdir()
    plugin = home / "plugins" / PLUGIN_ID
    plugin.mkdir(parents=True)
    (home / "config").mkdir()
    (home / "mods").mkdir()
    token = secrets.token_hex(32)  # In memory and the child env only. Not config, argv, or evidence.
    process = log = None
    held = []
    result = {"case": name, "status": "FAIL", "capacity": capacity, "home": str(home), "apiLevel": api_level,
              "notCovered": NOT_COVERED + ([] if args.exercise_ai_spectator else [AI_SPECTATOR_GAP]),
              "clientAcknowledgement": False}
    target = {"cluster": f"isolated-basic-api{api_level}", "server": "local", "instance": uuid.uuid4().hex}
    control = None
    try:
        custom = home / "maps" / CUSTOM_ID
        custom.parent.mkdir(parents=True)
        shutil.copy2(fixture["source"], custom)
        require(sha256(custom) == fixture["sourceSha256"], "CUSTOM copy differs from official source")
        write_json(home / "fixture-provenance.json", {**fixture, "destination": str(custom), "sha256": sha256(custom)})
        expected_files, expected_name = {}, None
        if name == "explicit-mod":
            expected_files = inventory(MOD_ROOT)
            require(sum(item["bytes"] for item in expected_files.values()) <= MAX_DOWNLOAD, "Test Mod exceeds probe byte budget")
            config = configparser.ConfigParser(interpolation=None)
            config.read(MOD_ROOT / "mod-info.txt", encoding="utf-8")
            expected_name = config["mod"]["title"].strip()
            shutil.copytree(MOD_ROOT, home / "mods" / MOD_ID)
            require(inventory(home / "mods" / MOD_ID) == expected_files, "Mod source copy changed")
        write_json(home / "mod-source-provenance.json", {"enabled": [MOD_ID] if expected_files else [],
                                                         "source": str(MOD_ROOT) if expected_files else None,
                                                         "displayName": expected_name, "files": expected_files})
        shutil.copy2(jar, home / "plugins" / jar.name)
        write_properties(plugin / "probe.properties", {
            "case": name, "capacity": capacity, "api.level": api_level,
            "skirmish.id": fixture["skirmishId"], "custom.id": CUSTOM_ID,
            "fixture.sha256": fixture["sourceSha256"], "fixture.path": str(custom),
            "case.nonce": uuid.uuid4().hex, "timeout.seconds": max(20, int(remaining(deadline, args.case_seconds))),
            "ai.spectator": str(args.exercise_ai_spectator).lower(),
        })
        settings = {"room.auto_open": "true", "room.host_policy": "none", "maps.official_enabled": "true",
                    "plugins.required": PLUGIN_ID, "mods.enabled": MOD_ID if expected_files else "",
                    "mods.sync.enabled": "true", "mods.sync.bind": "127.0.0.1", "mods.sync.public_list": "true",
                    "room.return.result_policy": "disabled", "room.return.empty_grace_seconds": "0"}
        settings.update({f"room.spec.writers.{domain}": PLUGIN_ID for domain in ("teams", "settings", "members")})
        write_properties(home / "config/server.properties", settings)
        # Real writable runtime; copy ONLY frozen static engine assets, never an old
        # online home. Empty builtin_mods_enabled prevents inherited/default Mods.
        runtime = home / "engine-runtime"
        runtime.mkdir()
        shutil.copytree(engine / "assets", runtime / "assets", ignore=shutil.ignore_patterns("builtin_mods_enabled"))
        (runtime / "assets/builtin_mods_enabled").mkdir()
        for directory in ("mods", "maps", "replays", "tmp"):
            (runtime / directory).mkdir()
        held, ports = reserved_ports()
        game, control, sync = ports
        sync_id = "basic-" + uuid.uuid4().hex
        envelope = {**target, "spec": "basic-probe", "role": "GAME", "mode": "REDIRECT", "protocol": "official115",
                    "content": name, "capacity": capacity, "controlPort": control, "pools": [],
                    "endpoint": {"host": "127.0.0.1", "port": game}}
        env = clean_environment()
        env.update(TSERVER_HOME=str(home), TSERVER_GAME_DIR=str(engine), TSERVER_ENGINE_WORKER="1",
                   TSERVER_WORKER_TOKEN=token, TSERVER_ROOM_WORKER=json.dumps(envelope),
                   TSERVER_ROOM_PORT=str(game), TSERVER_ROOM_MOD_SYNC_PORT=str(sync),
                   TSERVER_ROOM_PUBLIC_HOST="127.0.0.1", TSERVER_ROOM_SYNC_ID=sync_id,
                   TEMP=str(runtime / "tmp"), TMP=str(runtime / "tmp"), TMPDIR=str(runtime / "tmp"))
        command = [str(java), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                   "-Duser.home=" + str(runtime), "-Djava.io.tmpdir=" + str(runtime / "tmp"),
                   "-cp", str(install / "lib/*"), "tserver.launcher.MainKt"]
        write_json(home / "launch.json", {"command": command, "cwd": str(runtime), "target": target,
                                         "ports": {"game": game, "control": control, "modsync": sync},
                                         "environmentPolicy": "All inherited TSERVER_* and JVM injection options removed",
                                         "directOwnedWorker": True, "tokenPersisted": False})
        log = ProcessLog(home / "process.log", token)
        for sock in held:
            sock.close()
        held = []  # A bind race fails this case; never evict/reuse another listener.
        remaining(deadline)
        process = subprocess.Popen(command, cwd=runtime, env=env, stdin=subprocess.DEVNULL,
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                   creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
        log.attach(process)
        result["workerPid"] = process.pid
        awaiting = plugin / "gate-request.json"
        wait_until(process, plugin, deadline, "SDK lobby chain and start gate", lambda: True if awaiting.is_file() else None)
        gate_request = json.loads(awaiting.read_text(encoding="utf-8"))
        require(gate_request.get("status") == "WAITING_FOR_MANIFEST" and gate_request.get("mapType") == "CUSTOM"
                and gate_request.get("mapId") == CUSTOM_ID and gate_request.get("fixtureSha256") == fixture["sourceSha256"],
                "SDK gate does not identify the final full CUSTOM path/fixture")
        before = worker_snapshot(process, plugin, control, token, target, capacity, game, deadline, "LOBBY")
        write_json(home / "snapshot-before-start.json", before)
        manifest, key, downloads = verify_modsync(process, plugin, home, sync, sync_id, game,
                                                 expected_files, expected_name, deadline)
        guard(process, plugin, deadline)
        # Re-read actual final map handshake and worker phase after ALL downloads.
        require(json.loads(awaiting.read_text(encoding="utf-8")) == gate_request, "Gate changed during ModSync validation")
        worker_snapshot(process, plugin, control, token, target, capacity, game, deadline, "LOBBY")
        proof = json_bytes({"status": "VERIFIED", "caseNonce": gate_request["caseNonce"], "roomKey": key,
                            "manifest": manifest, "downloads": downloads, "customId": CUSTOM_ID,
                            "fixtureSha256": fixture["sourceSha256"], "clientAcknowledgement": False})
        atomic_bytes(plugin / "manifest-proof.json", proof)
        log.mark("START_AND_MATCH")
        write_properties(plugin / "manifest-verified.properties", {
            "case.nonce": gate_request["caseNonce"], "status": "VERIFIED", "room.key": key,
            "custom.id": CUSTOM_ID, "fixture.sha256": fixture["sourceSha256"],
            "proof.sha256": hashlib.sha256(proof).hexdigest(), "mod.count": len(manifest["mods"]),
        })
        passed = plugin / "PASS.json"
        wait_until(process, plugin, deadline, "MATCH READY, units and increasing ticks", lambda: True if passed.is_file() else None)
        public = json.loads(passed.read_text(encoding="utf-8"))
        require(public.get("status") == "PASS" and public.get("mapType") == "CUSTOM" and public.get("mapId") == CUSTOM_ID,
                "Bad SDK final report")
        require(public.get("rosterState") == "READY" and public.get("aiCount") == 2,
                "SDK did not prove two-AI READY roster")
        ticks = public.get("gameTicks", [])
        require(len(ticks) >= 3 and all(type(t) is int for t in ticks) and all(b > a for a, b in zip(ticks, ticks[1:])),
                "SDK did not observe three strictly increasing game ticks")
        slots = public.get("aliveUnitsBySlot", {})
        require(len(slots) == 2 and all(type(v) is int and v > 0 for v in slots.values()), "Missing living units per AI slot")
        snapshot = worker_snapshot(process, plugin, control, token, target, capacity, game, deadline, "IN_MATCH")
        guard(process, plugin, deadline)
        require(sha256(custom) == fixture["sourceSha256"] == sha256(Path(fixture["source"])), "Source/CUSTOM mutated")
        if expected_files:
            require(inventory(MOD_ROOT) == expected_files, "Explicit Mod source changed during run")
        write_json(home / "snapshot.json", snapshot)
        require(not any(n["phase"] == "START_AND_MATCH" for n in log.notices), "Loaded-level error during start/match (not shutdown)")
        result.update(status="PASS", sdkReport=public, manifestStatus=manifest["status"], roomKey=key,
                      modArtifacts=downloads, ready=True, phase=snapshot["phase"],
                      configuredCapacity=snapshot["configuredCapacity"], engineCapacity=snapshot["engineCapacity"])
    except BaseException as error:
        result["error"] = (type(error).__name__ + ": " + str(error)).replace(token, "[REDACTED]")
        if isinstance(error, (KeyboardInterrupt, SystemExit)):
            result["interrupted"] = True
    finally:
        for sock in held:
            sock.close()
        cleanup = {"authenticatedStop": False, "forced": False}
        if log:
            log.mark("STOP_CLEANUP")
        if process is not None:
            if process.poll() is None:
                try:
                    response = rpc(control, token, target, "stop", time.monotonic() + 3)
                    # Stop is queued and often reports OUTCOME_UNKNOWN initially. Exit
                    # of this Popen handle, not that acknowledgement, proves completion.
                    require(response.get("status") in ("VALUE", "OUTCOME_UNKNOWN"), f"stop rejected: {response}")
                    cleanup["authenticatedStop"] = True
                    process.wait(timeout=10)
                except Exception as error:
                    cleanup["error"] = (type(error).__name__ + ": " + str(error)).replace(token, "[REDACTED]")
            if process.poll() is None:
                cleanup["forced"] = True
                process.terminate()  # Only this Popen child, no PID/port search, no taskkill tree.
                try:
                    process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=3)
            cleanup["exitCode"] = process.returncode
            if process.stdout:
                # The pump normally sees EOF before close; it owns reading until join.
                pass
        if log:
            try:
                log.close()
            except Exception as error:
                cleanup["logError"] = str(error).replace(token, "[REDACTED]")
            result["levelLogNotices"] = log.notices
        if process is not None and process.stdout:
            process.stdout.close()
        finalize_verdict(result, cleanup)
        result["cleanup"] = cleanup
        result["elapsedSeconds"] = round(time.monotonic() - started, 3)
        write_json(home / "result.json", result)
    print(f"{result['status']} {name} capacity={capacity}; evidence={home}", flush=True)
    return result


def finalize_verdict(result, cleanup):
    """Run only after the log pump joins: late evidence must still veto a PASS."""
    if result["status"] != "PASS":
        return  # Cleanup must never promote an earlier failure.
    if any(notice.get("phase") == "START_AND_MATCH" for notice in result.get("levelLogNotices", [])):
        result.update(status="FAIL", error="Loaded-level error during start/match in final drained log")
    elif (not cleanup.get("authenticatedStop") or cleanup.get("forced")
          or cleanup.get("exitCode") != 0 or cleanup.get("logError")):
        result.update(status="FAIL", error="Functional chain passed but own-worker clean authenticated shutdown failed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--install-dir", type=Path, required=True, help="Explicit frozen candidate; never silently select an old package")
    parser.add_argument("--engine-dir", type=Path, help="Frozen loose official115 directory; default <install>/engine/official115")
    parser.add_argument("--sdk", type=Path, default=ROOT / "dist/plugin-api/tserver-plugin-api-0.1.0.jar")
    parser.add_argument("--java-home", "--jdk21", dest="java_home", type=Path)
    parser.add_argument("--official-map", help="Relative [p2] .tmx within engine/assets/maps/skirmish (unchanged copy)")
    parser.add_argument("--output-root", type=Path, default=ROOT / ".testlab/basic-room-features")
    parser.add_argument("--case", choices=("both", "vanilla", "explicit-mod"), default="both")
    parser.add_argument("--case-seconds", type=int, default=150, help="Includes a 20s cleanup reserve; 60..180")
    parser.add_argument("--exercise-ai-spectator", action="store_true", help="Strict opt-in AI Move(null,null)/return test; never skip failures")
    args = parser.parse_args()
    if not 60 <= args.case_seconds <= 180:
        parser.error("--case-seconds must be 60..180; the default budget is 150 per case")
    output = args.output_root.resolve()
    require(not str(output).startswith(("\\\\", "//")), "Evidence/home must be local, not a network share")
    install_root = args.install_dir.resolve()
    engine_root = (args.engine_dir or install_root / "engine/official115").resolve()
    require(not output.is_relative_to(install_root) and not output.is_relative_to(engine_root), "Cannot write evidence inside frozen inputs")
    run = output / ("official-basic-" + time.strftime("%Y%m%dT%H%M%S") + "-" + uuid.uuid4().hex[:8])
    run.mkdir(parents=True, exist_ok=False)
    summary = {"status": "FAIL", "apiLevel": None, "evidence": str(run), "cases": [],
               "scope": "Real official engine + SDK readbacks + local ModSync source/manifest; not client ACK",
               "notCovered": NOT_COVERED + ([] if args.exercise_ai_spectator else [AI_SPECTATOR_GAP])}
    print("EVIDENCE=" + str(run), flush=True)
    try:
        install, engine, sdk, fixture, api_level = verify_inputs(args, run)
        summary["apiLevel"] = api_level
        java, jar = build_probe(args, install, sdk, run, api_level)
        for name, capacity in (("vanilla", 13), ("explicit-mod", 16)):
            if args.case not in ("both", name):
                continue
            result = exercise(args, name, capacity, java, install, engine, jar, fixture, run, api_level)
            summary["cases"].append(result)
            write_json(run / "summary.json", summary)
            if result.get("interrupted"):
                break
        if summary["cases"] and all(case["status"] == "PASS" for case in summary["cases"]):
            summary["status"] = "PASS"
    except BaseException as error:
        summary["error"] = type(error).__name__ + ": " + str(error)
    finally:
        write_json(run / "summary.json", summary)
    print(summary["status"] + " " + str(run / "summary.json"), flush=True)
    return 0 if summary["status"] == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main())
