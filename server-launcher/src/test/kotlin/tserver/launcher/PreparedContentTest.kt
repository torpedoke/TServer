package tserver.launcher

import com.google.gson.Gson
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class PreparedContentTest {
    @TempDir lateinit var root: Path
    private fun spec(mediaType: String = "application/test-reference-content"): Path {
        val mod = Files.createDirectories(root.resolve("mods/sample"))
        Files.writeString(mod.resolve("mod-info.txt"), "[mod]\ntitle: Test")
        val artifact = root.resolve("opaque.bin")
        Files.write(artifact, byteArrayOf(1, 2, 3))
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(artifact)).joinToString("") { "%02x".format(it) }
        val json = mapOf("schema" to 1, "contentRevision" to digest, "modsRoot" to "mods", "enabledMods" to listOf("sample"),
            "mods" to listOf(mapOf("id" to "sample", "treeSha256" to PreparedContent.portableTreeDigest(mod))),
            "artifact" to mapOf("path" to "opaque.bin", "name" to "Independent consumer", "version" to "2026.1", "mediaType" to mediaType,
                "size" to 3L, "sha256" to digest))
        return root.resolve("prepared.json").also { Files.writeString(it, Gson().toJson(json)) }
    }

    @Test fun `independent non game opaque artifact works without expansion business code`() {
        val loaded = PreparedContent.load(spec())
        assertEquals(setOf("sample"), loaded.enabledMods)
        assertEquals("application/test-reference-content", loaded.artifact.mediaType)
        loaded.verifyLoaded(mapOf("sample" to root.resolve("mods/sample")))
        assertThrows(IllegalArgumentException::class.java) { loaded.verifyLoaded(emptyMap()) }
        Files.writeString(root.resolve("mods/sample/mod-info.txt"), "changed")
        assertThrows(IllegalArgumentException::class.java) { loaded.verifyLoaded(mapOf("sample" to root.resolve("mods/sample"))) }
    }

    @Test fun `artifact mutation and source substitution fail before creating an engine`() {
        val path = spec()
        Files.write(root.resolve("opaque.bin"), byteArrayOf(4, 5, 6))
        assertThrows(IllegalArgumentException::class.java) { PreparedContent.load(path) }
    }

    @Test fun `provider absence preserves normal configuration and exact SDK generation`() {
        val home = root.resolve("normal")
        val configuration = ServerConfiguration.load(home)
        assertNull(configuration.preparedContent)
        assertTrue(configuration.enabledMods.isEmpty())
        assertEquals(27, tserver.api.PluginApiLevel.CURRENT)
    }
}
