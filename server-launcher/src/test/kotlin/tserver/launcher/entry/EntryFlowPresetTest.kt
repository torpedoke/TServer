package tserver.launcher.entry

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.launcher.bootstrap.RoomSpecConfiguration
import tserver.launcher.bootstrap.ServerConfiguration
import tserver.launcher.bootstrap.resolveRoomSpec
import tserver.room.*
import tserver.runtime.plugin.PluginCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class EntryFlowPresetTest {
    @TempDir lateinit var root: Path

    private fun config(text: String = ""): ServerConfiguration = ServerConfiguration(
        roomSpecInput = RoomSpecConfiguration.parse(Properties().apply { load(text.reader()) }))

    private fun installFlow() {
        Files.copy(Path.of(System.getProperty("bundledEntryFlowJar")), root.resolve("flow.jar"))
    }

    @Test fun ordinaryPresetHonorsExplicitEmptyDisabledAndExcludedIncludingTheLegacyId() {
        installFlow()
        val catalog = PluginCatalog.scan(root)
        for (text in listOf("", "room.spec.components=core.entry.flow", "room.spec.components=@default")) {
            val spec = config(text).resolveProtocolRoomSpec(catalog, "entry", false)
            assertTrue(ENTRY_FLOW_COMPONENT in spec.components)
            assertTrue(StandardRoomComponents.ENTRY_SERVICES in spec.components)
            assertEquals(setOf(ENTRY_FLOW_PLUGIN), spec.requiredPlugins)
            assertEquals(setOf(StandardRoomCapabilities.CONNECTION, StandardRoomCapabilities.QUESTION, StandardRoomCapabilities.ENTRY_ROUTING),
                spec.grants.getValue(ENTRY_FLOW_PLUGIN).consume)
        }
        for (text in listOf("room.spec.components=", "room.spec.plugins.enabled=", "room.spec.plugins.disabled=$ENTRY_FLOW_PLUGIN",
            "room.spec.excluded_defaults=core.entry.flow", "room.spec.excluded_defaults=${ENTRY_FLOW_COMPONENT.value}")) {
            val spec = config(text).resolveProtocolRoomSpec(catalog, "entry", false)
            assertFalse(ENTRY_FLOW_COMPONENT in spec.components)
            assertFalse(ENTRY_FLOW_PLUGIN in spec.enabledPlugins)
            assertFalse(StandardRoomCapabilities.ENTRY_ROUTING in spec.grants[ENTRY_FLOW_PLUGIN]?.consume.orEmpty())
            assertTrue(spec.excludedDefaults.isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) {
            config("room.spec.grants.$ENTRY_FLOW_PLUGIN.consume=core.connection@1,core.question@1")
                .resolveProtocolRoomSpec(catalog, "entry", false)
        }
        assertFalse(ENTRY_FLOW_PLUGIN in config().resolveRoomSpec(catalog).enabledPlugins)
    }

    @Test fun missingPluginKeepsTheListenerAndExplicitSelectionFailsBeforeAdmission() {
        val catalog = PluginCatalog.empty()
        val spec = config().resolveProtocolRoomSpec(catalog, "entry", false)
        assertEquals(setOf(StandardRoomComponents.ENTRY_SERVICES), spec.components)
        spec.requireProtocolPlacement()
        assertThrows(IllegalArgumentException::class.java) {
            config("room.spec.components=core.entry.flow").resolveProtocolRoomSpec(catalog, "entry", false)
        }
    }

    @Test fun replacementAndAuthenticatedProviderOnlyReceiveTheirConfiguredGrants() {
        val owner = "custom"
        val descriptor = """
            id=$owner
            name=provider
            author=test
            version=1.0
            api-version=${PluginApiLevel.CURRENT}
            main=external.Provider
            room-components=true
            room.components.ids=custom.flow
        """.trimIndent()
        JarOutputStream(Files.newOutputStream(root.resolve("custom.jar"))).use { jar ->
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            jar.write(descriptor.toByteArray(Charsets.UTF_8))
            jar.closeEntry()
        }
        installFlow()
        val catalog = PluginCatalog.scan(root)
        val bareRoom = "room.spec.type=core.room\nroom.spec.include_defaults=false\n" +
            "room.spec.components=core.entry.protocol,core.entry.services,custom.flow\n"
        val ordinary = config(bareRoom + "room.spec.grants.custom.consume=core.entry.routing@1")
            .resolveProtocolRoomSpec(catalog, "custom-entry", false)
        assertEquals(setOf(owner), ordinary.enabledPlugins)
        assertEquals(setOf(owner), ordinary.requiredPlugins)
        assertEquals(setOf(StandardRoomCapabilities.ENTRY_ROUTING), ordinary.grants.getValue(owner).consume)
        assertThrows(IllegalArgumentException::class.java) {
            config(bareRoom).resolveProtocolRoomSpec(catalog, "secured", true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            config("room.spec.components=core.entry.services,core.entry.flow,custom.flow\n" +
                "room.spec.grants.custom.consume=core.connection.authentication@1")
                .resolveProtocolRoomSpec(catalog, "secured", true)
        }
        val secure = config(bareRoom + "room.spec.grants.custom.consume=core.entry.routing@1,core.connection.authentication@1")
            .resolveProtocolRoomSpec(catalog, "secured", true)
        assertFalse(ENTRY_FLOW_PLUGIN in secure.enabledPlugins)
        assertEquals(setOf(StandardRoomCapabilities.AUTHENTICATION, StandardRoomCapabilities.ENTRY_ROUTING),
            secure.grants.getValue(owner).consume)
    }

    @Test fun publishingTheChangedDeploymentRemovesAnOldPoolAndPreservesOperatorOverrides() {
        writeEntryFlowDeploymentDefaults(root, "first", LegacyEntryStrategy.AUTO_REDIRECT)
        val directory = root.resolve(ENTRY_FLOW_PLUGIN)
        val own = directory.resolve("entry-flow.properties")
        Files.writeString(own, "routePool=operator\n")
        writeEntryFlowDeploymentDefaults(root, null, LegacyEntryStrategy.ANSWER_THEN_RECHECK)
        val defaults = Properties()
        Files.newBufferedReader(directory.resolve("deployment-defaults.properties")).use(defaults::load)
        assertEquals(mapOf("entryStrategy" to "ANSWER_THEN_RECHECK"), defaults.toMap())
        assertEquals("routePool=operator\n", Files.readString(own))
    }
}
