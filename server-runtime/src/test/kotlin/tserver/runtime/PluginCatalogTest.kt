package tserver.runtime

import example.plugin.ApplicationFixturePlugin
import example.plugin.FixturePlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginLifecycle
import java.nio.file.Files
import java.nio.file.Path

class PluginCatalogTest {
    @TempDir lateinit var root: Path

    @Test
    fun `version three descriptors are accepted without dropping older versions`() {
        PluginTestJars.write(root, "v1.jar", id = "v1", main = FixturePlugin::class.java, api = "1")
        PluginTestJars.write(root, "v2.jar", id = "v2", main = FixturePlugin::class.java, api = "2")
        PluginTestJars.write(root, "v3.jar", id = "v3", main = FixturePlugin::class.java, api = "3")
        assertEquals(setOf("v1", "v2", "v3"), PluginCatalog.scan(root).descriptors.map { it.id }.toSet())
    }

    @Test
    fun `missing lifecycle defaults to room and application is explicit`() {
        PluginTestJars.write(root, "room.jar", id = "room-one", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root, "app.jar", id = "app-one", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )

        val catalog = PluginCatalog.scan(root)

        assertEquals(listOf("app-one"), catalog.forLifecycle(PluginLifecycle.APPLICATION).map { it.id })
        assertEquals(listOf("room-one"), catalog.forLifecycle(PluginLifecycle.ROOM).map { it.id })
        assertEquals(PluginLifecycle.ROOM, catalog.descriptors.first { it.id == "room-one" }.lifecycle)
        assertEquals("room.jar", catalog.descriptors.first { it.id == "room-one" }.file.fileName.toString())
    }

    @Test
    fun `unknown lifecycle rejects the whole plugin`() {
        PluginTestJars.write(root.resolve("bad"), id = "bad-life", main = FixturePlugin::class.java, lifecycle = "service")
        assertTrue(PluginCatalog.scan(root.resolve("bad")).descriptors.isEmpty())

        PluginTestJars.write(root.resolve("blank"), id = "blank-life", main = FixturePlugin::class.java, lifecycle = "")
        assertTrue(PluginCatalog.scan(root.resolve("blank")).descriptors.isEmpty())
    }

    @Test
    fun `server access accepts only known request names and never grants authority`() {
        PluginTestJars.write(
            root.resolve("known"), id = "known", main = FixturePlugin::class.java,
            serverAccess = "server.read, room.manage",
        )
        val descriptor = PluginCatalog.scan(root.resolve("known")).descriptors.single()
        assertEquals(setOf("server.read", "room.manage"), descriptor.serverAccess)

        PluginTestJars.write(
            root.resolve("unknown"), id = "unknown", main = FixturePlugin::class.java, serverAccess = "server.read,admin",
        )
        assertTrue(PluginCatalog.scan(root.resolve("unknown")).descriptors.isEmpty())

        PluginTestJars.write(
            root.resolve("empty-item"), id = "empty-item", main = FixturePlugin::class.java, serverAccess = "server.read,",
        )
        assertTrue(PluginCatalog.scan(root.resolve("empty-item")).descriptors.isEmpty())
    }

    @Test
    fun `duplicate ids are rejected globally even across lifecycles`() {
        PluginTestJars.write(root, "room.jar", id = "same", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root, "app.jar", id = "same", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        assertTrue(PluginCatalog.scan(root).descriptors.isEmpty())

        val sameType = root.resolve("same-type")
        PluginTestJars.write(sameType, "one.jar", id = "twin", main = FixturePlugin::class.java)
        PluginTestJars.write(sameType, "two.jar", id = "twin", main = FixturePlugin::class.java)
        assertTrue(PluginCatalog.scan(sameType).descriptors.isEmpty())
    }

    @Test
    fun `disabled ids are filtered before lifecycle views`() {
        PluginTestJars.write(root, "room.jar", id = "room-one", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root, "app.jar", id = "app-one", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )

        val catalog = PluginCatalog.scan(root, disabled = setOf("app-one"))

        assertEquals(listOf("room-one"), catalog.descriptors.map { it.id })
        assertTrue(catalog.forLifecycle(PluginLifecycle.APPLICATION).isEmpty())
    }

    @Test
    fun `invalid metadata only skips that jar`() {
        PluginTestJars.write(root, "good.jar", id = "good", main = FixturePlugin::class.java)
        PluginTestJars.write(root, "old-api.jar", id = "old-api", main = FixturePlugin::class.java, api = "99")
        PluginTestJars.write(root, "bad-id.jar", id = "Bad ID", main = FixturePlugin::class.java)

        assertEquals(listOf("good"), PluginCatalog.scan(root).descriptors.map { it.id })
    }

    @Test
    fun `jars packaging host classes are rejected`() {
        PluginTestJars.write(
            root.resolve("runtime"), id = "smuggler", main = FixturePlugin::class.java,
            extraEntries = mapOf("tserver/runtime/plugin/PluginHost.class" to byteArrayOf(0)),
        )
        assertTrue(PluginCatalog.scan(root.resolve("runtime")).descriptors.isEmpty())

        PluginTestJars.write(
            root.resolve("api"), id = "smuggler", main = FixturePlugin::class.java,
            extraEntries = mapOf("tserver/api/Plugin.class" to byteArrayOf(0)),
        )
        assertTrue(PluginCatalog.scan(root.resolve("api")).descriptors.isEmpty())

        PluginTestJars.write(
            root.resolve("game"), id = "smuggler", main = FixturePlugin::class.java,
            extraEntries = mapOf("com/corrodinggames/rts/gameFramework/GameState.class" to byteArrayOf(0)),
        )
        assertTrue(PluginCatalog.scan(root.resolve("game")).descriptors.isEmpty())

        PluginTestJars.write(
            root.resolve("web"), id = "smuggler", main = FixturePlugin::class.java,
            extraEntries = mapOf("tserver/web/registry/WebRouteRegistry.class" to byteArrayOf(0)),
        )
        assertTrue(PluginCatalog.scan(root.resolve("web")).descriptors.isEmpty())
    }

    @Test
    fun `descriptor lists are immutable views`() {
        PluginTestJars.write(root, id = "room-one", main = FixturePlugin::class.java)
        val catalog = PluginCatalog.scan(root)

        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            val view = catalog.descriptors as MutableList<Any>
            view.clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            val view = catalog.forLifecycle(PluginLifecycle.ROOM) as MutableList<Any>
            view.clear()
        }
    }

    @Test
    fun `only regular jar files are scanned`() {
        PluginTestJars.write(root, id = "room-one", main = FixturePlugin::class.java)
        Files.createDirectories(root.resolve("folder.jar"))
        Files.writeString(root.resolve("notes.txt"), "not a plugin")

        assertEquals(listOf("room-one"), PluginCatalog.scan(root).descriptors.map { it.id })
    }
}
