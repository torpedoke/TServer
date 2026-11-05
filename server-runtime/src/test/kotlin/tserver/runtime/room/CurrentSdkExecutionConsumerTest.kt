package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.game.*
import tserver.room.*
import tserver.runtime.CurrentSdkPluginJar
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.plugin.PluginCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Fresh Java consumer compiled only against the current SDK, loaded by the unified production host. */
class CurrentSdkExecutionConsumerTest {
    @TempDir lateinit var root: Path

    @Test fun currentSdkExecutionConsumerLoadsThroughTheUnifiedProductionHost() {
        val directory = root.resolve("plugins")
        CurrentSdkPluginJar.compile(directory, "/sdk/ExecutionConsumer.java.txt",
            "sdk-execution-consumer", "example.sdk.ExecutionConsumer",
            requiredHostCapabilities = setOf("core.room.automation"))
        val catalog = PluginCatalog.scan(directory)
        assertEquals(listOf("sdk-execution-consumer"), catalog.descriptors.map { it.id })
        assertEquals(listOf(PluginApiLevel.CURRENT), catalog.descriptors.map { it.apiVersion })
        val server = ServerRef(ClusterId("test"), ServerId("sdk-execution"))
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
            }, ComposedRoomPlugins(directory, catalog, required = setOf("sdk-execution-consumer")))
        try {
            assertEquals(OperationResult.Accepted, room.open())
            assertTrue(room.admissionOpen())
            room.step()
            assertEquals("current-sdk-execution-ok", Files.readString(directory.resolve("sdk-execution-consumer/execution-ok.txt")))
            room.step()
            assertTrue(room.admissionOpen())
        } finally { assertEquals(OperationResult.Accepted, room.close()) }
    }
}
