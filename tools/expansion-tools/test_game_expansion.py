import contextlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
from pathlib import Path
from queue import Queue
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import unittest
import zipfile

import game_expansion as tool
import serve_expansion


class ExpansionToolsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="expansion-tools-test-")
        self.root = Path(self.temporary.name)
        self.mod = self.root / "input-mod"
        self.mod.mkdir()
        (self.mod / "mod-info.txt").write_text("[mod]\ntitle: Example\n", "utf-8")
        (self.mod / "folder").mkdir()
        (self.mod / "folder" / "unit.ini").write_text("[core]\nname: example\n", "utf-8")
        self.theme = self.root / "input-theme"
        self.theme.mkdir()
        for image in ("cover.jpg", "slot.png", "frame.png", "slot-frame.png"):
            (self.theme / image).write_bytes(image.encode("ascii"))
        (self.theme / "theme.toml").write_text('''[theme]
id = "example-theme"
name = "Example"
version = "1.0.0"
[personalization]
platformPackId = "22222222-2222-2222-2222-222222222222"
[personalization.slots."room.player.card.background".variants.aurora]
image = "cover.jpg"
[personalization.slots."room.player.slot.background".variants.tides]
image = "slot.png"
[personalization.slots."room.player.frame".variants.gold]
borderColor = "#FFD700"
avatarFrameImage = "frame.png"
[personalization.slots."room.player.slot.frame".variants.brass.slotBorder]
image = "slot-frame.png"
slicePx = 32
edgeDp = 8
''', "utf-8")

    def tearDown(self):
        self.temporary.cleanup()

    def build(self, output="game.zip", version="1.0.0"):
        args = type("Args", (), dict(game_app_id="11111111-1111-1111-1111-111111111111", name="Example game",
                    version=version, mod=["example=" + str(self.mod)], theme=str(self.theme), output=str(self.root / output)))()
        with contextlib.redirect_stdout(io.StringIO()): tool.build(args)
        return self.root / output

    def prepare(self, archive, home="server"):
        args = type("Args", (), dict(archive=str(archive), home=str(self.root / home), platform_url=None, spec_pointer=None))()
        out = io.StringIO()
        with contextlib.redirect_stdout(out): tool.prepare(args)
        return Path(out.getvalue().strip())

    def test_build_and_prepare_use_identical_immutable_content_and_art(self):
        archive = self.build()
        spec_path = self.prepare(archive)
        spec = json.loads(spec_path.read_text("utf-8"))
        self.assertEqual(tool.sha(archive), spec["contentRevision"])
        self.assertEqual(["example"], spec["enabledMods"])
        self.assertEqual(spec["mods"][0]["treeSha256"], tool.tree_sha(spec_path.parent / "mods/example"))
        self.assertEqual(tool.sha(archive), tool.sha(spec_path.parent / "content.zip"))
        self.assertTrue((spec_path.parent / "theme/theme.toml").is_file())
        self.assertFalse((self.root / "server/mods").exists())
        self.assertEqual(spec_path, self.prepare(archive))
        publication = json.loads(archive.with_suffix(".publish.json").read_text("utf-8"))
        self.assertEqual("22222222-2222-2222-2222-222222222222", publication["expansion_binding"]["art_binding"]["pack_id"])
        release = publication["art_release"]
        self.assertEqual({
            "room.player.card.background": "aurora",
            "room.player.slot.background": "tides",
            "room.player.frame": "gold",
            "room.player.slot.frame": "brass",
        }, {variant["slot"]: variant["variant_id"] for variant in release["variants"]})
        expected_images = ("cover.jpg", "slot.png", "frame.png", "slot-frame.png")
        self.assertEqual({name: tool.sha(self.theme / name) for name in expected_images}, release["assets"])

    def test_reproducible_archive_and_same_version_cannot_change_content(self):
        one = self.build()
        two = self.build("same.zip")
        self.assertEqual(one.read_bytes(), two.read_bytes())
        (self.mod / "folder/unit.ini").write_text("changed", "utf-8")
        with self.assertRaisesRegex(ValueError, "different content"): self.build("changed.zip")
        self.assertTrue(self.build("next.zip", "1.0.1").exists())

    def test_direct_sync_serves_only_the_frozen_approved_zip(self):
        archive = self.build()
        original = archive.read_bytes()
        spec, artifact = tool.prepare_archive(archive, self.root / "standalone", None)
        frozen = self.root / "snapshot.zip"
        serve_expansion.snapshot(spec.parent / "content.zip", frozen, artifact)
        # The published path may change once the running service owns its verified copy.
        (spec.parent / "content.zip").write_bytes(b"not the approved bytes")

        with serve_expansion.ExpansionServer(("127.0.0.1", 0), frozen, artifact) as server:
            worker = threading.Thread(target=server.serve_forever)
            worker.start()
            try:
                def exchange(kind, payload=b"", magic=b"TXJSMD4\n"):
                    with socket.create_connection(server.server_address, timeout=2) as client:
                        client.sendall(magic + struct.pack("!II", len(payload), kind) + payload)
                        with client.makefile("rb") as response:
                            return response.read()

                def read_frame(data):
                    length, kind = struct.unpack("!II", data[:8])
                    self.assertEqual(length, len(data) - 8)
                    return kind, io.BytesIO(data[8:])

                def read_string(stream):
                    length = struct.unpack("!I", stream.read(4))[0]
                    return stream.read(length).decode("utf-8")

                kind, manifest = read_frame(exchange(1))
                self.assertEqual(2, kind)
                self.assertEqual(4, struct.unpack("!I", manifest.read(4))[0])
                self.assertEqual("176", read_string(manifest))
                self.assertEqual("expansion:" + artifact["sha256"], read_string(manifest))
                self.assertEqual("ready", read_string(manifest))
                self.assertEqual((False, -1, 0), struct.unpack("!?qI", manifest.read(13)))
                self.assertTrue(read_string(manifest))
                self.assertEqual("unavailable", read_string(manifest))
                self.assertEqual(4, struct.unpack("!I", manifest.read(4))[0])
                self.assertEqual(artifact["sha256"], read_string(manifest))
                self.assertEqual(artifact["name"], read_string(manifest))
                self.assertEqual("application/vnd.rwjs.game-expansion+zip", read_string(manifest))
                self.assertEqual(artifact["version"], read_string(manifest))
                self.assertEqual(len(original), struct.unpack("!q", manifest.read(8))[0])
                digest = bytes.fromhex(artifact["sha256"])
                self.assertEqual(digest, manifest.read())

                for offset in (0, 30, len(original)):
                    with self.subTest(offset=offset):
                        kind, body = read_frame(exchange(3, struct.pack("!32sq", digest, offset)))
                        self.assertEqual(5, kind)
                        self.assertEqual((len(original), offset, digest), struct.unpack("!qq32s", body.read(48)))
                        self.assertEqual(original[offset:], body.read())

                for kind, payload, expected in (
                    (3, struct.pack("!32sq", bytes(32), 0), "NOT_FOUND"),
                    (3, struct.pack("!32sq", digest, -1), "BAD_REQUEST"),
                    (3, struct.pack("!32sq", digest, len(original) + 1), "BAD_REQUEST"),
                    (1, b"unexpected payload", "BAD_REQUEST"),
                    *((kind, b"", "BAD_REQUEST") for kind in (6, 8, 9, 11, 13, 14)),
                ):
                    with self.subTest(kind=kind, status=expected):
                        kind, body = read_frame(exchange(kind, payload))
                        self.assertEqual(4, kind)
                        self.assertEqual(expected, read_string(body))

                for prefix in (b"TXJSMD3\n", b"\x00\x00\x00\x00\x00\x00\x00\xa0"):
                    with self.subTest(prefix=prefix):
                        try:
                            self.assertEqual(b"", exchange(1, magic=prefix))
                        except ConnectionResetError:
                            pass
                with socket.create_connection(server.server_address, timeout=2) as stalled:
                    stalled.sendall(b"TXJS")
                    server.shutdown()
                    server.server_close()
                    try:
                        self.assertEqual(b"", stalled.recv(1))
                    except ConnectionResetError:
                        pass
            finally:
                server.shutdown()
                worker.join(timeout=2)
                self.assertFalse(worker.is_alive())

    def test_direct_sync_cli_launches_only_with_platform_approval(self):
        archive = self.build()
        publication = json.loads(archive.with_suffix(".publish.json").read_text("utf-8"))
        approved = dict(publication["expansion_binding"])
        approved["sha256"] = "0" * 64
        expected_path = "/api/v1/games/" + publication["game_app_id"]
        paths = []

        class Platform(BaseHTTPRequestHandler):
            def do_GET(self):
                paths.append(self.path)
                response = json.dumps({"data": {
                    "app_id": publication["game_app_id"], "expansion_binding": approved,
                }}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Length", str(len(response)))
                self.end_headers()
                self.wfile.write(response)

            def log_message(self, *args):
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), Platform) as platform:
            worker = threading.Thread(target=platform.serve_forever)
            worker.start()
            try:
                command = [sys.executable, str(Path(serve_expansion.__file__).resolve()),
                           "--archive", str(archive), "--home", str(self.root / "cli"),
                           "--platform-url", f"http://127.0.0.1:{platform.server_port}",
                           "--bind", "127.0.0.1", "--port", "0"]
                refused = subprocess.run(command, capture_output=True, text=True, timeout=15)
                self.assertEqual(1, refused.returncode, refused.stderr)
                self.assertIn("Approved platform expansion differs", refused.stderr)
                self.assertEqual("", refused.stdout)
                self.assertEqual([expected_path], paths)
                approved.update(publication["expansion_binding"])
                startup = Queue()
                with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as running:
                    reader = threading.Thread(target=lambda: startup.put(running.stdout.readline()), daemon=True)
                    reader.start()
                    try:
                        line = startup.get(timeout=15)
                        self.assertRegex(line, r"^Direct v4 expansion listening on 127\.0\.0\.1 port [0-9]+ ")
                        port = int(line.split()[7])
                        with socket.create_connection(("127.0.0.1", port), timeout=2) as client:
                            client.sendall(b"TXJSMD4\n" + struct.pack("!II", 0, 1))
                            with client.makefile("rb") as response:
                                _, kind = struct.unpack("!II", response.read(8))
                                self.assertEqual(2, kind)
                    finally:
                        running.terminate()
                        running.wait(timeout=5)
                        reader.join(timeout=2)
                self.assertEqual([expected_path, expected_path], paths)
            finally:
                platform.shutdown()
                worker.join(timeout=2)
                self.assertFalse(worker.is_alive())

    def test_archive_tampering_never_commits_a_prepared_spec(self):
        original = self.build()
        broken = self.root / "broken.zip"
        with zipfile.ZipFile(original) as src, zipfile.ZipFile(broken, "w") as out:
            for item in src.infolist(): out.writestr(item, b"bad" if item.filename == "mods/example.rwmod" else src.read(item))
        with self.assertRaises(ValueError): self.prepare(broken)
        self.assertFalse(list((self.root / "server").rglob("prepared.json")))

    def test_zip_paths_case_collisions_and_links_are_rejected(self):
        for index, names in enumerate((["../escape"], ["a", "A"], ["CON.txt"], ["file:stream"], ["folder\\file"])):
            archive = self.root / f"unsafe-{index}.zip"
            with zipfile.ZipFile(archive, "w") as out:
                for name in names:
                    info = zipfile.ZipInfo(); info.filename = name; out.writestr(info, b"x")
            with self.assertRaises(ValueError): tool.extract(archive, self.root / f"out-{index}")
        archive = self.root / "link.zip"
        with zipfile.ZipFile(archive, "w") as out:
            info = zipfile.ZipInfo("link"); info.external_attr = 0o120777 << 16; out.writestr(info, "target")
        with self.assertRaises(ValueError): tool.extract(archive, self.root / "link-out")

    def test_version_text_is_exact_and_cache_tampering_is_not_reused(self):
        archive = self.build()
        spec = self.prepare(archive)
        (spec.parent / "mods/example/mod-info.txt").write_text("tampered", "utf-8")
        with self.assertRaisesRegex(ValueError, "damaged"): self.prepare(archive)
        folder = self.root / "version"
        folder.mkdir()
        for text in (" 1.0", "1.0\n2.0", "\ufeff1.0", ""):
            (folder / "version.txt").write_text(text, "utf-8")
            with self.assertRaises(ValueError): tool.read_version(folder)

    def test_retry_rebuilds_cached_spec_from_verified_archive(self):
        archive = self.build()
        spec = self.prepare(archive)
        canonical = spec.read_bytes()
        for stale in (b"{", b'{"artifact":{"version":"wrong"}}', None):
            with self.subTest(stale=stale):
                if stale is None:
                    spec.unlink()
                else:
                    spec.write_bytes(stale)
                self.assertEqual(self.prepare(archive), spec)
                self.assertEqual(spec.read_bytes(), canonical)

        # Even a link to an ordinary file must not receive the replacement bytes.
        external = self.root / "external.json"
        external.write_bytes(b"keep")
        spec.unlink()
        spec.hardlink_to(external)
        self.prepare(archive)
        self.assertEqual(external.read_bytes(), b"keep")
        self.assertEqual(spec.read_bytes(), canonical)


if __name__ == "__main__": unittest.main()
