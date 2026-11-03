package tserver.runtime

import example.plugin.ApplicationFixturePlugin
import example.plugin.FixturePlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.api.application.PluginState
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginLifecycle
import tserver.runtime.plugin.StorageImportGrant
import java.nio.file.Files
import java.nio.file.Path

class PluginCatalogTest {
    @TempDir lateinit var root: Path

    @Test
    fun `only supported API baseline is accepted`() {
        PluginTestJars.write(root, "current.jar", id = "current", main = FixturePlugin::class.java)
        for (version in (0 until PluginApiLevel.CURRENT).map(Int::toString) + listOf((PluginApiLevel.CURRENT + 1).toString(), "invalid")) {
            PluginTestJars.write(root, "v$version.jar", id = "v$version", main = FixturePlugin::class.java, api = version)
        }
        assertEquals(listOf("current"), PluginCatalog.scan(root).descriptors.map { it.id })
    }

    @Test
    fun `host capability ids are validated before activation`() {
        PluginTestJars.write(root.resolve("valid"), id = "valid", main = FixturePlugin::class.java,
            hostCapabilities = "core.room.view,core.services")
        assertEquals(setOf(tserver.api.HostCapability.ROOM_VIEW, tserver.api.HostCapability.SERVICES),
            PluginCatalog.scan(root.resolve("valid")).descriptors.single().requiredHostCapabilities)
        for ((index, ids) in listOf("unknown", "core.services,", "core.services,core.services").withIndex()) {
            val dir = root.resolve("bad-$index")
            PluginTestJars.write(dir, id = "bad-$index", main = FixturePlugin::class.java, hostCapabilities = ids)
            assertTrue(PluginCatalog.scan(dir).descriptors.isEmpty())
        }
        PluginTestJars.write(root.resolve("application"), id = "application", main = ApplicationFixturePlugin::class.java,
            lifecycle = "application", hostCapabilities = "core.room.view")
        assertTrue(PluginCatalog.scan(root.resolve("application")).descriptors.isEmpty())
    }

    @Test
    fun `current descriptors can own transaction storage`() {
        PluginTestJars.write(
            root,
            file = "core.jar",
            id = CORE,
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            namespace = CORE,
            migrations = "storage/migrations.properties",
        )

        val descriptor = PluginCatalog.scan(root).descriptors.single()

        assertEquals(CORE, descriptor.storageNamespace)
        assertEquals("storage/migrations.properties", descriptor.storageMigrations)
        assertEquals(null, descriptor.storageImport)
    }

    @Test
    fun `shared imports require an explicit host grant and matching lifecycle`() {
        writeSharedStoragePlugins(root)

        val descriptors = PluginCatalog.scan(root, storageImports = sharedGrants()).descriptors.associateBy { it.id }

        assertEquals(setOf(CORE, ROOM, WEB, ADMIN), descriptors.keys)
        assertEquals(CORE, descriptors.getValue(ROOM).storageImport)
        assertEquals(CORE, descriptors.getValue(WEB).storageImport)
        assertEquals(CORE, descriptors.getValue(ADMIN).storageImport)
        assertEquals(null, descriptors.getValue(ROOM).storageNamespace)
        assertEquals(null, descriptors.getValue(WEB).storageNamespace)

        val rogue = root.resolve("rogue")
        PluginTestJars.write(
            rogue,
            id = "tserver-search-withdraw-extra",
            main = FixturePlugin::class.java,
            api = PluginApiLevel.CURRENT.toString(),
            storageImport = CORE,
        )
        assertTrue(PluginCatalog.scan(rogue, storageImports = sharedGrants()).descriptors.isEmpty())

        val wrongOwner = root.resolve("wrong-owner")
        PluginTestJars.write(
            wrongOwner,
            file = "room.jar",
            id = ROOM,
            main = FixturePlugin::class.java,
            api = PluginApiLevel.CURRENT.toString(),
            storageImport = "another-core",
        )
        assertTrue(PluginCatalog.scan(wrongOwner, storageImports = sharedGrants()).descriptors.isEmpty())

        val ungranted = PluginCatalog.scan(root)
        assertEquals(setOf(CORE), ungranted.descriptors.map { it.id }.toSet())
    }

    @Test
    fun `disabled shared owner makes both official importers unavailable`() {
        writeSharedStoragePlugins(root)

        val catalog = PluginCatalog.scan(root, disabled = setOf(CORE), storageImports = sharedGrants())

        assertTrue(catalog.descriptors.isEmpty())
        val health = catalog.diagnostics.snapshot().associateBy { it.id }
        assertEquals(PluginState.DISABLED, health.getValue(CORE).state)
        listOf(ROOM, WEB, ADMIN).forEach { id ->
            assertEquals(PluginState.FAILED, health.getValue(id).state)
            assertEquals("STORAGE_OWNER_UNAVAILABLE", health.getValue(id).code)
        }
    }

    @Test
    fun `shared core must remain an application owner`() {
        PluginTestJars.write(
            root,
            file = "core.jar",
            id = CORE,
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "room",
            api = PluginApiLevel.CURRENT.toString(),
            namespace = CORE,
            migrations = "storage/migrations.properties",
        )
        PluginTestJars.write(
            root,
            file = "room.jar",
            id = ROOM,
            main = FixturePlugin::class.java,
            api = PluginApiLevel.CURRENT.toString(),
            storageImport = CORE,
        )

        val catalog = PluginCatalog.scan(root, storageImports = sharedGrants())

        assertEquals(listOf(CORE), catalog.descriptors.map { it.id })
        val roomHealth = catalog.diagnostics.snapshot().single { it.id == ROOM }
        assertEquals(PluginState.FAILED, roomHealth.state)
        assertEquals("STORAGE_OWNER_UNAVAILABLE", roomHealth.code)
    }

    @Test
    fun `explicit storage grant also binds the importer lifecycle`() {
        PluginTestJars.write(
            root,
            file = "core.jar",
            id = CORE,
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            namespace = CORE,
            migrations = "storage/migrations.properties",
        )
        PluginTestJars.write(
            root,
            file = "room-as-application.jar",
            id = ROOM,
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            storageImport = CORE,
        )

        val catalog = PluginCatalog.scan(root, storageImports = sharedGrants())

        assertEquals(listOf(CORE), catalog.descriptors.map { it.id })
        assertEquals(
            "INVALID_DESCRIPTOR",
            catalog.diagnostics.snapshot().single { it.state == PluginState.FAILED }.code,
        )
    }

    @Test
    fun `storage owner and importer declarations are mutually exclusive`() {
        PluginTestJars.write(
            root,
            id = CORE,
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            namespace = CORE,
            migrations = "storage/migrations.properties",
            storageImport = CORE,
        )

        assertTrue(PluginCatalog.scan(root).descriptors.isEmpty())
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
    fun `required mods keep a plugin disabled until every dependency is enabled`() {
        PluginTestJars.write(
            root,
            id = "mod-gamemode",
            main = FixturePlugin::class.java,
            requiresMods = "gamemode-core,unit-pack",
        )

        val unavailable = PluginCatalog.scan(root, enabledMods = setOf("gamemode-core"))
        assertTrue(unavailable.descriptors.isEmpty())
        assertEquals(
            "REQUIRES_MODS",
            unavailable.diagnostics.snapshot().single().code,
        )
        assertEquals(PluginState.DISABLED, unavailable.diagnostics.snapshot().single().state)

        val enabled = PluginCatalog.scan(root, enabledMods = setOf("gamemode-core", "unit-pack"))
        assertEquals(listOf("mod-gamemode"), enabled.descriptors.map { it.id })
        assertEquals(setOf("gamemode-core", "unit-pack"), enabled.descriptors.single().requiredMods)
    }

    @Test
    fun `invalid required mod ids reject the descriptor`() {
        PluginTestJars.write(
            root,
            id = "bad-mod-dependency",
            main = FixturePlugin::class.java,
            requiresMods = "Valid, bad/id",
        )

        val catalog = PluginCatalog.scan(root, enabledMods = setOf("valid"))
        assertTrue(catalog.descriptors.isEmpty())
        assertEquals("INVALID_DESCRIPTOR", catalog.diagnostics.snapshot().single().code)
    }

    @Test
    fun `web path defaults to plugin id and explicit short paths are retained`() {
        PluginTestJars.write(root, "default.jar", id = "default-path", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root,
            "short.jar",
            id = "application-entry",
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
            webPath = "app",
        )

        val descriptors = PluginCatalog.scan(root).descriptors.associateBy { it.id }

        assertEquals("default-path", descriptors.getValue("default-path").webPath)
        assertEquals("app", descriptors.getValue("application-entry").webPath)
    }

    @Test
    fun `invalid web paths reject the descriptor`() {
        val invalid = listOf("", "a/b", "..", "Bad", "1short", "plugins")
        invalid.forEachIndexed { index, path ->
            val directory = root.resolve("invalid-$index")
            PluginTestJars.write(
                directory,
                id = "invalid-$index",
                main = FixturePlugin::class.java,
                webPath = path,
            )
            assertTrue(PluginCatalog.scan(directory).descriptors.isEmpty(), path)
        }
    }

    @Test
    fun `duplicate web paths reject every claimant even when ids differ`() {
        PluginTestJars.write(root, "one.jar", id = "one", main = FixturePlugin::class.java, webPath = "shared")
        PluginTestJars.write(root, "two.jar", id = "two", main = FixturePlugin::class.java, webPath = "shared")

        val catalog = PluginCatalog.scan(root)

        assertTrue(catalog.descriptors.isEmpty())
        assertEquals(
            setOf("one", "two"),
            catalog.diagnostics.snapshot()
                .filter { it.code == "DUPLICATE_WEB_PATH" }
                .mapNotNull { it.id }
                .toSet(),
        )
    }

    @Test
    fun `explicit web path also conflicts with another plugin id`() {
        PluginTestJars.write(root, "default.jar", id = "shared", main = FixturePlugin::class.java)
        PluginTestJars.write(root, "explicit.jar", id = "custom", main = FixturePlugin::class.java, webPath = "shared")

        assertTrue(PluginCatalog.scan(root).descriptors.isEmpty())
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
            root.resolve("room-contract"), id = "smuggler", main = FixturePlugin::class.java,
            extraEntries = mapOf("tserver/room/RoomRef.class" to byteArrayOf(0)),
        )
        assertTrue(PluginCatalog.scan(root.resolve("room-contract")).descriptors.isEmpty())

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

        PluginTestJars.write(
            root.resolve("versioned"), id = "smuggler", main = FixturePlugin::class.java,
            extraEntries = mapOf(
                "META-INF/versions/17/tserver/runtime/plugin/PluginCatalog.class" to byteArrayOf(0),
            ),
        )
        assertTrue(PluginCatalog.scan(root.resolve("versioned")).descriptors.isEmpty())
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

    private fun writeSharedStoragePlugins(directory: Path) {
        PluginTestJars.write(
            directory,
            file = "core.jar",
            id = CORE,
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            namespace = CORE,
            migrations = "storage/migrations.properties",
        )
        PluginTestJars.write(
            directory,
            file = "room.jar",
            id = ROOM,
            main = FixturePlugin::class.java,
            api = PluginApiLevel.CURRENT.toString(),
            storageImport = CORE,
        )
        PluginTestJars.write(
            directory,
            file = "web.jar",
            id = WEB,
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            storageImport = CORE,
        )
        PluginTestJars.write(
            directory,
            file = "admin.jar",
            id = ADMIN,
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            storageImport = CORE,
        )
    }

    private fun sharedGrants() = mapOf(
        ROOM to StorageImportGrant(owner = CORE, lifecycle = PluginLifecycle.ROOM),
        WEB to StorageImportGrant(owner = CORE, lifecycle = PluginLifecycle.APPLICATION),
        ADMIN to StorageImportGrant(owner = CORE, lifecycle = PluginLifecycle.APPLICATION),
    )

    private companion object {
        const val CORE = "tserver-search-withdraw-core"
        const val ROOM = "tserver-search-withdraw"
        const val WEB = "tserver-search-withdraw-web"
        const val ADMIN = "tserver-search-withdraw-admin"
    }
}
