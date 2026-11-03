package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.game.*
import tserver.room.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.plugin.PluginCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** This fixture must never be compiled against the host under test. */
class FrozenApi10CompatibilityTest {
    @TempDir lateinit var root: Path

    @Test fun oldSdkExecutionConsumerLoadsUnchangedThroughTheUnifiedProductionHost() {
        assertEquals(11, PluginApiLevel.CURRENT)
        val directory = root.resolve("plugins").also(Files::createDirectories)
        val bytes = requireNotNull(javaClass.getResourceAsStream("/compat/api10-execution-plugin.jar")).use { it.readBytes() }
        assertEquals("f9c40d904e1a6a7be1bd155711f3f32614fcfa0d2b7f8dcf8e489f81677d1186",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
        Files.write(directory.resolve("api10.jar"), bytes)
        val catalog = PluginCatalog.scan(directory)
        assertEquals(listOf("frozen-api10"), catalog.descriptors.map { it.id })
        val server = ServerRef(ClusterId("test"), ServerId("compat10"))
        val game = FakeGame().apply {
            players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1,
                team = LobbyTeam.Fixed(0), ai = false, spectator = false))
        }
        lateinit var room: ComposedGameRoom
        room = ComposedGameRoom(server, { RoomRef(server, RoomInstanceId(UUID.randomUUID().toString())) },
            OfficialRoomMode.GAME, OfficialRoomFactory { ref, _ ->
                val policies = requireNotNull(room.roomPolicyRuntime)
                HostedGameRoom(GameSession(game.ports(), policyRuntime = policies), directory.parent,
                    catalog, roomRef = ref, policyRuntime = policies)
            }, ComposedRoomPlugins(directory, catalog, required = setOf("frozen-api10")))
        try {
            assertEquals(OperationResult.Accepted, room.open())
            assertTrue(room.admissionOpen())
            room.step()
            assertEquals("api10-binary-ok", Files.readString(directory.resolve("frozen-api10/api10-ok.txt")))
            room.step()
            assertTrue(room.admissionOpen())
        } finally { assertEquals(OperationResult.Accepted, room.close()) }
    }
}
