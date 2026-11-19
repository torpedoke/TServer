"""Tests for release candidate packaging and read-only verification helpers."""

from __future__ import annotations

import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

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
    scan_sensitive_package,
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


def write_api_source(root: Path, current: str = "8", minimum: str = "6") -> Path:
    api = root / "server-api/src/main/kotlin/tserver/api/PluginApiLevel.kt"
    api.parent.mkdir(parents=True, exist_ok=True)
    api.write_text(
        "package tserver.api\n"
        "object PluginApiLevel {\n"
        f"    const val CURRENT: Int = {current}\n"
        f"    const val MINIMUM: Int = {minimum}\n"
        "}\n",
        encoding="utf-8",
    )
    return api


def make_repo(root: Path) -> None:
    run_git(root, "init", "-q")
    run_git(root, "config", "user.email", "release-test@example.invalid")
    run_git(root, "config", "user.name", "Release Test")
    (root / ".gitignore").write_text(
        "build/\ndist/\nout/\n.testlab/\n.gradle/\n.kotlin/\n__pycache__/\n",
        encoding="utf-8",
    )
    (root / "build.gradle.kts").write_text('version = "0.1.0"\n', encoding="utf-8")
    write_api_source(root)  # Keep the historical numeric-range fixture.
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


class ParseApiLevelTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def test_historical_numeric_range(self) -> None:
        api = write_api_source(self.root)
        self.assertEqual(
            {"current": 8, "minimum": 6, "source": api.relative_to(self.root).as_posix()},
            parse_api_level(self.root),
        )

    def test_minimum_alias_follows_current(self) -> None:
        for current in (12, 13):
            with self.subTest(current=current):
                write_api_source(self.root, str(current), "CURRENT")
                level = parse_api_level(self.root)
                self.assertEqual(current, level["current"])
                self.assertEqual(current, level["minimum"])

    def test_alias_with_line_comment_and_semicolon(self) -> None:
        write_api_source(self.root, "12; // baseline", "CURRENT // same generation only")
        self.assertEqual(12, parse_api_level(self.root)["minimum"])

    def test_unsupported_constants_are_rejected_not_partially_parsed(self) -> None:
        invalid = (
            ("CURRENT", "CURRENT"), ("MINIMUM", "12"), ("BASELINE", "CURRENT"),
            ("12", "BASELINE"), ("12", "MINIMUM"), ("12", "PluginApiLevel.CURRENT"),
            ("12 + 1", "12"), ("12", "CURRENT - 1"), ("12", "11 + 1"),
            ("12L", "12"), ("12", "12.0"), ("12", "-1"), ("12", "CURRENTLY"),
        )
        for current, minimum in invalid:
            with self.subTest(current=current, minimum=minimum):
                write_api_source(self.root, current, minimum)
                with self.assertRaisesRegex(ReleaseError, "cannot parse PluginApiLevel"):
                    parse_api_level(self.root)

    def test_minimum_above_current_is_rejected(self) -> None:
        write_api_source(self.root, "12", "13")
        with self.assertRaisesRegex(ReleaseError, "minimum 13 exceeds current 12"):
            parse_api_level(self.root)

    def test_missing_or_duplicate_baseline_is_rejected(self) -> None:
        with self.assertRaisesRegex(ReleaseError, "missing"):
            parse_api_level(self.root)
        api = write_api_source(self.root, "12", "CURRENT")
        text = api.read_text(encoding="utf-8")
        api.write_text(text.replace("    const val MINIMUM: Int = CURRENT\n", ""), encoding="utf-8")
        with self.assertRaisesRegex(ReleaseError, "PluginApiLevel.MINIMUM"):
            parse_api_level(self.root)
        api.write_text(text + "const val CURRENT: Int = 13\n", encoding="utf-8")
        with self.assertRaisesRegex(ReleaseError, "PluginApiLevel.CURRENT"):
            parse_api_level(self.root)


class JsonCredentialScanTest(unittest.TestCase):
    """Pure release-scanner regressions; only synthetic config files are inspected."""

    sentinel = "synthetic-audit-value-never-echo"
    relative = "config/settings.json"

    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.package = Path(self.temp.name)
        self.config = self.package / self.relative
        self.config.parent.mkdir()

    def write_config(self, value: str | bytes) -> None:
        self.config.write_bytes(value.encode("utf-8") if isinstance(value, str) else value)

    def assert_rejected(self, value: str | bytes, expected: str = "credential") -> None:
        self.write_config(value)
        with self.assertRaises(ReleaseError) as raised:
            scan_sensitive_package(self.package)
        message = str(raised.exception)
        self.assertIn(self.relative, message)
        self.assertIn(expected.lower(), message.lower())
        self.assertNotIn(self.sentinel, message)
        self.assertNotIn(str(self.package), message)

    def test_compact_json_secret_is_rejected(self) -> None:
        self.assert_rejected(json.dumps({"token": self.sentinel}, separators=(",", ":")))

    def test_secret_after_nonsecret_field_is_rejected(self) -> None:
        self.assert_rejected(json.dumps({"enabled": True, "token": self.sentinel}))

    def test_nested_object_secret_is_rejected(self) -> None:
        self.assert_rejected(json.dumps({"control": {"token": self.sentinel}}))

    def test_secret_in_array_object_is_rejected(self) -> None:
        self.assert_rejected(json.dumps({"controls": [False, {"token": self.sentinel}]}))

    def test_secret_in_top_level_array_is_rejected(self) -> None:
        self.assert_rejected(json.dumps([{"token": self.sentinel}]))

    def test_escaped_secret_key_is_rejected(self) -> None:
        self.assert_rejected('{"to\\u006ben":' + json.dumps(self.sentinel) + '}')

    def test_duplicate_key_cannot_hide_earlier_secret_with_empty_value(self) -> None:
        self.assert_rejected('{"token":' + json.dumps(self.sentinel) + ',"token":""}')

    def test_nested_duplicate_key_cannot_hide_earlier_secret_with_null(self) -> None:
        self.assert_rejected('{"items":[{"token":' + json.dumps(self.sentinel) + ',"token":null}]}')

    def test_existing_sensitive_key_forms_are_rejected(self) -> None:
        for key in ("web.token", "access_key", "api-key", "credential", "passwd", "private_key", "secret", "TOKEN"):
            with self.subTest(key=key):
                self.assert_rejected(json.dumps({key: self.sentinel}))

    def test_nonempty_sensitive_containers_are_rejected(self) -> None:
        for value in ([self.sentinel], {"enabled": True}, [None], {"token": ""}):
            with self.subTest(value_type=type(value).__name__):
                self.assert_rejected(json.dumps({"token": value}))

    def test_sensitive_numbers_and_booleans_are_rejected(self) -> None:
        for value in (0, 1, -1, 1.5, True, False):
            with self.subTest(value=value):
                self.assert_rejected(json.dumps({"token": value}))

    def test_malformed_json_is_rejected_without_echoing_content(self) -> None:
        for value in ('{"label":"' + self.sentinel + '"', '{"label":"' + self.sentinel + '",}', '["' + self.sentinel + '",]'):
            with self.subTest(shape=value[:1]):
                self.assert_rejected(value, "JSON")

    def test_invalid_utf8_is_rejected_without_echoing_content(self) -> None:
        self.assert_rejected(b'{"label":"' + self.sentinel.encode("ascii") + b'\xff"}', "UTF")

    def test_utf8_bom_secret_is_rejected(self) -> None:
        self.assert_rejected(b"\xef\xbb\xbf" + json.dumps({"token": self.sentinel}).encode("utf-8"))

    def test_null_empty_and_existing_placeholder_values_are_allowed(self) -> None:
        values = (None, "", "null", "none", "changeme", "change_me", "<redacted>", "redacted", "REDACTED")
        for value in values:
            with self.subTest(value=value):
                self.write_config(json.dumps({"token": value}))
                scan_sensitive_package(self.package)

    def test_empty_sensitive_containers_are_allowed(self) -> None:
        for value in ([], {}):
            with self.subTest(value_type=type(value).__name__):
                self.write_config(json.dumps({"token": value}))
                scan_sensitive_package(self.package)

    def test_ordinary_nested_values_remain_allowed(self) -> None:
        self.write_config(json.dumps({
            "enabled": True,
            "retries": 0,
            "threshold": 1.5,
            "items": [False, 2, None, {"label": self.sentinel}],
        }))
        scan_sensitive_package(self.package)

    def test_sensitive_key_matching_is_not_broadened(self) -> None:
        self.write_config(json.dumps({key: self.sentinel for key in ("tokenHint", "mytoken", "tokens", "secretEnabled")}))
        scan_sensitive_package(self.package)

    def test_safe_utf8_bom_json_is_allowed(self) -> None:
        self.write_config(b"\xef\xbb\xbf" + json.dumps({"token": "", "label": "safe"}).encode("utf-8"))
        scan_sensitive_package(self.package)

    def test_pretty_json_secret_control_is_rejected(self) -> None:
        self.assert_rejected(json.dumps({"token": self.sentinel}, indent=2))

    def test_properties_secret_control_is_rejected(self) -> None:
        self.relative = "config/settings.properties"
        self.config = self.package / self.relative
        self.assert_rejected("web.token=" + self.sentinel + "\n")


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

    def test_same_level_alias_release_verifies_against_source(self) -> None:
        write_api_source(self.root, "12", "CURRENT")
        manifest = write_fixture_manifest(self.root, self.package)
        result = verify_package(self.package, self.root)
        self.assertEqual(12, manifest["apiLevel"]["current"])
        self.assertEqual(12, manifest["apiLevel"]["minimum"])
        self.assertEqual(manifest["apiLevel"], result["apiLevel"])
        self.assertEqual("MATCH", result["sourceCheck"]["result"])

    def test_historical_manifest_is_not_relabelled_after_source_baseline_changes(self) -> None:
        manifest = write_fixture_manifest(self.root, self.package)
        before = (self.package / MANIFEST_NAME).read_bytes()
        write_api_source(self.root, "12", "CURRENT")
        self.assertEqual(manifest["apiLevel"], verify_package(self.package)["apiLevel"])
        self.assertEqual(before, (self.package / MANIFEST_NAME).read_bytes())
        with self.assertRaisesRegex(ReleaseError, "dirty state mismatch|fingerprint"):
            verify_package(self.package, self.root)

    def test_source_api_mismatch_fails_even_with_matching_source_fingerprint(self) -> None:
        old_level = parse_api_level(self.root)
        write_api_source(self.root, "12", "CURRENT")
        write_fixture_manifest(self.root, self.package, api_level=old_level)
        with self.assertRaisesRegex(ReleaseError, "source API level"):
            verify_package(self.package, self.root)

    def load_probe(self, filename: str):
        spec = importlib.util.spec_from_file_location("release_probe_test", SCRIPT_DIR / filename)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        return module

    def test_public_probe_uses_current_source_only_for_install_dist(self) -> None:
        probe = self.load_probe("test-public-capabilities.py")
        with patch.object(probe, "ROOT", self.root):
            for current in (12, 13):
                write_api_source(self.root, str(current), "CURRENT")
                self.assertEqual(current, probe.probe_api_level(self.root / "server-launcher/build/install/tserver"))
            with self.assertRaisesRegex(ReleaseError, "missing release-manifest.json"):
                probe.probe_api_level(self.package)

    def test_public_probe_uses_verified_candidate_level_without_relabelling(self) -> None:
        probe = self.load_probe("test-public-capabilities.py")
        write_fixture_manifest(self.root, self.package)
        before = (self.package / MANIFEST_NAME).read_bytes()
        write_api_source(self.root, "12", "CURRENT")
        with patch.object(probe, "ROOT", self.root):
            self.assertEqual(8, probe.probe_api_level(self.package))
            self.assertEqual(before, (self.package / MANIFEST_NAME).read_bytes())
            (self.package / "maps/README.txt").write_text("tampered\n", encoding="utf-8")
            with self.assertRaisesRegex(ReleaseError, "hash/size mismatch"):
                probe.probe_api_level(self.package)

    def test_basic_probe_uses_verified_level_and_retains_sdk_and_hash_checks(self) -> None:
        probe = self.load_probe("test-basic-room-features.py")
        engine = self.package / "engine/official115"
        maps = engine / "assets/maps/skirmish"
        maps.mkdir(parents=True)
        (engine / "game-lib.jar").write_bytes(b"fixture-engine-not-executed")
        (maps / "[p2]fixture.tmx").write_text("fixture-map-not-executed", encoding="utf-8")
        sdk = self.root / "dist/sdk.jar"
        add_jar_bytes(sdk, {"tserver/api/PluginApiLevel.class": b"fixture-api-class"})
        write_api_source(self.root, "12", "CURRENT")
        write_fixture_manifest(self.root, self.package)
        write_api_source(self.root, "13", "CURRENT")
        run = self.root / ".testlab/probe-inputs"
        run.mkdir(parents=True)
        args = SimpleNamespace(install_dir=self.package, engine_dir=engine, sdk=sdk, official_map=None)
        with patch.object(probe, "ROOT", self.root):
            self.assertEqual(12, probe.verify_inputs(args, run)[-1])
            add_jar_bytes(sdk, {"tserver/api/PluginApiLevel.class": b"different-api-class"})
            with self.assertRaisesRegex(AssertionError, "SDK public classes differ"):
                probe.verify_inputs(args, run)
            (engine / "game-lib.jar").write_bytes(b"tampered-engine")
            with self.assertRaisesRegex(ReleaseError, "hash/size mismatch"):
                probe.verify_inputs(args, run)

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

    def test_team_and_entry_plugins_are_in_the_release_plugin_set(self) -> None:
        repository_root = SCRIPT_DIR.parent
        convention = (
            repository_root
            / "build-logic/conventions/src/main/kotlin/tserver.application.gradle.kts"
        )
        text = convention.read_text(encoding="utf-8")
        self.assertIn('project(":plugin-fixed-teams")', text)
        self.assertIn('"plugin-fixed-teams" to "tserver-fixed-teams.jar"', text)
        self.assertIn('project(":plugin-entry-flow")', text)
        self.assertIn('"plugin-entry-flow" to "tserver-entry-flow.jar"', text)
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
