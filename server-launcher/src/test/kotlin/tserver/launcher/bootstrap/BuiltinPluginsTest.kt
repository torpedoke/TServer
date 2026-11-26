package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class BuiltinPluginsTest {
    private fun jar(path: Path, id: String) {
        JarOutputStream(Files.newOutputStream(path)).use { out ->
            out.putNextEntry(JarEntry("tserver-plugin.properties"))
            out.write("id=$id\n".toByteArray(Charsets.UTF_8))
            out.closeEntry()
        }
    }

    @Test fun `fresh home receives only official defaults and repeated startup preserves files`(@TempDir dir: Path) {
        val distribution = Files.createDirectory(dir.resolve("distribution"))
        val home = Files.createDirectory(dir.resolve("home"))
        BuiltinPlugins.defaults.forEach { (name, id) -> jar(distribution.resolve(name), id) }
        jar(distribution.resolve("tserver-search-withdraw-room.jar"), "tserver-search-withdraw")
        BuiltinPlugins.provision(home, distribution)
        val plugins = home.resolve("plugins")
        BuiltinPlugins.defaults.keys.forEach { assertTrue(Files.isRegularFile(plugins.resolve(it))) }
        assertFalse(Files.exists(plugins.resolve("tserver-search-withdraw-room.jar")))
        assertTrue(Files.isRegularFile(plugins.resolve("tserver-entry-flow.jar")))
        val target = plugins.resolve("tserver-room-messages.jar")
        val custom = byteArrayOf(1, 2, 3)
        Files.write(target, custom)
        BuiltinPlugins.provision(home, distribution)
        assertArrayEquals(custom, Files.readAllBytes(target))
    }

    @Test fun `existing plugin id under another filename is not duplicated`(@TempDir dir: Path) {
        val distribution = Files.createDirectory(dir.resolve("distribution"))
        val home = Files.createDirectory(dir.resolve("home"))
        val plugins = Files.createDirectory(home.resolve("plugins"))
        BuiltinPlugins.defaults.forEach { (name, id) -> jar(distribution.resolve(name), id) }
        jar(plugins.resolve("custom-messages.jar"), "tserver-room-messages")
        jar(plugins.resolve("old-identity.jar"), "the-extraction-identity")
        BuiltinPlugins.provision(home, distribution)
        assertFalse(Files.exists(plugins.resolve("tserver-room-messages.jar")))
        assertTrue(Files.exists(plugins.resolve("custom-messages.jar")))
        assertFalse(Files.exists(plugins.resolve("tserver-rwjs-identity.jar")))
        assertTrue(Files.exists(plugins.resolve("tserver-rwjs-listing.jar")))
        assertTrue(Files.exists(plugins.resolve("tserver-room-commands.jar")))
    }

    @Test fun `invalid bundled id fails rather than seeding wrong plugin`(@TempDir dir: Path) {
        val distribution = Files.createDirectory(dir.resolve("distribution"))
        val home = Files.createDirectory(dir.resolve("home"))
        jar(distribution.resolve("tserver-room-commands.jar"), "other-plugin")
        assertThrows(IllegalArgumentException::class.java) { BuiltinPlugins.provision(home, distribution) }
        assertFalse(Files.exists(home.resolve("plugins/tserver-room-commands.jar")))
    }
}
