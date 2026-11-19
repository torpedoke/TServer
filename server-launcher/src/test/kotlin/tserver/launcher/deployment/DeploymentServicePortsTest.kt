package tserver.launcher.deployment

import tserver.launcher.bootstrap.ServerConfiguration
import tserver.launcher.bootstrap.unknownServerConfigurationKeys
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.room.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

class DeploymentServicePortsTest {
    @TempDir lateinit var temp: Path
    private fun room(id: String = "main", port: Int = 5123, max: Int = 1, sync: Int? = null,
        role: RoomRole = RoomRole.GAME, backend: String = "OFFICIAL") = DeployedRoom(
        id, port, 16, CompatibilityKey("115", "mod-content"), emptySet(), role, EntryMode.REDIRECT,
        backend, null, 1, max, modSyncPort = sync)

    @Test fun singleOfficialRoomGetsReachableSyncListenerByDefault() {
        assertEquals(mapOf("main-0" to 5125), deploymentModSyncPorts(listOf(room()), 1300))
        assertEquals(emptyMap<String, Int>(), deploymentModSyncPorts(listOf(room(sync = 0)), 1300))
        assertEquals(mapOf("main-0" to 6000), deploymentModSyncPorts(listOf(room(sync = 6000)), 1300))
    }

    @Test fun multipleRoomsRequireExplicitHttpPortsAndRejectGameOrControlOverlap() {
        assertTrue(deploymentModSyncPorts(listOf(room(port = 1001, max = 4)), 1300).isEmpty())
        assertEquals(mapOf("main-0" to 6000, "main-1" to 6001),
            deploymentModSyncPorts(listOf(room(port = 1001, max = 2, sync = 6000)), 1300))
        assertThrows(IllegalArgumentException::class.java) { deploymentModSyncPorts(listOf(room(port = 1001, max = 4, sync = 1003)), 1300) }
        assertThrows(IllegalArgumentException::class.java) { deploymentModSyncPorts(listOf(room(sync = 1300)), 1300) }
        assertThrows(IllegalArgumentException::class.java) { deploymentModSyncPorts(listOf(room(port = 1001, max = 2, sync = 65535)), 1300) }
        assertThrows(IllegalArgumentException::class.java) { deploymentModSyncPorts(listOf(room(sync = 6000), room("other", 7000, sync = 6000)), 1300) }
        assertThrows(IllegalArgumentException::class.java) { deploymentModSyncPorts(listOf(room(sync = 6000, role = RoomRole.ENTRY, backend = "PROTOCOL")), 1300) }
    }

    @Test fun deploymentOverridesAreExplicitAndDoNotEnableDisabledSynchronization() {
        val settings = ServerConfiguration(listenPort = 9999, autoOpen = false)
        val env = mapOf("TSERVER_ROOM_PORT" to "5123", "TSERVER_ROOM_MOD_SYNC_PORT" to "5125",
            "TSERVER_ROOM_PUBLIC_HOST" to "example.test", "TSERVER_ROOM_SYNC_ID" to "live:main:0",
            "TSERVER_ROOM_WORKER" to "{\"role\":\"GAME\"}")
        val applied = workerConfiguration(settings, env)
        assertEquals(5123, applied.listenPort); assertTrue(applied.autoOpen)
        assertTrue(applied.modSync.enabled); assertTrue(applied.modSync.httpEnabled); assertEquals(5125, applied.modSync.port)
        assertEquals("example.test", applied.modSync.advertiseHost)
        assertEquals("live:main:0", applied.modSync.serverId)
        assertFalse(workerConfiguration(settings.copy(modSync = settings.modSync.copy(enabled = false)), env).modSync.enabled)
        val directOnly = workerConfiguration(settings, env + ("TSERVER_ROOM_MOD_SYNC_PORT" to "0")).modSync
        assertTrue(directOnly.enabled); assertFalse(directOnly.httpEnabled)
        val noAllocatedHttp = workerConfiguration(settings, env - "TSERVER_ROOM_MOD_SYNC_PORT").modSync
        assertTrue(noAllocatedHttp.enabled); assertFalse(noAllocatedHttp.httpEnabled)
        val disabledHttp = workerConfiguration(settings.copy(modSync = settings.modSync.copy(httpEnabled = false)), env).modSync
        assertTrue(disabledHttp.enabled); assertFalse(disabledHttp.httpEnabled)
        assertThrows(IllegalArgumentException::class.java) { workerConfiguration(settings, env + ("TSERVER_ROOM_MOD_SYNC_PORT" to "oops")) }
        assertEquals(settings, workerConfiguration(settings, emptyMap()))
    }

    @Test fun existingRoomConfigurationSurvivesRootEditsAndUnknownKeyWarningsExposeNamesOnly() {
        val root = temp.resolve("server"); val data = root.resolve("rooms/main-0")
        Files.createDirectories(root.resolve("config"))
        Files.writeString(root.resolve("config/server.properties"), "mods.enabled=first\n", Charsets.UTF_8)
        val file = prepareRoomConfiguration(root, data)
        Files.writeString(root.resolve("config/server.properties"), "mods.enabled=second\n", Charsets.UTF_8)
        assertEquals(file, prepareRoomConfiguration(root, data))
        assertEquals("mods.enabled=first\n", Files.readString(file))
        val properties = Properties().apply {
            setProperty("server.prot", "secret-value"); setProperty("mods.enabled", "valid")
            setProperty("mods.sync.http.enabled", "false")
            setProperty("room.spec.type", "room"); setProperty("room.policies.start_gates", "")
        }
        assertEquals(listOf("server.prot"), unknownServerConfigurationKeys(properties))
        val output = effectiveConfiguration(ServerConfiguration(), data, 16)
        assertTrue(output.contains("source=" + file.toAbsolutePath()))
        assertTrue(output.contains("configuredCapacity=16")); assertFalse(output.contains("secret-value"))
    }
}
