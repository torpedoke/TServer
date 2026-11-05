"""Shared release-manifest, source-fingerprint, and package-verification helpers."""

from __future__ import annotations

import hashlib
import json
import os
import re
import stat
import subprocess
import zipfile
from datetime import datetime, timezone
from io import BytesIO
from pathlib import Path, PurePosixPath


MANIFEST_NAME = "release-manifest.json"
MANIFEST_SCHEMA_VERSION = 1
SOURCE_FINGERPRINT_ALGORITHM = "sha256-tree-v1"
DISTRIBUTION_TASK = ":server-launcher:packageDistribution"

_GENERATED_COMPONENTS = {
    ".gradle",
    ".idea",
    ".kotlin",
    ".pytest_cache",
    ".testlab",
    "__pycache__",
    "build",
    "node_modules",
}
_ROOT_GENERATED_COMPONENTS = {"dist", "out"}
_SENSITIVE_COMPONENTS = {
    ".aws",
    ".azure",
    ".gnupg",
    ".ssh",
    "ssh-local",
}
_SENSITIVE_NAMES = {
    "authorized_keys",
    "credentials",
    "id_dsa",
    "id_ecdsa",
    "id_ed25519",
    "id_rsa",
    "known_hosts",
    "secrets",
}
_SENSITIVE_SUFFIXES = {
    ".jks",
    ".key",
    ".keystore",
    ".p12",
    ".pem",
    ".pfx",
}
_SECRET_PROPERTY = re.compile(
    r"(?i)(?:^|[._-])(?:access[._-]?key|api[._-]?key|credential|password|passwd|"
    r"private[._-]?key|secret|token)$"
)

_SECRET_PLACEHOLDERS = {"null", "none", "changeme", "change_me", "<redacted>", "redacted"}


class ReleaseError(RuntimeError):
    """A release package or source state is not acceptable."""


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def sha256_bytes(value: bytes) -> str:
    return hashlib.sha256(value).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def artifact_signature(path: Path) -> tuple[int, int, str] | None:
    if not path.is_file():
        return None
    stat_result = path.stat()
    return stat_result.st_size, stat_result.st_mtime_ns, sha256_file(path)


def _run_git(root: Path, *args: str) -> bytes:
    command = ["git", "-c", "core.quotepath=false", *args]
    result = subprocess.run(
        command,
        cwd=root,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=False,
    )
    if result.returncode != 0:
        detail = result.stderr.decode("utf-8", errors="replace").strip()
        raise ReleaseError(f"git {' '.join(args)} failed: {detail or result.returncode}")
    return result.stdout


def _sensitive_name(name: str) -> bool:
    lowered = name.lower()
    return (
        lowered in _SENSITIVE_NAMES
        or lowered.startswith(".env")
        or lowered.startswith("credentials.")
        or lowered.startswith("secrets.")
        or any(lowered.endswith(suffix) for suffix in _SENSITIVE_SUFFIXES)
    )


def sensitive_path_reason(relative_path: str) -> str | None:
    normalized = relative_path.replace("\\", "/")
    parts = PurePosixPath(normalized).parts
    if not parts:
        return "empty path"
    for part in parts[:-1]:
        if part.lower() in _SENSITIVE_COMPONENTS:
            return f"sensitive directory component {part!r}"
    if parts[-1].lower() in _SENSITIVE_COMPONENTS or _sensitive_name(parts[-1]):
        return f"sensitive file name {parts[-1]!r}"
    return None


def excluded_source_reason(relative_path: str) -> str | None:
    normalized = relative_path.replace("\\", "/")
    parts = PurePosixPath(normalized).parts
    if not parts:
        return "empty path"
    if len(parts) > 1 and parts[0].lower() in _ROOT_GENERATED_COMPONENTS:
        return f"root generated directory {parts[0]!r}"
    for part in parts:
        if part.lower() in _GENERATED_COMPONENTS:
            return f"generated directory component {part!r}"
    sensitive = sensitive_path_reason(normalized)
    if sensitive:
        return sensitive
    return None


def _decode_path(value: bytes) -> str:
    return value.decode("utf-8", errors="surrogateescape").replace("\\", "/")


def _dirty_status_codes(root: Path) -> list[str]:
    raw = _run_git(root, "status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignored=no")
    fields = raw.split(b"\0")
    codes: list[str] = []
    index = 0
    while index < len(fields):
        field = fields[index]
        index += 1
        if not field:
            continue
        if len(field) < 3:
            raise ReleaseError("git status returned an invalid porcelain record")
        code = field[:2].decode("ascii", errors="replace")
        path = _decode_path(field[3:])
        if excluded_source_reason(path) is None:
            codes.append(code)
        if "R" in code or "C" in code:
            index += 1
    return codes


def _git_file_list(root: Path) -> list[str]:
    raw = _run_git(root, "ls-files", "-z", "--cached", "--others", "--exclude-standard")
    paths = {
        _decode_path(value)
        for value in raw.split(b"\0")
        if value
    }
    return sorted(path for path in paths if excluded_source_reason(path) is None)


def collect_source_state(source_root: Path) -> dict:
    source_root = source_root.resolve()
    if not source_root.is_dir():
        raise ReleaseError(f"source root is not a directory: {source_root}")
    try:
        toplevel = Path(_run_git(source_root, "rev-parse", "--show-toplevel")
                        .decode("utf-8", errors="surrogateescape").strip()).resolve()
    except ReleaseError as error:
        raise ReleaseError(f"release source must be a Git worktree: {error}") from error
    if toplevel != source_root:
        raise ReleaseError(
            f"source root must be the Git worktree root: expected {toplevel}, got {source_root}"
        )

    commit = _run_git(source_root, "rev-parse", "HEAD").decode("ascii").strip()
    branch_raw = subprocess.run(
        ["git", "-C", str(source_root), "symbolic-ref", "--short", "-q", "HEAD"],
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        check=False,
    )
    branch = branch_raw.stdout.decode("utf-8", errors="replace").strip() if branch_raw.returncode == 0 else None
    paths = _git_file_list(source_root)
    tracked = {
        _decode_path(value)
        for value in _run_git(source_root, "ls-files", "-z").split(b"\0")
        if value
    }
    status_codes = _dirty_status_codes(source_root)

    digest = hashlib.sha256()
    file_count = 0
    byte_count = 0
    for relative_path in paths:
        path = source_root.joinpath(*PurePosixPath(relative_path).parts)
        record_header = f"path\0{relative_path}\0".encode("utf-8", errors="surrogateescape")
        digest.update(record_header)
        if path.is_symlink():
            target = os.readlink(path).encode("utf-8", errors="surrogateescape")
            digest.update(b"symlink\0")
            digest.update(str(len(target)).encode("ascii"))
            digest.update(b"\0")
            digest.update(target)
            byte_count += len(target)
        elif path.is_file():
            file_count += 1
            size = path.stat().st_size
            byte_count += size
            digest.update(b"file\0")
            digest.update(str(size).encode("ascii"))
            digest.update(b"\0")
            with path.open("rb") as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    digest.update(block)
        elif path.is_dir():
            digest.update(b"directory-or-submodule\0")
        else:
            digest.update(b"missing\0")

    status_summary: dict[str, int] = {}
    for code in status_codes:
        status_summary[code] = status_summary.get(code, 0) + 1
    dirty = bool(status_codes)
    return {
        "commit": commit,
        "commitShort": commit[:12],
        "branch": branch,
        "dirty": dirty,
        "headCommitProvesWorkingTree": not dirty,
        "statusSummary": dict(sorted(status_summary.items())),
        "contentFingerprint": {
            "algorithm": SOURCE_FINGERPRINT_ALGORITHM,
            "sha256": digest.hexdigest(),
            "fileCount": file_count,
            "byteCount": byte_count,
        },
        "fingerprintScope": (
            "All Git-tracked and untracked non-ignored files in the worktree. "
            "Excludes root dist/** and out/**, any build/, .gradle/, .kotlin/, "
            ".testlab/, __pycache__/, node_modules/, and credential-like paths."
        ),
        "trackedPathCount": len(tracked),
    }


def source_states_match(first: dict, second: dict) -> bool:
    return (
        first.get("commit") == second.get("commit")
        and first.get("dirty") == second.get("dirty")
        and first.get("contentFingerprint") == second.get("contentFingerprint")
    )


def parse_api_level(source_root: Path) -> dict:
    relative = Path("server-api/src/main/kotlin/tserver/api/PluginApiLevel.kt")
    path = source_root / relative
    if not path.is_file():
        raise ReleaseError(f"cannot determine plugin API level; missing {relative.as_posix()}")
    text = path.read_text(encoding="utf-8")

    def constant(name: str, current: int | None = None) -> int:
        declarations = re.findall(
            rf"^[ \t]*const[ \t]+val[ \t]+{name}[ \t]*:[ \t]*Int[ \t]*=[ \t]*([^\r\n]*)",
            text,
            re.MULTILINE,
        )
        match = (re.fullmatch(r"([0-9]+|CURRENT)[ \t]*;?[ \t]*(?://[^\r\n]*)?", declarations[0].strip())
                 if len(declarations) == 1 else None)
        if match is not None:
            value = match.group(1)
            if value.isdecimal():
                return int(value)
            # The only supported alias is MINIMUM = CURRENT; never evaluate Kotlin.
            if name == "MINIMUM" and current is not None:
                return current
        raise ReleaseError(f"cannot parse PluginApiLevel.{name} from {relative.as_posix()}")

    current = constant("CURRENT")
    minimum = constant("MINIMUM", current)
    if minimum > current:
        raise ReleaseError(f"invalid API range: minimum {minimum} exceeds current {current}")
    return {
        "current": current,
        "minimum": minimum,
        "source": relative.as_posix(),
    }


def file_record(root: Path, path: Path) -> dict:
    relative = path.relative_to(root).as_posix()
    return {
        "path": relative,
        "bytes": path.stat().st_size,
        "sha256": sha256_file(path),
    }


def package_file_records(package_root: Path) -> list[dict]:
    records: list[dict] = []
    for path in sorted(package_root.rglob("*")):
        relative = path.relative_to(package_root).as_posix()
        if relative == MANIFEST_NAME:
            continue
        if path.is_symlink():
            raise ReleaseError(f"release package contains a symlink, which is not allowed: {relative}")
        if path.is_file():
            records.append(file_record(package_root, path))
    return records


def _jar_required_entries(
    package_root: Path,
    pattern: str,
    required_entries: list[str],
    label: str,
) -> tuple[Path, set[str]]:
    matches = sorted((package_root / "lib").glob(pattern))
    if len(matches) != 1:
        names = ", ".join(path.name for path in matches) or "none"
        raise ReleaseError(f"expected exactly one {label} jar in lib/, found: {names}")
    jar_path = matches[0]
    try:
        with zipfile.ZipFile(jar_path) as archive:
            names = set(archive.namelist())
    except zipfile.BadZipFile as error:
        raise ReleaseError(f"{label} jar is not a readable ZIP/JAR: {jar_path.name}") from error
    missing = [entry for entry in required_entries if entry not in names]
    if missing:
        raise ReleaseError(
            f"{label} jar is missing required API/ABI entries: {', '.join(missing)}"
        )
    return jar_path, names


def inspect_package_abi(package_root: Path) -> dict:
    api_jar, _ = _jar_required_entries(
        package_root,
        "server-api-*.jar",
        ["tserver/api/PluginApiLevel.class"],
        "server-api",
    )
    headless_jar, _ = _jar_required_entries(
        package_root,
        "game-headless-*.jar",
        [
            "tserver/headless/official115/Official115Adapter.class",
            "tserver/headless/official115/TrackedRoomRequestQueue.class",
            "tserver/headless/official115/RoomRequestReceiptLedger.class",
        ],
        "game-headless",
    )
    with zipfile.ZipFile(headless_jar) as archive:
        adapter = archive.read("tserver/headless/official115/Official115Adapter.class")
    if b"registrationCapacity" not in adapter:
        raise ReleaseError(
            "game-headless Official115Adapter.class does not expose registrationCapacity; "
            "the package is structurally stale"
        )
    return {
        "serverApiJar": api_jar.relative_to(package_root).as_posix(),
        "pluginApiLevelClass": "tserver/api/PluginApiLevel.class",
        "gameHeadlessJar": headless_jar.relative_to(package_root).as_posix(),
        "requestReceiptClasses": [
            "tserver/headless/official115/TrackedRoomRequestQueue.class",
            "tserver/headless/official115/RoomRequestReceiptLedger.class",
        ],
        "registrationCapacityMethod": True,
    }


def _inspect_jar_member(outer: zipfile.ZipFile, member_name: str, required: list[str], label: str) -> None:
    try:
        value = outer.read(member_name)
    except KeyError as error:
        raise ReleaseError(f"distribution ZIP is missing {member_name}") from error
    try:
        with zipfile.ZipFile(BytesIO(value)) as nested:
            names = set(nested.namelist())
    except zipfile.BadZipFile as error:
        raise ReleaseError(f"{label} jar is not a readable nested ZIP/JAR") from error
    missing = [entry for entry in required if entry not in names]
    if missing:
        raise ReleaseError(
            f"{label} jar in distribution ZIP is missing required entries: {', '.join(missing)}"
        )


def inspect_zip_abi(zip_path: Path) -> None:
    try:
        with zipfile.ZipFile(zip_path) as archive:
            names = archive.namelist()
            api_members = sorted(
                name for name in names
                if re.fullmatch(r"tserver/lib/server-api-[^/]+\.jar", name)
            )
            headless_members = sorted(
                name for name in names
                if re.fullmatch(r"tserver/lib/game-headless-[^/]+\.jar", name)
            )
            if len(api_members) != 1:
                raise ReleaseError(
                    f"distribution ZIP must contain one server-api jar, found {len(api_members)}"
                )
            if len(headless_members) != 1:
                raise ReleaseError(
                    f"distribution ZIP must contain one game-headless jar, found {len(headless_members)}"
                )
            _inspect_jar_member(
                archive,
                api_members[0],
                ["tserver/api/PluginApiLevel.class"],
                "server-api",
            )
            _inspect_jar_member(
                archive,
                headless_members[0],
                [
                    "tserver/headless/official115/Official115Adapter.class",
                    "tserver/headless/official115/TrackedRoomRequestQueue.class",
                    "tserver/headless/official115/RoomRequestReceiptLedger.class",
                ],
                "game-headless",
            )
            headless = BytesIO(archive.read(headless_members[0]))
            with zipfile.ZipFile(headless) as nested:
                adapter = nested.read("tserver/headless/official115/Official115Adapter.class")
            if b"registrationCapacity" not in adapter:
                raise ReleaseError(
                    "distribution ZIP game-headless JAR lacks registrationCapacity; "
                    "refusing to package the stale structure"
                )
    except zipfile.BadZipFile as error:
        raise ReleaseError(f"distribution ZIP is not readable: {zip_path}") from error


def _inside(path: Path, root: Path) -> bool:
    try:
        path.resolve().relative_to(root.resolve())
        return True
    except ValueError:
        return False


def _validated_zip_entries(archive: zipfile.ZipFile) -> list[zipfile.ZipInfo]:
    entries: list[zipfile.ZipInfo] = []
    names: set[str] = set()
    top_levels: set[str] = set()
    for info in archive.infolist():
        name = info.filename
        if name in names:
            raise ReleaseError(f"distribution ZIP contains duplicate entry: {name}")
        names.add(name)
        if "\\" in name or name.startswith("/") or re.match(r"^[A-Za-z]:", name):
            raise ReleaseError(f"distribution ZIP contains an unsafe path: {name!r}")
        parts = PurePosixPath(name).parts
        if not parts or any(part in {"", ".", ".."} for part in parts):
            raise ReleaseError(f"distribution ZIP contains an unsafe path: {name!r}")
        top_levels.add(parts[0])
        mode = (info.external_attr >> 16) & 0o170000
        if mode == stat.S_IFLNK:
            raise ReleaseError(f"distribution ZIP contains a symlink: {name}")
        if mode not in {0, stat.S_IFREG, stat.S_IFDIR}:
            raise ReleaseError(f"distribution ZIP contains a special file: {name}")
        sensitive = sensitive_path_reason(name)
        if sensitive:
            raise ReleaseError(f"distribution ZIP contains a credential-like path: {name}: {sensitive}")
        entries.append(info)
    if top_levels != {"tserver"}:
        raise ReleaseError(
            f"distribution ZIP must contain only the tserver/ root, found: {sorted(top_levels)}"
        )
    return entries


class _JsonObjectPairs(list[tuple[str, object]]):
    """Keep duplicate object keys distinct from JSON arrays during validation."""


def _validate_secret_json(path: Path, relative: str) -> None:
    def reject_constant(_value: str) -> None:
        raise ValueError("non-standard JSON constant")

    try:
        document = json.loads(
            path.read_text(encoding="utf-8-sig"),
            object_pairs_hook=_JsonObjectPairs,
            parse_constant=reject_constant,
        )
    except UnicodeDecodeError as error:
        raise ReleaseError(
            f"release package contains invalid UTF-8 JSON at {relative} (byte {error.start})"
        ) from None
    except json.JSONDecodeError as error:
        raise ReleaseError(
            f"release package contains invalid JSON at {relative}:{error.lineno}:{error.colno}"
        ) from None
    except (ValueError, RecursionError):
        raise ReleaseError(f"release package contains invalid JSON at {relative}") from None

    def safe_secret_value(value: object) -> bool:
        if value is None:
            return True
        if isinstance(value, str):
            return not value or value.lower() in _SECRET_PLACEHOLDERS
        # Empty objects and arrays carry no value; false and zero are not empty strings.
        return isinstance(value, list) and not value

    pending = [document]
    while pending:
        value = pending.pop()
        if isinstance(value, _JsonObjectPairs):
            for key, child in value:
                if _SECRET_PROPERTY.search(key) and not safe_secret_value(child):
                    raise ReleaseError(
                        f"release package appears to contain a credential at {relative} (JSON)"
                    )
                pending.append(child)
        elif isinstance(value, list):
            pending.extend(value)


def _validate_secret_properties(path: Path, relative: str) -> None:
    lowered_parts = {part.lower() for part in PurePosixPath(relative).parts[:-1]}
    if "config" not in lowered_parts or path.suffix.lower() not in {".properties", ".json", ".yaml", ".yml"}:
        return
    if path.suffix.lower() == ".json":
        _validate_secret_json(path, relative)
        return
    text = path.read_text(encoding="utf-8", errors="replace")
    for line_number, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if not stripped or stripped.startswith(("#", ";")):
            continue
        match = re.match(r"([^:=]+?)\s*[:=]\s*(.*)$", stripped)
        if match is None:
            continue
        key = match.group(1).strip().strip("\"'")
        value = match.group(2).strip().strip("\"',")
        if not _SECRET_PROPERTY.search(key):
            continue
        if value and value.lower() not in _SECRET_PLACEHOLDERS:
            raise ReleaseError(
                f"release package appears to contain a credential at {relative}:{line_number} ({key})"
            )


def scan_sensitive_package(package_root: Path) -> None:
    for path in sorted(package_root.rglob("*")):
        relative = path.relative_to(package_root).as_posix()
        reason = sensitive_path_reason(relative)
        if reason:
            raise ReleaseError(f"release package contains a credential-like path {relative}: {reason}")
        if path.is_symlink():
            raise ReleaseError(f"release package contains a symlink: {relative}")
        if path.is_file():
            _validate_secret_properties(path, relative)


def extract_distribution_zip(zip_path: Path, candidate_root: Path) -> Path:
    inspect_zip_abi(zip_path)
    try:
        with zipfile.ZipFile(zip_path) as archive:
            entries = _validated_zip_entries(archive)
            for info in entries:
                parts = PurePosixPath(info.filename).parts
                destination = candidate_root.joinpath(*parts)
                if not _inside(destination, candidate_root):
                    raise ReleaseError(f"distribution ZIP entry escapes candidate root: {info.filename}")
                if info.is_dir():
                    destination.mkdir(parents=True, exist_ok=True)
                    continue
                destination.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(info) as source, destination.open("wb") as target:
                    while True:
                        block = source.read(1024 * 1024)
                        if not block:
                            break
                        target.write(block)
                mode = (info.external_attr >> 16) & 0o777
                if os.name != "nt" and mode:
                    destination.chmod(mode)
    except zipfile.BadZipFile as error:
        raise ReleaseError(f"distribution ZIP is not readable: {zip_path}") from error
    package_root = candidate_root / "tserver"
    if not package_root.is_dir():
        raise ReleaseError("distribution ZIP did not produce the expected tserver/ directory")
    scan_sensitive_package(package_root)
    return package_root


def build_manifest(
    package_root: Path,
    source_state: dict,
    api_level: dict,
    archive_record: dict,
    input_mode: str,
    rerun_tasks: bool,
) -> dict:
    scan_sensitive_package(package_root)
    abi = inspect_package_abi(package_root)
    files = package_file_records(package_root)
    jars = [record for record in files if record["path"].lower().endswith(".jar")]
    if not jars:
        raise ReleaseError("release package contains no JAR files")
    return {
        "schemaVersion": MANIFEST_SCHEMA_VERSION,
        "product": "TServer",
        "createdAt": utc_now(),
        "build": {
            "distributionTask": DISTRIBUTION_TASK,
            "inputMode": input_mode,
            "rerunTasks": rerun_tasks,
            "archive": archive_record,
        },
        "source": source_state,
        "apiLevel": api_level,
        "abi": abi,
        "fileCount": len(files),
        "totalBytes": sum(record["bytes"] for record in files),
        "jars": jars,
        "files": files,
        "credentials": {
            "excluded": True,
            "policy": (
                "Credential-like paths are rejected. Non-empty token/password/secret "
                "values in packaged config files are rejected."
            ),
        },
    }


def write_manifest(package_root: Path, manifest: dict) -> Path:
    path = package_root / MANIFEST_NAME
    path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
        newline="\n",
    )
    return path


def resolve_package_root(path: Path) -> Path:
    path = path.resolve()
    if (path / MANIFEST_NAME).is_file():
        return path
    if (path / "tserver" / MANIFEST_NAME).is_file():
        return path / "tserver"
    raise ReleaseError(
        f"missing {MANIFEST_NAME} in {path} or {path / 'tserver'}; "
        "old or unmanifested distributions are not verifiable"
    )


def load_manifest(package_root: Path) -> dict:
    path = package_root / MANIFEST_NAME
    if path.is_symlink() or not path.is_file():
        raise ReleaseError(f"missing regular manifest file: {path}")
    try:
        manifest = json.loads(path.read_text(encoding="utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise ReleaseError(f"manifest is not valid UTF-8 JSON: {error}") from error
    if not isinstance(manifest, dict):
        raise ReleaseError("manifest root must be a JSON object")
    required = {
        "schemaVersion",
        "product",
        "createdAt",
        "build",
        "source",
        "apiLevel",
        "abi",
        "fileCount",
        "totalBytes",
        "jars",
        "files",
        "credentials",
    }
    missing = sorted(required.difference(manifest))
    if missing:
        raise ReleaseError(f"manifest is missing required fields: {', '.join(missing)}")
    if manifest["schemaVersion"] != MANIFEST_SCHEMA_VERSION:
        raise ReleaseError(
            f"unsupported manifest schema {manifest['schemaVersion']}; "
            f"expected {MANIFEST_SCHEMA_VERSION}"
        )
    if manifest["product"] != "TServer":
        raise ReleaseError(f"unexpected product in manifest: {manifest['product']!r}")
    source = manifest["source"]
    if not isinstance(source, dict) or not isinstance(source.get("commit"), str):
        raise ReleaseError("manifest source.commit is missing or invalid")
    dirty = source.get("dirty")
    if not isinstance(dirty, bool):
        raise ReleaseError("manifest source.dirty is missing or invalid")
    proves_worktree = source.get("headCommitProvesWorkingTree")
    if not isinstance(proves_worktree, bool) or proves_worktree == dirty:
        raise ReleaseError(
            "manifest source.headCommitProvesWorkingTree is inconsistent with source.dirty"
        )
    fingerprint = source.get("contentFingerprint")
    if not isinstance(fingerprint, dict) or not isinstance(fingerprint.get("sha256"), str):
        raise ReleaseError("manifest source.contentFingerprint is missing or invalid")
    if not isinstance(manifest["files"], list) or not isinstance(manifest["jars"], list):
        raise ReleaseError("manifest files/jars must be arrays")
    if not isinstance(manifest["credentials"], dict) or manifest["credentials"].get("excluded") is not True:
        raise ReleaseError("manifest does not assert credential exclusion")

    seen: set[str] = set()
    for record in manifest["files"]:
        if not isinstance(record, dict):
            raise ReleaseError("manifest contains an invalid file record")
        relative = record.get("path")
        if not isinstance(relative, str) or not relative:
            raise ReleaseError("manifest contains a file record without a path")
        parts = PurePosixPath(relative).parts
        if relative == MANIFEST_NAME or relative.startswith("/") or ".." in parts or "\\" in relative:
            raise ReleaseError(f"manifest contains an unsafe file path: {relative!r}")
        sensitive = sensitive_path_reason(relative)
        if sensitive:
            raise ReleaseError(f"manifest lists a credential-like path {relative}: {sensitive}")
        if relative in seen:
            raise ReleaseError(f"manifest contains a duplicate path: {relative}")
        seen.add(relative)
        if not isinstance(record.get("sha256"), str) or not isinstance(record.get("bytes"), int):
            raise ReleaseError(f"manifest has an invalid file record: {relative}")
    return manifest


def verify_package(package_root: Path, check_source_root: Path | None = None) -> dict:
    package_root = resolve_package_root(package_root)
    manifest = load_manifest(package_root)
    scan_sensitive_package(package_root)
    actual_files = package_file_records(package_root)
    expected_files = manifest["files"]
    expected_by_path = {record["path"]: record for record in expected_files}
    actual_by_path = {record["path"]: record for record in actual_files}
    missing = sorted(expected_by_path.keys() - actual_by_path.keys())
    extra = sorted(actual_by_path.keys() - expected_by_path.keys())
    changed = sorted(
        path for path in expected_by_path.keys() & actual_by_path.keys()
        if expected_by_path[path] != actual_by_path[path]
    )
    if missing or extra or changed:
        details: list[str] = []
        if missing:
            details.append(f"missing files: {', '.join(missing[:10])}")
        if extra:
            details.append(f"unexpected files: {', '.join(extra[:10])}")
        if changed:
            details.append(f"hash/size mismatch: {', '.join(changed[:10])}")
        raise ReleaseError("manifest verification failed; " + "; ".join(details))
    if manifest["fileCount"] != len(actual_files):
        raise ReleaseError("manifest fileCount does not match package contents")
    if manifest["totalBytes"] != sum(record["bytes"] for record in actual_files):
        raise ReleaseError("manifest totalBytes does not match package contents")
    actual_jars = [record for record in actual_files if record["path"].lower().endswith(".jar")]
    if manifest["jars"] != actual_jars:
        raise ReleaseError("manifest JAR hash list does not match package JARs")
    inspected_abi = inspect_package_abi(package_root)
    if manifest["abi"] != inspected_abi:
        raise ReleaseError("manifest ABI evidence does not match the package")

    source_check = None
    if check_source_root is not None:
        current_source = collect_source_state(check_source_root)
        recorded = manifest["source"]
        if current_source["commit"] != recorded["commit"]:
            raise ReleaseError(
                f"source commit mismatch: package {recorded['commit']}, current {current_source['commit']}"
            )
        if current_source["dirty"] != recorded["dirty"]:
            raise ReleaseError(
                f"source dirty state mismatch: package {recorded['dirty']}, current {current_source['dirty']}"
            )
        if current_source["contentFingerprint"] != recorded["contentFingerprint"]:
            raise ReleaseError("source content fingerprint does not match the current worktree")
        current_api = parse_api_level(check_source_root)
        if current_api != manifest["apiLevel"]:
            raise ReleaseError("source API level does not match the release manifest")
        source_check = {
            "commit": current_source["commit"],
            "dirty": current_source["dirty"],
            "fingerprint": current_source["contentFingerprint"]["sha256"],
            "result": "MATCH",
        }

    return {
        "packageRoot": str(package_root),
        "source": manifest["source"],
        "apiLevel": manifest["apiLevel"],
        "fileCount": len(actual_files),
        "jarCount": len(actual_jars),
        "sourceCheck": source_check,
    }
