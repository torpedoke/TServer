package tserver.launcher.deployment

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ServerNamespaceTest {
    private val first = "12345678-1234-1234-1234-123456789abc"
    private val second = "87654321-4321-4321-4321-cba987654321"

    private fun write(root: Path, name: String, value: String): Path {
        val path = root.resolve("data/$name")
        Files.createDirectories(path.parent)
        Files.writeString(path, value, Charsets.UTF_8)
        return path
    }

    @Test fun `new deployment persists a stable generic namespace without an authentication file`(@TempDir root: Path) {
        val value = deploymentServerNamespace(root)
        assertEquals(value, UUID.fromString(value).toString())
        assertEquals(value, Files.readString(root.resolve("data/server-namespace.txt"), Charsets.UTF_8))
        assertEquals(value, deploymentServerNamespace(root))
        assertFalse(Files.exists(root.resolve("data/test-auth-namespace.txt")))
    }

    @Test fun `legacy namespace is read without rewrite migration or generic file creation`(@TempDir root: Path) {
        val legacy = write(root, "test-auth-namespace.txt", first)
        val before = Files.readAllBytes(legacy)
        val modified = Files.getLastModifiedTime(legacy)
        repeat(2) { assertEquals(first, deploymentServerNamespace(root)) }
        assertArrayEquals(before, Files.readAllBytes(legacy))
        assertEquals(modified, Files.getLastModifiedTime(legacy))
        assertFalse(Files.exists(root.resolve("data/server-namespace.txt")))
    }

    @Test fun `matching files are accepted and conflicting files fail without fingerprint switching`(@TempDir root: Path) {
        val legacy = write(root, "test-auth-namespace.txt", first)
        val current = write(root, "server-namespace.txt", first)
        assertEquals(first, deploymentServerNamespace(root))
        Files.writeString(current, second, Charsets.UTF_8)
        val failure = assertThrows(IllegalArgumentException::class.java) { deploymentServerNamespace(root) }
        assertEquals("Conflicting server namespace files", failure.message)
        assertEquals(first, Files.readString(legacy, Charsets.UTF_8))
        assertEquals(second, Files.readString(current, Charsets.UTF_8))
    }

    @Test fun `invalid namespace values are never repaired or replaced`(@TempDir root: Path) {
        val invalid = listOf("", "not-a-uuid", first.uppercase(), "$first\n", " $first", "0-0-0-0-0", "\uFEFF$first")
        for (name in listOf("test-auth-namespace.txt", "server-namespace.txt")) {
            for ((index, value) in invalid.withIndex()) {
                val deployment = root.resolve("$name-$index")
                val file = write(deployment, name, value)
                assertThrows(IllegalArgumentException::class.java) { deploymentServerNamespace(deployment) }
                assertEquals(value, Files.readString(file, Charsets.UTF_8))
                if (name.startsWith("test-")) assertFalse(Files.exists(deployment.resolve("data/server-namespace.txt")))
            }
        }
    }

    @Test fun `malformed UTF8 is rejected without rewriting either namespace`(@TempDir root: Path) {
        for (name in listOf("test-auth-namespace.txt", "server-namespace.txt")) {
            val deployment = root.resolve(name)
            val file = write(deployment, name, first)
            val invalid = first.toByteArray(Charsets.UTF_8).also { it[0] = 0xff.toByte() }
            Files.write(file, invalid)
            assertThrows(IOException::class.java) { deploymentServerNamespace(deployment) }
            assertArrayEquals(invalid, Files.readAllBytes(file))
        }
    }

    @Test fun `data must be a directory and namespace paths must be regular files`(@TempDir root: Path) {
        val badData = root.resolve("data-file")
        Files.createDirectories(badData)
        Files.writeString(badData.resolve("data"), "not a directory", Charsets.UTF_8)
        assertThrows(IOException::class.java) { deploymentServerNamespace(badData) }
        for (name in listOf("test-auth-namespace.txt", "server-namespace.txt")) {
            val deployment = root.resolve(name)
            Files.createDirectories(deployment.resolve("data/$name"))
            assertThrows(IllegalArgumentException::class.java) { deploymentServerNamespace(deployment) }
        }
    }

    @Test fun `a valid file cannot mask invalid content in the other file`(@TempDir root: Path) {
        val legacy = write(root, "test-auth-namespace.txt", first)
        val current = write(root, "server-namespace.txt", "invalid")
        assertThrows(IllegalArgumentException::class.java) { deploymentServerNamespace(root) }
        assertEquals(first, Files.readString(legacy, Charsets.UTF_8))
        assertEquals("invalid", Files.readString(current, Charsets.UTF_8))
        Files.writeString(legacy, "invalid", Charsets.UTF_8)
        Files.writeString(current, first, Charsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) { deploymentServerNamespace(root) }
    }

    @Test fun `concurrent creators converge on one stable namespace`(@TempDir root: Path) {
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val futures = (1..32).map {
                pool.submit<String> { start.await(); deploymentServerNamespace(root) }
            }
            start.countDown()
            val values = futures.map { it.get(10, TimeUnit.SECONDS) }.toSet()
            assertEquals(1, values.size)
            assertEquals(values.single(), Files.readString(root.resolve("data/server-namespace.txt"), Charsets.UTF_8))
            assertFalse(Files.exists(root.resolve("data/test-auth-namespace.txt")))
        } finally {
            start.countDown()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
    }
}
