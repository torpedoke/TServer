import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

import game_expansion as tool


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
