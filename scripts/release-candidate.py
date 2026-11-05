"""Build a traceable TServer release candidate through the project's Gradle task."""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
from pathlib import Path

from release_common import (
    DISTRIBUTION_TASK,
    MANIFEST_NAME,
    ReleaseError,
    artifact_signature,
    build_manifest,
    collect_source_state,
    extract_distribution_zip,
    inspect_zip_abi,
    parse_api_level,
    write_manifest,
)


DEFAULT_ZIP = Path("server-launcher/build/distributions/tserver.zip")
DEFAULT_OUTPUT_ROOT = Path("dist/candidates")


def _gradle_command(root: Path, engine_dir: Path | None, offline: bool) -> list[str]:
    args: list[str] = [
        DISTRIBUTION_TASK,
        "--rerun-tasks",
        "--console=plain",
    ]
    if engine_dir is not None:
        args.append(f"-PengineDir={engine_dir}")
    if offline:
        args.append("--offline")
    if os.name == "nt":
        wrapper = root / "gradlew.bat"
        command = subprocess.list2cmdline([str(wrapper), *args])
        return [os.environ.get("COMSPEC", "cmd.exe"), "/d", "/s", "/c", command]
    return [str(root / "gradlew"), *args]


def _build_zip(
    source_root: Path,
    zip_path: Path,
    engine_dir: Path | None,
    offline: bool,
) -> tuple[int, int, str]:
    before = artifact_signature(zip_path)
    command = _gradle_command(source_root, engine_dir, offline)
    print("Running:", subprocess.list2cmdline(command), flush=True)
    result = subprocess.run(command, cwd=source_root, check=False)
    if result.returncode != 0:
        raise ReleaseError(f"Gradle {DISTRIBUTION_TASK} failed with exit code {result.returncode}")
    after = artifact_signature(zip_path)
    if after is None:
        raise ReleaseError(f"Gradle succeeded but did not produce {zip_path}")
    if before == after:
        raise ReleaseError(
            "Gradle returned success but the distribution ZIP did not change; "
            "refusing to package a possibly stale artifact"
        )
    return after


def _new_candidate_directory(output_root: Path, source_state: dict, api_level: dict) -> Path:
    output_root = output_root.resolve()
    output_root.mkdir(parents=True, exist_ok=True)
    stamp = source_state["commitShort"]
    dirty = "-dirty" if source_state["dirty"] else ""
    fingerprint = source_state["contentFingerprint"]["sha256"][:12]
    stem = f"tserver-{stamp}{dirty}-api{api_level['current']}-{fingerprint}"
    for index in range(1000):
        name = stem if index == 0 else f"{stem}-{index:02d}"
        candidate = output_root / name
        try:
            candidate.mkdir()
        except FileExistsError:
            continue
        return candidate
    raise ReleaseError(f"could not allocate a new candidate directory under {output_root}")


def _manifest_archive_record(zip_path: Path, source_root: Path, signature: tuple[int, int, str]) -> dict:
    try:
        relative = zip_path.resolve().relative_to(source_root.resolve()).as_posix()
    except ValueError:
        relative = str(zip_path.resolve())
    size, _mtime, sha256 = signature
    return {
        "source": relative,
        "bytes": size,
        "sha256": sha256,
    }


def _has_manifest(path: Path) -> bool:
    return (path / MANIFEST_NAME).is_file() or (path / "tserver" / MANIFEST_NAME).is_file()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=(
            "Rebuild the formal TServer distribution and unpack it into a new, "
            "manifested candidate directory. Existing distribution directories are never reused."
        )
    )
    parser.add_argument("--source", type=Path, default=Path("."), help="Git worktree root.")
    parser.add_argument(
        "--output-root",
        type=Path,
        default=DEFAULT_OUTPUT_ROOT,
        help=f"Parent for a new candidate directory (default: {DEFAULT_OUTPUT_ROOT}).",
    )
    parser.add_argument(
        "--engine-dir",
        type=Path,
        help="Official 1.15 runtime directory. Without it the project's normal auto-discovery is used.",
    )
    parser.add_argument("--offline", action="store_true", help="Pass --offline to Gradle.")
    args = parser.parse_args(argv)

    try:
        source_root = args.source.resolve()
        if not source_root.is_dir():
            raise ReleaseError(f"source root is not a directory: {source_root}")
        source_before = collect_source_state(source_root)
        api_level = parse_api_level(source_root)

        zip_path = source_root / DEFAULT_ZIP
        output_root = args.output_root
        if not output_root.is_absolute():
            output_root = source_root / output_root
        engine_dir = args.engine_dir
        if engine_dir is not None and not engine_dir.is_absolute():
            engine_dir = source_root / engine_dir

        zip_signature = _build_zip(
            source_root,
            zip_path,
            engine_dir.resolve() if engine_dir is not None else None,
            args.offline,
        )
        source_after = collect_source_state(source_root)
        if source_after != source_before:
            raise ReleaseError(
                "source state changed while Gradle was running; repeat packaging against a stable worktree"
            )
        if source_after["dirty"]:
            print(
                "WARNING: candidate contains uncommitted source changes. "
                "source.commit identifies only HEAD, not the working-tree content.",
                file=sys.stderr,
            )

        inspect_zip_abi(zip_path)
        candidate_root = _new_candidate_directory(output_root.resolve(), source_after, api_level)
        package_root = extract_distribution_zip(zip_path, candidate_root)
        archive_record = _manifest_archive_record(zip_path, source_root, zip_signature)
        manifest = build_manifest(
            package_root,
            source_after,
            api_level,
            archive_record,
            input_mode="gradle-package-distribution",
            rerun_tasks=True,
        )
        manifest_path = write_manifest(package_root, manifest)
        if not _has_manifest(candidate_root):
            raise ReleaseError("manifest was not written to the candidate")
        print(f"Candidate: {package_root}")
        print(f"Manifest:  {manifest_path}")
        print(
            "Source:    "
            f"commit={source_after['commit']} dirty={str(source_after['dirty']).lower()} "
            f"fingerprint={source_after['contentFingerprint']['sha256']}"
        )
        print(f"API level: {api_level['minimum']}..{api_level['current']}")
        print(f"ZIP:      {zip_path} sha256={archive_record['sha256']}")
        print("Verify:   python scripts/verify-release.py " + str(package_root))
        return 0
    except ReleaseError as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
