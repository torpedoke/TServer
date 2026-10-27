package tserver.launcher.modsync

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.zip.ZipFile
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ModSyncArtifactTest {
    @TempDir lateinit var root: Path

    @Test fun stableZipUsesTransferHashNotDirectoryDigest() {
        val source = Files.createDirectories(root.resolve("source"))
        Files.createDirectories(source.resolve("units"))
        Files.writeString(source.resolve("mod-info.txt"), "[mod]\ntitle: 小坦\n")
        Files.writeString(source.resolve("units/tank.ini"), "[core]\nname: 小坦\n")
        var verified = 0
        val input = SyncSource("小坦", source) { verified++ }
        val first = ModSyncArtifact.prepare(input, root.resolve("cache"), 1024 * 1024)
        Files.setLastModifiedTime(source.resolve("mod-info.txt"), FileTime.fromMillis(500000))
        val second = ModSyncArtifact.prepare(input, root.resolve("cache"), 1024 * 1024)
        assertEquals(first.sha256, second.sha256)
        assertEquals(first.size, second.size)
        assertEquals(4, verified)
        ZipFile(first.file.toFile()).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertEquals(listOf("mod-info.txt", "units/tank.ini"), names)
        }
        assertFalse(Files.list(root.resolve("cache")).use { it.anyMatch { p -> p.toString().endsWith(".part") } })
    }

    @Test fun rejectsSourceChangesAndBoundsInputBeforePublication() {
        val source = Files.createDirectories(root.resolve("source"))
        Files.writeString(source.resolve("huge.ini"), "x".repeat(4096))
        assertThrows(IllegalArgumentException::class.java) {
            ModSyncArtifact.prepare(SyncSource("mod", source) { }, root.resolve("small"), 1024)
        }
        var calls = 0
        assertThrows(IllegalStateException::class.java) {
            ModSyncArtifact.prepare(SyncSource("mod", source) { check(++calls < 2) { "modified" } }, root.resolve("changed"), 8192)
        }
        assertEquals(0, Files.list(root.resolve("changed")).use { it.count() })
        assertEquals(0, Files.list(root.resolve("small")).use { it.count() })
    }
    @Test fun corruptExistingArtifactCannotBeSilentlyReused() {
        val directory = Files.createDirectories(root.resolve("source"))
        Files.writeString(directory.resolve("unit.ini"), "[core]\nname: sample\n")
        val source = SyncSource("mod", directory) {}
        val artifact = ModSyncArtifact.prepare(source, root.resolve("cache"), 8192)
        val bytes = Files.readAllBytes(artifact.file)
        bytes[0] = (bytes[0].toInt() xor 1).toByte()
        Files.write(artifact.file, bytes)
        assertThrows(IllegalArgumentException::class.java) {
            ModSyncArtifact.prepare(source, root.resolve("cache"), 8192)
        }
        assertArrayEquals(bytes, Files.readAllBytes(artifact.file))
        assertFalse(Files.list(root.resolve("cache")).use { it.anyMatch { p -> p.toString().endsWith(".part") } })
    }

}
