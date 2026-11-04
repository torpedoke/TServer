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
class CurrentSdkTeamObservationConsumerTest {
    @TempDir lateinit var root: Path

    @Test fun currentSdkTeamObservationIsChangeDrivenThroughTheUnifiedProductionHost() {
        val directory = root.resolve("plugins")
        CurrentSdkPluginJar.compile(directory, "/sdk/TeamObservationConsumer.java.txt",
            "sdk-team-observation", "example.sdk.TeamObservationConsumer",
            requiredHostCapabilities = setOf("core.room.automation"))
        val catalog = PluginCatalog.scan(directory)
        assertEquals(listOf("sdk-team-observation"), catalog.descriptors.map { it.id })
        assertEquals(listOf(PluginApiLevel.CURRENT), catalog.descriptors.map { it.apiVersion })
        val server = ServerRef(ClusterId("test"), ServerId("sdk-team-observation"))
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
            }, ComposedRoomPlugins(directory, catalog, required = setOf("sdk-team-observation")))
        try {
            assertEquals(OperationResult.Accepted, room.open())
            assertTrue(room.admissionOpen())
            room.step()
            val output = directory.resolve("sdk-team-observation/observations.txt")
            assertEquals("1", Files.readString(output))
            room.step()
            assertEquals("2", Files.readString(output), "Explicit wakeups coalesce without reentrancy")
            repeat(3) { room.step() }
            assertEquals("2", Files.readString(output), "No per-tick plugin callbacks for stable facts")
            game.players = game.players.map { it.copy(team = LobbyTeam.Fixed(1)) }
            room.step()
            assertEquals("3", Files.readString(output))
            assertTrue(room.admissionOpen())
        } finally { assertEquals(OperationResult.Accepted, room.close()) }
    }
}
