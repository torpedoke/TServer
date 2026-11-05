package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Official115ModsTest {
    @Test
    fun `missing later source leaves no copies and retry succeeds in same home`(@TempDir dir: Path) {
        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("mods"))
        Files.createDirectory(root.resolve("alpha"))
        Files.writeString(root.resolve("alpha/mod-info.txt"), "alpha")
        assertThrows(IllegalArgumentException::class.java) {
            Official115ModFiles.install(root, setOf("alpha", "beta"), home)
        }
        assertEquals(emptyList<String>(), enabledNames(home))
        Files.createDirectory(root.resolve("beta"))
        Files.writeString(root.resolve("beta/mod-info.txt"), "beta")
        assertEquals(listOf("alpha", "beta"),
            Official115ModFiles.install(root, setOf("alpha", "beta"), home).map { it.id })
        assertEquals(listOf("alpha", "beta"), enabledNames(home))
        assertNoStaging(home)
    }

    @Test
    fun `failed later publish rolls back only transaction directories and permits retry`(@TempDir dir: Path) {
        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("mods"))
        for (id in listOf("alpha", "beta")) {
            Files.createDirectory(root.resolve(id))
            Files.writeString(root.resolve("$id/mod-info.txt"), id)
        }
        val sentinel = home.resolve("assets/builtin_mods_enabled/mods_here_will_be_enabled_by_default.txt")
        Files.writeString(sentinel, "preserve")
        assertThrows(IOException::class.java) {
            Official115ModFiles.install(root, setOf("alpha", "beta"), home) { source, target ->
                if (target.fileName.toString() == "beta") throw IOException("simulated second move failure")
                Files.move(source, target)
            }
        }
        assertEquals(listOf(sentinel.fileName.toString()), enabledNames(home))
        assertEquals("preserve", Files.readString(sentinel))
        assertNoStaging(home)
        assertEquals(2, Official115ModFiles.install(root, setOf("alpha", "beta"), home).size)
    }

    @Test
    fun `failed first publish cleans staging and preserves unrelated directories`(@TempDir dir: Path) {
        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("mods"))
        Files.createDirectory(root.resolve("alpha"))
        Files.writeString(root.resolve("alpha/mod-info.txt"), "alpha")
        val unknown = home.resolve("unrelated")
        Files.createDirectory(unknown)
        Files.writeString(unknown.resolve("keep"), "keep")
        assertThrows(IOException::class.java) {
            Official115ModFiles.install(root, setOf("alpha"), home) { _, _ -> throw IOException("publish interrupted") }
        }
        assertEquals(emptyList<String>(), enabledNames(home))
        assertEquals("keep", Files.readString(unknown.resolve("keep")))
        assertNoStaging(home)
        assertEquals(1, Official115ModFiles.install(root, setOf("alpha"), home).size)
    }

    @Test
    fun `copy interruption and source changes clean staging before any publish`(@TempDir dir: Path) {
        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("mods"))
        Files.createDirectory(root.resolve("alpha"))
        Files.writeString(root.resolve("alpha/mod-info.txt"), "alpha")
        assertThrows(IOException::class.java) {
            Official115ModFiles.install(root, setOf("alpha"), home,
                copyFile = { _, _ -> throw IOException("copy interrupted") })
        }
        assertEquals(emptyList<String>(), enabledNames(home))
        assertNoStaging(home)
        assertThrows(IllegalArgumentException::class.java) {
            Official115ModFiles.install(root, setOf("alpha"), home, copyFile = { source, target ->
                Files.copy(source, target)
                Files.writeString(source, "changed during copy")
            })
        }
        assertEquals(emptyList<String>(), enabledNames(home))
        assertNoStaging(home)
        assertEquals(1, Official115ModFiles.install(root, setOf("alpha"), home).size)
    }

    @Test
    fun `official source may resolve inside a validated wrapper directory`(@TempDir dir: Path) {
        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("mods"))
        Files.createDirectories(root.resolve("alpha/package"))
        Files.writeString(root.resolve("alpha/mod-info.txt"), "alpha")
        Files.writeString(root.resolve("alpha/package/mod-info.txt"), "alpha")
        val mod = Official115ModFiles.install(root, setOf("alpha"), home).single()
        Official115ModFiles.verifyLoadedSource(home, mod, home.resolve("assets/builtin_mods_enabled/alpha/package"))
    }

    @Test
    fun `same id from builtin or other roots cannot attest the installed digest`(@TempDir dir: Path) {
        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("mods"))
        Files.createDirectory(root.resolve("mega_builders"))
        Files.writeString(root.resolve("mega_builders/mod-info.txt"), "fixture")
        val mod = Official115ModFiles.install(root, setOf("mega_builders"), home).single()
        val expected = home.resolve("assets/builtin_mods_enabled/mega_builders")
        Official115ModFiles.verifyLoadedSource(home, mod, expected)
        for (foreign in listOf(home.resolve("assets/builtin_mods/mega_builders"),
            home.resolve("mods/units/mega_builders"), root.resolve("mega_builders"),
            home.resolve("assets/builtin_mods_enabled/mega_builders-other"))) {
            Files.createDirectories(foreign)
            Files.writeString(foreign.resolve("mod-info.txt"), "fixture")
            assertThrows(IllegalArgumentException::class.java) { Official115ModFiles.verifyLoadedSource(home, mod, foreign) }
        }
        Files.writeString(expected.resolve("mod-info.txt"), "modified")
        assertThrows(IllegalArgumentException::class.java) { Official115ModFiles.verifyLoadedSource(home, mod, expected) }
    }

    private fun enabledNames(home: Path): List<String> = Files.list(home.resolve("assets/builtin_mods_enabled"))
        .use { paths -> paths.map { it.fileName.toString() }.sorted().toList() }

    private fun assertNoStaging(home: Path) {
        assertTrue(Files.list(home).use { paths -> paths.noneMatch { it.fileName.toString().startsWith("tserver-mod-staging-") } })
    }

    @Test
    fun `rejects source nested and destination junctions before copying`(@TempDir dir: Path) {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("mods"))
        val outside = Files.createDirectory(dir.resolve("outside"))
        Files.writeString(outside.resolve("mod-info.txt"), "external")
        fun junction(link: Path) {
            val process = ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), outside.toString())
                .redirectErrorStream(true).start()
            val output = process.inputStream.readAllBytes()
            check(process.waitFor() == 0) { String(output) }
        }
        val sourceLink = root.resolve("alpha")
        junction(sourceLink)
        try {
            assertThrows(IllegalArgumentException::class.java) { Official115ModFiles.install(root, setOf("alpha"), home) }
        } finally { Files.delete(sourceLink) }
        val source = Files.createDirectory(sourceLink)
        val nested = source.resolve("nested")
        junction(nested)
        try {
            assertThrows(IllegalArgumentException::class.java) { Official115ModFiles.install(root, setOf("alpha"), home) }
        } finally { Files.delete(nested) }
        val destination = home.resolve("assets/builtin_mods_enabled/alpha")
        junction(destination)
        try {
            assertThrows(IllegalArgumentException::class.java) { Official115ModFiles.install(root, setOf("alpha"), home) }
        } finally { Files.delete(destination) }
        assertEquals("external", Files.readString(outside.resolve("mod-info.txt")))
    }

    private fun home(dir: Path): Path = Files.createDirectories(dir.resolve("home")).also {
        Files.createDirectories(it.resolve("assets/builtin_mods_enabled"))
    }

    @Test
    fun `default is disabled and explicit ids copy only matching directory with digest`(@TempDir dir: Path) {
        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("mods"))
        Files.createDirectory(root.resolve("alpha"))
        Files.createDirectory(root.resolve("unselected"))
        Files.writeString(root.resolve("alpha/mod-info.txt"), "测试")
        assertTrue(Official115ModFiles.install(null, emptySet(), home).isEmpty())
        val installed = Official115ModFiles.install(root, setOf("alpha"), home).single()
        assertEquals("alpha", installed.id)
        assertEquals(Official115ModFiles.treeDigest(root.resolve("alpha")), installed.contentDigest)
        assertEquals(installed.contentDigest, Official115ModFiles.treeDigest(home.resolve("assets/builtin_mods_enabled/alpha")))
        assertFalse(Files.exists(home.resolve("assets/builtin_mods_enabled/unselected")))
        assertEquals(listOf(installed), Official115ModFiles.install(root, setOf("alpha"), home))
        Files.writeString(root.resolve("alpha/mod-info.txt"), "changed")
        assertNotEquals(installed.contentDigest, Official115ModFiles.treeDigest(root.resolve("alpha")))
        assertThrows(IllegalArgumentException::class.java) { Official115ModFiles.install(root, setOf("alpha"), home) }
    }

    @Test
    fun `explicit mods require root and reject traversal and existing copies`(@TempDir dir: Path) {
        val home = home(dir)
        assertThrows(IllegalArgumentException::class.java) { Official115ModFiles.install(null, setOf("alpha"), home) }
        assertThrows(IllegalArgumentException::class.java) { Official115ModFiles.install(dir, setOf("../alpha"), home) }
        Files.createDirectory(home.resolve("assets/builtin_mods_enabled/old"))
        assertThrows(IllegalArgumentException::class.java) { Official115ModFiles.install(dir, emptySet(), home) }
        assertTrue(Files.isDirectory(home.resolve("assets/builtin_mods_enabled/old")))
    }

    @Test
    fun `digest covers paths empty directories and bytes`(@TempDir dir: Path) {
        val a = Files.createDirectory(dir.resolve("a"))
        val b = Files.createDirectory(dir.resolve("b"))
        Files.write(a.resolve("one"), byteArrayOf(0, 1, 2))
        Files.write(b.resolve("one"), byteArrayOf(0, 1, 2))
        assertEquals(Official115ModFiles.treeDigest(a), Official115ModFiles.treeDigest(b))
        Files.createDirectory(b.resolve("empty"))
        assertNotEquals(Official115ModFiles.treeDigest(a), Official115ModFiles.treeDigest(b))
        Files.delete(b.resolve("empty"))
        Files.move(b.resolve("one"), b.resolve("two"))
        assertNotEquals(Official115ModFiles.treeDigest(a), Official115ModFiles.treeDigest(b))
    }

    @Test
    fun `selects a mod folder as a unit and finds containers recursively`(@TempDir dir: Path) {
        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("mods"))
        val source = Files.createDirectories(root.resolve("collection/alpha"))
        Files.writeString(source.resolve("mod-info.txt"), "[mod]\ntitle: Alpha")
        Files.createDirectories(source.resolve("nested/not-another-mod"))
        Files.writeString(source.resolve("nested/not-another-mod/mod-info.txt"), "mod resource")
        Files.createDirectories(root.resolve("collection/deeper/beta"))
        Files.writeString(root.resolve("collection/deeper/beta/mod-info.txt"), "[mod]\ntitle: Beta")

        val installed = Official115ModFiles.install(root, setOf("alpha", "beta"), home)
        assertEquals(listOf("alpha", "beta"), installed.map { it.id })
        assertEquals("mod resource", Files.readString(
            home.resolve("assets/builtin_mods_enabled/alpha/nested/not-another-mod/mod-info.txt")))
    }

    @Test
    fun `rwmod and zip archives require valid zip content`(@TempDir dir: Path) {
        for (extension in listOf("rwmod", "zip")) {
            val home = Files.createDirectory(dir.resolve("home-$extension")).also {
                Files.createDirectories(it.resolve("assets/builtin_mods_enabled"))
            }
            val root = Files.createDirectories(dir.resolve("mods-$extension/collection"))
            val archive = root.resolve("alpha.$extension")
            ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("mod-info.txt"))
                zip.write("[mod]\ntitle: Alpha".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("units/tank.ini"))
                zip.write("[core]\nname: tank".toByteArray())
                zip.closeEntry()
            }
            val installed = Official115ModFiles.install(root, setOf("alpha"), home).single()
            assertEquals("alpha", installed.id)
            assertEquals("[core]\nname: tank", Files.readString(
                home.resolve("assets/builtin_mods_enabled/alpha/units/tank.ini")))
            Files.writeString(archive, "not a zip")
            assertThrows(IllegalArgumentException::class.java) { Official115ModFiles.install(root, setOf("alpha"), home) }
        }

        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("invalid-mods"))
        Files.writeString(root.resolve("broken.rwmod"), "not a zip")
        assertThrows(IllegalArgumentException::class.java) {
            Official115ModFiles.install(root, setOf("broken"), home)
        }
        assertEquals(emptyList<String>(), enabledNames(home))
        assertNoStaging(home)
    }

    @Test
    fun `archive case aliases never overwrite entries on the target filesystem`(@TempDir dir: Path) {
        val home = home(dir)
        // Probe the extraction filesystem rather than inferring its behavior from the OS name.
        val probe = Files.writeString(home.resolve("case-probe.txt"), "probe", Charsets.UTF_8)
        val caseSensitive = try {
            !Files.exists(home.resolve("CASE-PROBE.TXT"))
        } finally { Files.delete(probe) }
        val root = Files.createDirectory(dir.resolve("mods"))
        val archive = root.resolve("alpha.rwmod")
        val contents = linkedMapOf(
            "mod-info.txt" to "[mod]\ntitle: Alpha",
            "units/tank.ini" to "[core]\nname: lowerTank",
            "units/TANK.ini" to "[core]\nname: upperTank",
        )
        ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
            for ((name, content) in contents) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        val originalArchive = Files.readAllBytes(archive)
        val enabled = home.resolve("assets/builtin_mods_enabled")
        val sentinel = enabled.resolve("mods_here_will_be_enabled_by_default.txt")
        Files.writeString(sentinel, "preserve", Charsets.UTF_8)
        val destination = enabled.resolve("alpha")
        if (caseSensitive) {
            assertEquals("alpha", Official115ModFiles.install(root, setOf("alpha"), home).single().id)
            for ((name, content) in contents) {
                assertEquals(content, Files.readString(destination.resolve(name), Charsets.UTF_8))
            }
            assertFalse(Files.isSameFile(destination.resolve("units/tank.ini"), destination.resolve("units/TANK.ini")))
            assertEquals(listOf("alpha", sentinel.fileName.toString()), enabledNames(home))
        } else {
            assertThrows(IOException::class.java) { Official115ModFiles.install(root, setOf("alpha"), home) }
            assertEquals(listOf(sentinel.fileName.toString()), enabledNames(home))
            assertFalse(Files.exists(destination), "A conflicting archive must not publish a partial mod")
        }
        assertEquals("preserve", Files.readString(sentinel, Charsets.UTF_8))
        assertArrayEquals(originalArchive, Files.readAllBytes(archive))
        assertNoStaging(home)
        assertTrue(Files.list(home).use { paths ->
            paths.noneMatch { it.fileName.toString().startsWith("tserver-mod-inspect-") }
        }, "Archive inspection must not leave temporary directories")
    }

    @Test
    fun `archives reject traversal duplicate ids and missing mod info`(@TempDir dir: Path) {
        fun archive(path: Path, name: String, content: String = "resource") {
            ZipOutputStream(Files.newOutputStream(path)).use { zip ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        for ((index, entry) in listOf("../outside.ini", "nested/../../outside.ini").withIndex()) {
            val root = Files.createDirectory(dir.resolve("unsafe-$index"))
            archive(root.resolve("alpha.rwmod"), entry)
            assertThrows(IllegalArgumentException::class.java) {
                Official115ModFiles.install(root, setOf("alpha"), home(dir.resolve("unsafe-home-$index")))
            }
        }
        val root = Files.createDirectory(dir.resolve("duplicates"))
        archive(root.resolve("alpha.rwmod"), "mod-info.txt")
        archive(root.resolve("beta.zip"), "mod-info.txt")
        assertEquals(2, Official115ModFiles.install(root, setOf("alpha", "beta"),
            home(dir.resolve("distinct-home"))).size)

        val duplicate = Files.createDirectory(dir.resolve("duplicate-ids"))
        for (container in listOf("one", "two")) {
            Files.createDirectories(duplicate.resolve("$container/alpha"))
            Files.writeString(duplicate.resolve("$container/alpha/mod-info.txt"), container)
        }
        val error = assertThrows(IllegalArgumentException::class.java) {
            Official115ModFiles.install(duplicate, setOf("alpha"), home(dir.resolve("duplicate-home")))
        }
        assertTrue(error.message!!.contains("重复 mod ID"))

        val incomplete = Files.createDirectory(dir.resolve("incomplete"))
        archive(incomplete.resolve("alpha.rwmod"), "units/tank.ini")
        val incompleteHome = home(dir.resolve("incomplete-home"))
        assertThrows(IllegalArgumentException::class.java) {
            Official115ModFiles.install(incomplete, setOf("alpha"), incompleteHome)
        }
        assertEquals(emptyList<String>(), enabledNames(incompleteHome))
        assertNoStaging(incompleteHome)
    }

    @Test
    fun `archive interruption leaves no published mod`(@TempDir dir: Path) {
        val home = home(dir)
        val root = Files.createDirectory(dir.resolve("mods"))
        ZipOutputStream(Files.newOutputStream(root.resolve("alpha.rwmod"))).use { zip ->
            zip.putNextEntry(ZipEntry("mod-info.txt"))
            zip.write("alpha".toByteArray())
            zip.closeEntry()
        }
        assertThrows(IOException::class.java) {
            Official115ModFiles.install(root, setOf("alpha"), home,
                copyFile = { _, _ -> throw IOException("directory copy must not run") },
                publish = { _, _ -> throw IOException("publish interrupted") })
        }
        assertEquals(emptyList<String>(), enabledNames(home))
        assertNoStaging(home)
    }
}
