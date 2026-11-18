package tserver.launcher

import com.google.gson.Gson
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import tserver.launcher.modsync.DirectModSyncProtocol
import tserver.launcher.modsync.ModSyncConfiguration
import tserver.launcher.modsync.ModSyncService
import tserver.launcher.modsync.SyncSource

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

    @Test fun `both prepared inputs reject deployment roles before touching the spec`() {
        val config = Files.createDirectories(root.resolve("config")).resolve("server.properties")
        for (role in listOf("TSERVER_DEPLOYMENT", "TSERVER_ROOM_WORKER", "TSERVER_COORDINATOR")) {
            for (fromFile in listOf(false, true)) {
                val environment = mutableMapOf(role to "test")
                Files.writeString(config, if (fromFile) "content.prepared_spec=missing.json" else "")
                if (!fromFile) environment["TSERVER_PREPARED_CONTENT"] = "missing.json"
                val failure = assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root, environment) }
                assertEquals("Prepared content requires an independent direct server", failure.message)
            }
        }
        // DeploymentRuntime also supplies this policy for in-process protocol entries.
        assertThrows(IllegalArgumentException::class.java) {
            ServerConfiguration.load(root, emptyMap(), allowPreparedContent = false)
        }
        val path = spec()
        Files.writeString(config, "mods.enabled=unrelated\ncontent.prepared_spec=${path.fileName}")
        assertEquals(setOf("sample"), ServerConfiguration.load(root, emptyMap()).enabledMods)
    }

    @Test fun `range downloads use the first verified snapshot across source replacement and room generations`() {
        val content = PreparedContent.load(spec())
        val cache = root.resolve("cache")
        ModSyncService(ModSyncConfiguration(), 5123, cache, preparedContent = content).use { service ->
            val source = SyncSource("display name", root.resolve("mods/sample")) { }
            service.observe("room:1", true, listOf(source), 100)
            awaitStatus(service, "ready")
            val replacement = Files.write(root.resolve("updated.bin"), byteArrayOf(4, 5, 6))
            Files.move(replacement, content.artifact.file.file, ATOMIC_MOVE, REPLACE_EXISTING)
            assertArrayEquals(byteArrayOf(1, 2, 3), download(service, content, 0))
            service.observe("room:2", true, listOf(source), 200)
            awaitStatus(service, "ready") { service.observe("room:2", true, listOf(source), 200) }
            assertArrayEquals(byteArrayOf(2, 3), download(service, content, 1))
        }
        assertFalse(Files.exists(cache))
        assertArrayEquals(byteArrayOf(4, 5, 6), Files.readAllBytes(content.artifact.file.file))
    }

    @Test fun `changed bytes before first publication fail closed and discard the unfinished snapshot`() {
        val content = PreparedContent.load(spec())
        Files.write(content.artifact.file.file, byteArrayOf(4, 5, 6))
        val cache = root.resolve("cache")
        ModSyncService(ModSyncConfiguration(), 5123, cache, preparedContent = content).use { service ->
            service.observe("room:1", true, listOf(SyncSource("sample", root.resolve("mods/sample")) { }), 100)
            awaitStatus(service, "error")
            assertEquals(0L, Files.list(cache).use { it.count() })
        }
    }

    private fun awaitStatus(service: ModSyncService, expected: String, tick: () -> Unit = {}) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (service.status()["status"] == "preparing" && System.nanoTime() < deadline) {
            tick()
            Thread.sleep(5)
        }
        assertEquals(expected, service.status()["status"])
    }

    private fun download(service: ModSyncService, content: PreparedContent, offset: Long): ByteArray {
        val hash = HexFormat.of().parseHex(content.revision)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeInt(40)
            it.writeInt(DirectModSyncProtocol.GET_FILE)
            it.write(hash)
            it.writeLong(offset)
        }
        val request = bytes.toByteArray().inputStream()
        val response = ByteArrayOutputStream()
        service.serveDirectV4(object : Socket() {
            override fun getInputStream() = request
            override fun getOutputStream() = response
        })
        return DataInputStream(response.toByteArray().inputStream()).use {
            assertEquals(48L + content.artifact.file.size - offset, it.readInt().toLong())
            assertEquals(DirectModSyncProtocol.FILE, it.readInt())
            assertEquals(content.artifact.file.size, it.readLong())
            assertEquals(offset, it.readLong())
            assertArrayEquals(hash, it.readNBytes(hash.size))
            it.readAllBytes()
        }
    }
}
