#!/usr/bin/env python3
"""RWJS game expansion producer/preparer. Python 3.11+, standard library only.

The server consumes prepared.json, never this business archive format.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import struct
import sys
import tempfile
import tomllib
import urllib.request
import uuid
import zipfile

GIB = 1024 ** 3
MAX_ARCHIVE = GIB
MAX_EXPANDED = 2 * GIB
MAX_MOD = 512 * 1024 ** 2
MAX_FILES = 65536
ID = re.compile(r"[a-z][a-z0-9_-]{0,63}\Z")
VERSION = re.compile(r"[A-Za-z0-9][A-Za-z0-9._+\-]{0,63}\Z")
SHA = re.compile(r"[0-9a-f]{64}\Z")
BACKGROUND_SLOTS = {"room.player.background", "room.player.card.background", "room.player.slot.background"}
SLOTS = BACKGROUND_SLOTS | {"room.player.slot.frame", "room.player.frame", "room.player.badges", "room.player.info"}
MEDIA_TYPE = "application/vnd.rwjs.game-expansion+zip"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as src:
        for chunk in iter(lambda: src.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def safe_name(value: str) -> str:
    require(value and "\\" not in value and len(value.encode("utf-8")) <= 256, "Invalid package path")
    require(not any(ord(c) < 32 or c in '<>:"|?*' for c in value), "Invalid package path")
    parts = value.rstrip("/").split("/")
    for part in parts:
        require(part not in ("", ".", "..") and part.rstrip(". ") == part, "Invalid package path")
        base = part.split(".", 1)[0].upper()
        require(base not in {"CON", "PRN", "AUX", "NUL"} and not re.fullmatch(r"(?:COM|LPT)[1-9]", base), "Reserved package path")
    return "/".join(parts)


def real(path: Path):
    info = path.lstat()
    require(not stat.S_ISLNK(info.st_mode) and not (getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT),
            "Links and junctions are forbidden")
    require(stat.S_ISREG(info.st_mode) or stat.S_ISDIR(info.st_mode), "Only ordinary files/directories are supported")


def extract(archive: Path, target: Path, maximum=MAX_EXPANDED):
    require(archive.stat().st_size <= MAX_ARCHIVE, "Archive exceeds 1 GiB")
    target.mkdir(parents=True, exist_ok=True)
    consumed = 0
    with zipfile.ZipFile(archive) as source:
        entries = source.infolist()
        require(len(entries) <= MAX_FILES, "Too many archive entries")
        seen = set()
        for item in entries:
            name = safe_name(item.orig_filename)
            key = name.casefold()
            require(key not in seen, "Duplicate or case-conflicting ZIP path")
            seen.add(key)
            kind = stat.S_IFMT(item.external_attr >> 16)
            require(kind in (0, stat.S_IFDIR, stat.S_IFREG) and not item.flag_bits & 1, "Links/encrypted ZIP entries are forbidden")
            require(item.file_size <= MAX_MOD and consumed + item.file_size <= maximum, "ZIP expands beyond limits")
            dest = target.joinpath(*PurePosixPath(name).parts)
            if item.is_dir():
                dest.mkdir(parents=True, exist_ok=True)
                continue
            dest.parent.mkdir(parents=True, exist_ok=True)
            count = 0
            with source.open(item) as src, dest.open("xb") as out:
                while chunk := src.read(65536):
                    count += len(chunk)
                    consumed += len(chunk)
                    require(count <= item.file_size and consumed <= maximum, "ZIP expands beyond limits")
                    out.write(chunk)
            require(count == item.file_size, "Truncated ZIP entry")
    return consumed


def copy_tree(source: Path, target: Path, maximum=MAX_EXPANDED):
    real(source)
    total = 0
    entries = [source, *source.rglob("*")]
    require(len(entries) <= MAX_FILES, "Too many source files")
    seen = set()
    for path in entries:
        real(path)
        relative = path.relative_to(source).as_posix()
        if relative == ".":
            target.mkdir(parents=True, exist_ok=True)
            continue
        safe_name(relative)
        require(relative.casefold() not in seen, "Case-conflicting source paths")
        seen.add(relative.casefold())
        dest = target / relative
        if path.is_dir():
            dest.mkdir(parents=True, exist_ok=True)
        else:
            total += path.stat().st_size
            require(path.stat().st_size <= MAX_MOD and total <= maximum, "Source exceeds expansion limits")
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, dest)


def tree_sha(root: Path) -> str:
    real(root)
    h = hashlib.sha256()
    paths = [root, *root.rglob("*")]
    paths.sort(key=lambda p: ("" if p == root else p.relative_to(root).as_posix()).encode("utf-8"))
    for path in paths:
        real(path)
        name = ("" if path == root else path.relative_to(root).as_posix()).encode("utf-8")
        h.update(bytes([0 if path.is_dir() else 1]))
        h.update(struct.pack(">I", len(name)))
        h.update(name)
        if path.is_file():
            h.update(struct.pack(">Q", path.stat().st_size))
            with path.open("rb") as src:
                for chunk in iter(lambda: src.read(65536), b""):
                    h.update(chunk)
    return h.hexdigest()


def deterministic_zip(source: Path, output: Path):
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6, allowZip64=True) as archive:
        for path in sorted(source.rglob("*"), key=lambda p: p.relative_to(source).as_posix().encode("utf-8")):
            real(path)
            name = safe_name(path.relative_to(source).as_posix()) + ("/" if path.is_dir() else "")
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.external_attr = (stat.S_IFDIR | 0o755 if path.is_dir() else stat.S_IFREG | 0o644) << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            if path.is_dir():
                archive.writestr(info, b"")
            else:
                with path.open("rb") as src, archive.open(info, "w", force_zip64=True) as dest:
                    shutil.copyfileobj(src, dest, 65536)


def theme_catalog(root: Path):
    manifest = root / "theme.toml"
    require(manifest.is_file() and manifest.stat().st_size <= 1024 ** 2, "Missing/oversized theme.toml")
    data = tomllib.loads(manifest.read_text("utf-8"))
    theme = data.get("theme", {})
    require(ID.fullmatch(theme.get("id", "")) and theme.get("name"), "Invalid theme identity")
    version = theme.get("version", "1.0.0")
    require(VERSION.fullmatch(version), "Invalid theme version")
    personal = data.get("personalization", {})
    pack_id = str(uuid.UUID(personal.get("platformPackId", "")))
    require(personal.get("schemaVersion", 1) == 1, "Unsupported personalization schema")
    paths, variants = set(), []
    for slot, definition in personal.get("slots", {}).items():
        if slot not in SLOTS:
            continue
        choices = definition.get("variants", {})
        require(len(choices) <= 64, "Too many variants")
        for variant_id, variant in choices.items():
            require(ID.fullmatch(variant_id), "Invalid variant ID")
            variants.append({"slot": slot, "variant_id": variant_id})
            if slot in BACKGROUND_SLOTS and variant.get("image"):
                paths.add(safe_name(variant["image"]))
            if slot == "room.player.frame" and variant.get("avatarFrameImage"):
                paths.add(safe_name(variant["avatarFrameImage"]))
            if slot == "room.player.slot.frame":
                image = variant.get("slotBorder", {}).get("image")
                if image:
                    path = safe_name(image)
                    if path.lower().endswith(".png"):
                        paths.add(path)
            if slot in {"room.player.badges", "room.player.info"}:
                for row in variant.get("content", {}).get("rows", []):
                    for cell in row.get("cells", []):
                        if cell.get("iconImage"):
                            paths.add(safe_name(cell["iconImage"]))
    require(len(variants) <= 256, "Too many personalization variants")
    require(len(paths) <= 256, "Too many personalization resources")
    assets, total = {}, 0
    for path in sorted(paths, key=lambda p: p.encode("utf-8")):
        file = root / path
        real(file)
        require(file.is_file() and file.stat().st_size <= 32 * 1024 ** 2, "Personalization resource missing/oversized")
        total += file.stat().st_size
        require(total <= 128 * 1024 ** 2, "Personalization resources exceed limits")
        assets[path] = sha(file)
    manifest_sha = sha(manifest)
    canonical = "RWJS-ART-CATALOG-1\n" + manifest_sha + "\n" + "".join(f"{p}\t{v}\n" for p, v in assets.items())
    return {"path": "theme", "pack_id": pack_id, "version": version,
            "catalog_hash": hashlib.sha256(canonical.encode("utf-8")).hexdigest()}, {
                "pack_id": pack_id, "version": version, "manifest_sha256": manifest_sha, "assets": assets, "variants": variants}


def read_version(root: Path):
    path = root / "version.txt"
    require(path.is_file() and path.stat().st_size <= 128, "Missing/oversized version.txt")
    raw = path.read_text("utf-8")
    version = raw.rstrip("\r\n")
    require(VERSION.fullmatch(version) and raw in (version, version + "\n", version + "\r\n"), "version.txt must contain exactly one version")
    return version


def validate_package(root: Path, temporary: Path):
    require((root / "expansion.toml").is_file() and (root / "expansion.toml").stat().st_size <= 1024 ** 2, "Missing/oversized expansion.toml")
    require({p.name for p in root.iterdir()} <= {"version.txt", "expansion.toml", "mods", "theme"}, "Unexpected package root entry")
    data = tomllib.loads((root / "expansion.toml").read_text("utf-8"))
    require(data.get("schema_version") == 1, "Unsupported expansion schema")
    app = str(uuid.UUID(data.get("game_app_id", "")))
    require(app == data["game_app_id"] and 1 <= len(data.get("name", "")) <= 128, "Invalid expansion identity")
    version = read_version(root)
    mods = data.get("mods", [])
    require(len(mods) <= 64 and len({m["id"] for m in mods}) == len(mods), "Duplicate/too many expansion mods")
    expected = set()
    consumed = sum(p.stat().st_size for p in (root / "theme").rglob("*") if p.is_file())
    for mod in mods:
        require(ID.fullmatch(mod["id"]) and mod["path"] == f"mods/{mod['id']}.rwmod", "Invalid expansion mod identity")
        path = root / safe_name(mod["path"])
        require(path.is_file() and path.stat().st_size == mod["size"] and mod["size"] <= MAX_MOD and SHA.fullmatch(mod["sha256"]) and sha(path) == mod["sha256"], "Expansion mod archive mismatch")
        expected.add(path.name)
        dest = temporary / mod["id"]
        consumed += extract(path, dest, MAX_EXPANDED - consumed)
        require((dest / "mod-info.txt").is_file(), "Mod archive requires root mod-info.txt")
        require(tree_sha(dest) == mod["tree_sha256"], "Expansion mod tree mismatch")
    require({p.name for p in (root / "mods").iterdir()} == expected, "Unlisted expansion mod")
    actual, release = theme_catalog(root / "theme")
    require(data.get("theme") == actual, "Embedded art binding mismatch")
    return data, version, release


def atomic_json(path: Path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + ".pending-" + uuid.uuid4().hex)
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", "utf-8")
    os.replace(temporary, path)


def immutable_version(index: Path, app: str, version: str, digest: str):
    lock = index.with_name(index.name + ".lock")
    index.parent.mkdir(parents=True, exist_ok=True)
    descriptor = os.open(lock, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        values = json.loads(index.read_text("utf-8")) if index.exists() else {}
        key = app + ":" + version
        require(key not in values or values[key] == digest, "This game/version was already published with different content")
        values[key] = digest
        atomic_json(index, values)
    finally:
        os.close(descriptor)
        lock.unlink()


def binding(data, version, archive):
    theme = {key: data["theme"][key] for key in ("pack_id", "version", "catalog_hash")}
    return {"version": version, "sha256": sha(archive), "size": archive.stat().st_size, "art_binding": theme}


def build(args, *, progress=None):
    def report(message):
        if progress is not None:
            progress(message)

    app = str(uuid.UUID(args.game_app_id))
    require(VERSION.fullmatch(args.version) and 1 <= len(args.name) <= 128, "Invalid expansion name/version")
    output = Path(args.output).resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="game-expansion-", dir=output.parent) as temp:
        work = Path(temp)
        package = work / "package"
        (package / "mods").mkdir(parents=True)
        report("正在读取美术包…")
        theme = Path(args.theme).resolve()
        if theme.is_dir(): copy_tree(theme, package / "theme", 256 * 1024 ** 2)
        else: extract(theme, package / "theme", 256 * 1024 ** 2)
        art, release = theme_catalog(package / "theme")
        mods = []
        for item in args.mod:
            mod_id, source = item.split("=", 1)
            require(ID.fullmatch(mod_id) and mod_id not in {m["id"] for m in mods}, "Invalid/duplicate mod ID")
            report(f"正在处理模组 {mod_id}…")
            expanded = work / "source-mods" / mod_id
            source = Path(source).resolve()
            if source.is_dir(): copy_tree(source, expanded)
            else: extract(source, expanded)
            require((expanded / "mod-info.txt").is_file(), "Mod requires root mod-info.txt")
            archive = package / "mods" / (mod_id + ".rwmod")
            deterministic_zip(expanded, archive)
            require(archive.stat().st_size <= MAX_MOD, "Single mod exceeds 512 MiB")
            mods.append({"id": mod_id, "path": f"mods/{mod_id}.rwmod", "size": archive.stat().st_size,
                         "sha256": sha(archive), "tree_sha256": tree_sha(expanded)})
        mods.sort(key=lambda m: m["id"])
        data = {"schema_version": 1, "game_app_id": app, "name": args.name, "mods": mods, "theme": art}
        q = lambda value: json.dumps(value, ensure_ascii=False)
        lines = ["schema_version = 1", "game_app_id = " + q(app), "name = " + q(args.name)]
        for mod in mods:
            lines += ["", "[[mods]]"] + [key + " = " + (str(value) if isinstance(value, int) else q(value)) for key, value in mod.items()]
        if not mods: lines.append("mods = []")
        lines += ["", "[theme]"] + [key + " = " + q(value) for key, value in art.items()]
        (package / "expansion.toml").write_text("\n".join(lines) + "\n", "utf-8")
        (package / "version.txt").write_text(args.version + "\n", "utf-8")
        report("正在校验模组和美术包…")
        validate_package(package, work / "verified-mods")
        packed = work / "result.zip"
        report("正在压缩扩展包并计算 SHA-256…")
        deterministic_zip(package, packed)
        require(packed.stat().st_size <= MAX_ARCHIVE, "Expansion archive exceeds 1 GiB")
        result = binding(data, args.version, packed)
        require(not output.exists() or sha(output) == result["sha256"], "Output exists with different content")
        report("正在保存 ZIP 和发布资料…")
        immutable_version(output.parent / ".expansion-versions.json", app, args.version, result["sha256"])
        if not output.exists(): os.replace(packed, output)
        publish = {"game_app_id": app, "name": args.name, "expansion_binding": result, "art_release": release}
        atomic_json(output.with_suffix(".publish.json"), publish)
        return {"archive": str(output), "publish": str(output.with_suffix(".publish.json")),
                "version": args.version, "sha256": result["sha256"]}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise ValueError("Platform redirects are forbidden")


def verify_platform(base, data, expected):
    from urllib.parse import urlparse
    value = urlparse(base)
    require(not value.username and not value.password and not value.query and not value.fragment and value.path in ("", "/"), "Invalid platform root")
    require(value.scheme == "https" or value.scheme == "http" and value.hostname in ("localhost", "127.0.0.1", "::1"), "HTTPS platform required")
    request = urllib.request.Request(base.rstrip("/") + "/api/v1/games/" + data["game_app_id"])
    with urllib.request.build_opener(NoRedirect()).open(request, timeout=10) as response:
        content = response.read(1024 ** 2 + 1)
        require(len(content) <= 1024 ** 2, "Platform response too large")
        game = json.loads(content)["data"]
    approved = game.get("expansion_binding") or {}
    art = approved.get("art_binding") or {}
    projected = {"version": approved.get("version"), "sha256": approved.get("sha256"), "size": approved.get("size"),
                 "art_binding": {key: art.get(key) for key in ("pack_id", "version", "catalog_hash")}}
    require(game["app_id"] == data["game_app_id"] and projected == expected, "Approved platform expansion differs from this archive")


def prepare_archive(archive, home, platform_url):
    archive = Path(archive).resolve()
    real(archive)
    require(archive.is_file() and 0 < archive.stat().st_size <= MAX_ARCHIVE, "Invalid/oversized expansion archive")
    home = Path(home).resolve()
    cache = home / "cache" / "prepared-content"
    home.mkdir(parents=True, exist_ok=True)
    for directory in (cache.parent, cache):
        directory.mkdir(exist_ok=True)
        real(directory)
    digest = sha(archive)
    destination = cache / digest
    with tempfile.TemporaryDirectory(prefix="pending-", dir=cache) as temp:
        staging = Path(temp)
        package = staging / "package"
        extract(archive, package)
        actual_mods = staging / "mods"
        actual_mods.mkdir()
        data, version, _ = validate_package(package, actual_mods)
        expected = binding(data, version, archive)
        if platform_url: verify_platform(platform_url, data, expected)
        immutable_version(cache / "versions.json", data["game_app_id"], version, digest)
        require(sha(archive) == digest, "Archive changed during preparation")
        final = staging / "published"
        final.mkdir()
        os.replace(actual_mods, final / "mods")
        os.replace(package / "theme", final / "theme")
        shutil.copyfile(archive, final / "content.zip")
        require(sha(final / "content.zip") == digest, "Archive changed during copy")
        spec = {"schema": 1, "contentRevision": digest, "modsRoot": "mods",
                "enabledMods": [m["id"] for m in data["mods"]],
                "mods": [{"id": m["id"], "treeSha256": m["tree_sha256"]} for m in data["mods"]],
                "artifact": {"path": "content.zip", "name": data["name"], "mediaType": MEDIA_TYPE,
                             "version": version, "size": archive.stat().st_size, "sha256": digest}}
        atomic_json(final / "prepared.json", spec)
        if destination.exists():
            real(destination)
            real(destination / "content.zip")
            real(destination / "mods")
            require(sha(destination / "content.zip") == digest and
                    {p.name for p in (destination / "mods").iterdir()} == set(spec["enabledMods"]), "Existing prepared cache is damaged")
            for item in data["mods"]:
                require(tree_sha(destination / "mods" / item["id"]) == item["tree_sha256"], "Existing prepared mod is damaged")
            # Replace the directory entry; never write through a cached link or trust stale metadata.
            os.replace(final / "prepared.json", destination / "prepared.json")
        else: os.replace(final, destination)
    return destination / "prepared.json", spec["artifact"]


def prepare(args):
    output, _ = prepare_archive(args.archive, args.home, args.platform_url)
    if args.spec_pointer:
        pointer = Path(args.spec_pointer).resolve()
        pointer.parent.mkdir(parents=True, exist_ok=True)
        pointer.write_text(str(output) + "\n", "utf-8")
    print(str(output))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("build")
    p.add_argument("--game-app-id", required=True)
    p.add_argument("--name", required=True)
    p.add_argument("--version", required=True)
    p.add_argument("--mod", action="append", default=[], metavar="ID=PATH")
    p.add_argument("--theme", required=True)
    p.add_argument("--output", required=True)
    p.set_defaults(run=build)
    p = commands.add_parser("prepare")
    p.add_argument("--archive", required=True)
    p.add_argument("--home", required=True)
    p.add_argument("--platform-url")
    p.add_argument("--spec-pointer")
    p.set_defaults(run=prepare)
    args = parser.parse_args()
    try:
        result = args.run(args)
        if result is not None:
            print(json.dumps(result, ensure_ascii=False))
    except (ValueError, OSError, KeyError, TypeError, zipfile.BadZipFile, tomllib.TOMLDecodeError) as error:
        print("Expansion preparation failed: " + str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
