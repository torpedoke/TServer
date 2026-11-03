"""Tests for release candidate packaging and read-only verification helpers."""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from release_common import (  # noqa: E402
    MANIFEST_NAME,
    ReleaseError,
    build_manifest,
    collect_source_state,
    inspect_package_abi,
    parse_api_level,
    verify_package,
    write_manifest,
)


def run_git(root: Path, *args: str) -> None:
    result = subprocess.run(
        ["git", "-C", str(root), *args],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=False,
    )
    if result.returncode != 0:
        raise AssertionError(result.stderr.decode("utf-8", errors="replace"))


def make_repo(root: Path) -> None:
    run_git(root, "init", "-q")
    run_git(root, "config", "user.email", "release-test@example.invalid")
    run_git(root, "config", "user.name", "Release Test")
    (root / ".gitignore").write_text(
        "build/\ndist/\nout/\n.testlab/\n.gradle/\n.kotlin/\n__pycache__/\n",
        encoding="utf-8",
    )
    (root / "build.gradle.kts").write_text('version = "0.1.0"\n', encoding="utf-8")
    api = root / "server-api/src/main/kotlin/tserver/api/PluginApiLevel.kt"
    api.parent.mkdir(parents=True)
    api.write_text(
        "package tserver.api\n"
        "object PluginApiLevel {\n"
        "    const val CURRENT: Int = 8\n"
        "    const val MINIMUM: Int = 6\n"
        "}\n",
        encoding="utf-8",
    )
    run_git(root, "add", ".")
    run_git(root, "commit", "-qm", "fixture")


def add_jar_bytes(jar_path: Path, entries: dict[str, bytes]) -> None:
    jar_path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(jar_path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, value in entries.items():
            archive.writestr(name, value)


def make_package(package_root: Path, *, stale: bool = False) -> None:
    package_root.mkdir(parents=True)
    (package_root / "bin").mkdir()
    (package_root / "bin/tserver").write_text("#!/bin/sh\n", encoding="utf-8")
    (package_root / "maps").mkdir()
    (package_root / "maps/README.txt").write_text("maps\n", encoding="utf-8")
    api_entries = {} if stale else {"tserver/api/PluginApiLevel.class": b"fixture-api-class"}
    add_jar_bytes(package_root / "lib/server-api-0.1.0.jar", api_entries)
    headless_entries = (
        {"tserver/headless/official115/Official115Adapter.class": b"stale-adapter"}
        if stale
        else {
            "tserver/headless/official115/Official115Adapter.class":
                b"fixture\0registrationCapacity\0",
            "tserver/headless/official115/TrackedRoomRequestQueue.class": b"fixture-queue",
            "tserver/headless/official115/RoomRequestReceiptLedger.class": b"fixture-ledger",
        }
    )
    add_jar_bytes(package_root / "lib/game-headless-0.1.0.jar", headless_entries)


def write_fixture_manifest(
    repo: Path,
    package_root: Path,
    source_state: dict | None = None,
    api_level: dict | None = None,
) -> dict:
    state = source_state or collect_source_state(repo)
    level = api_level or parse_api_level(repo)
    manifest = build_manifest(
        package_root,
        state,
        level,
        {
            "source": "server-launcher/build/distributions/tserver.zip",
            "bytes": 123,
            "sha256": "0" * 64,
        },
        input_mode="test",
        rerun_tasks=True,
    )
    write_manifest(package_root, manifest)
    return manifest


class ReleaseDistributionTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        make_repo(self.root)
        self.package = self.root / "dist/candidates/candidate/tserver"
        make_package(self.package)

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_fingerprint_excludes_generated_and_manifest_outputs(self) -> None:
        before = collect_source_state(self.root)
        for relative in ("dist/generated.bin", "build/generated.bin", ".testlab/generated.bin"):
            path = self.root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(relative.encode("utf-8"))
        write_fixture_manifest(self.root, self.package)
        after = collect_source_state(self.root)
        self.assertEqual(before["contentFingerprint"], after["contentFingerprint"])
        self.assertFalse(after["dirty"])

    def test_valid_package_verifies_and_records_identity(self) -> None:
        source = collect_source_state(self.root)
        manifest = write_fixture_manifest(self.root, self.package, source)
        result = verify_package(self.package)
        self.assertEqual(8, manifest["apiLevel"]["current"])
        self.assertEqual(source["commit"], manifest["source"]["commit"])
        self.assertFalse(manifest["source"]["dirty"])
        self.assertGreaterEqual(result["fileCount"], 4)
        self.assertEqual(2, result["jarCount"])
        self.assertEqual("MATCH", verify_package(self.package, self.root)["sourceCheck"]["result"])

    def test_tampered_file_fails(self) -> None:
        write_fixture_manifest(self.root, self.package)
        (self.package / "maps/README.txt").write_text("tampered\n", encoding="utf-8")
        with self.assertRaisesRegex(ReleaseError, "hash/size mismatch"):
            verify_package(self.package)

    def test_missing_manifest_fails(self) -> None:
        with self.assertRaisesRegex(ReleaseError, "missing release-manifest.json"):
            verify_package(self.package)

    def test_dirty_manifest_cannot_claim_commit_proves_worktree(self) -> None:
        source_file = self.root / "src/example.py"
        source_file.parent.mkdir()
        source_file.write_text("value = 1\n", encoding="utf-8")
        state = collect_source_state(self.root)
        state["headCommitProvesWorkingTree"] = True
        write_fixture_manifest(self.root, self.package, state)
        with self.assertRaisesRegex(ReleaseError, "headCommitProvesWorkingTree"):
            verify_package(self.package)

    def test_extra_file_fails(self) -> None:
        write_fixture_manifest(self.root, self.package)
        (self.package / "maps/extra.txt").write_text("extra\n", encoding="utf-8")
        with self.assertRaisesRegex(ReleaseError, "unexpected files"):
            verify_package(self.package)

    def test_stale_abi_fails_even_when_manifest_hashes_are_refreshed(self) -> None:
        stale_package = self.root / "dist/candidates/stale/tserver"
        make_package(stale_package, stale=True)
        with self.assertRaisesRegex(ReleaseError, "PluginApiLevel"):
            write_fixture_manifest(self.root, stale_package)
        with self.assertRaisesRegex(ReleaseError, "PluginApiLevel"):
            inspect_package_abi(stale_package)

    def test_source_content_change_fails_current_source_check(self) -> None:
        write_fixture_manifest(self.root, self.package)
        (self.root / "build.gradle.kts").write_text('version = "0.2.0"\n', encoding="utf-8")
        with self.assertRaisesRegex(ReleaseError, "dirty state mismatch|fingerprint"):
            verify_package(self.package, self.root)

    def test_dirty_state_is_recorded_without_claiming_commit_proves_it(self) -> None:
        source_file = self.root / "src/example.py"
        source_file.parent.mkdir()
        source_file.write_text("value = 1\n", encoding="utf-8")
        state = collect_source_state(self.root)
        self.assertTrue(state["dirty"])
        self.assertFalse(state["headCommitProvesWorkingTree"])
        manifest = write_fixture_manifest(self.root, self.package, state)
        self.assertTrue(manifest["source"]["dirty"])
        self.assertFalse(manifest["source"]["headCommitProvesWorkingTree"])
        verify_package(self.package, self.root)

    def test_credential_like_package_path_fails(self) -> None:
        credential = self.package / "ssh-local/credentials"
        credential.parent.mkdir()
        credential.write_text("not-a-real-secret\n", encoding="utf-8")
        with self.assertRaisesRegex(ReleaseError, "credential-like"):
            write_fixture_manifest(self.root, self.package)

    def test_nonempty_config_token_fails(self) -> None:
        config = self.package / "config/web.properties"
        config.parent.mkdir()
        config.write_text("web.token=0123456789abcdef\n", encoding="utf-8")
        with self.assertRaisesRegex(ReleaseError, "credential"):
            write_fixture_manifest(self.root, self.package)

    def test_manifest_is_deterministic_for_identical_records_except_timestamp(self) -> None:
        first = write_fixture_manifest(self.root, self.package)
        second = write_fixture_manifest(self.root, self.package)
        first.pop("createdAt")
        second.pop("createdAt")
        self.assertEqual(first, second)

    def test_existing_real_stale_distribution_is_rejected(self) -> None:
        repository_root = SCRIPT_DIR.parent
        stale = repository_root / "dist/single-20261102-212220/tserver"
        if not stale.is_dir():
            self.skipTest("historical stale distribution is not present")
        with self.assertRaisesRegex(ReleaseError, "missing release-manifest.json"):
            verify_package(stale)
        with self.assertRaisesRegex(ReleaseError, "PluginApiLevel"):
            inspect_package_abi(stale)

    def test_fixed_teams_is_in_the_release_plugin_set(self) -> None:
        repository_root = SCRIPT_DIR.parent
        convention = (
            repository_root
            / "build-logic/conventions/src/main/kotlin/tserver.application.gradle.kts"
        )
        text = convention.read_text(encoding="utf-8")
        self.assertIn('project(":plugin-fixed-teams")', text)
        self.assertIn('"plugin-fixed-teams" to "tserver-fixed-teams.jar"', text)
        self.assertIn('tasks.register("packageDistribution")', text)

    def test_package_cli_has_no_prebuilt_zip_shortcut(self) -> None:
        result = subprocess.run(
            [
                sys.executable,
                "-X",
                "utf8",
                str(SCRIPT_DIR / "release-candidate.py"),
                "--source",
                str(self.root),
                "--skip-build",
            ],
            cwd=self.root,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            check=False,
        )
        self.assertNotEqual(0, result.returncode)
        self.assertIn("unrecognized arguments: --skip-build", result.stderr)

    def test_package_cli_has_no_custom_zip_argument(self) -> None:
        result = subprocess.run(
            [
                sys.executable,
                "-X",
                "utf8",
                str(SCRIPT_DIR / "release-candidate.py"),
                "--source",
                str(self.root),
                "--zip",
                str(self.root / "old.zip"),
            ],
            cwd=self.root,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            check=False,
        )
        self.assertNotEqual(0, result.returncode)
        self.assertIn("unrecognized arguments: --zip", result.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
