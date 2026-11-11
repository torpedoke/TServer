package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.api.policy.ConnectionAdmissionSelection
import tserver.api.policy.PolicySelection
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

class MapSelectionProductionBindingTest {
    @TempDir lateinit var root: Path
    private fun install(directory: Path): PluginCatalog {
        for (id in listOf("sdk-writer", "rival")) {
            CurrentSdkPluginJar.compile(directory, "/sdk/MapWriter.java.txt", id, "example.sdk.MapWriter",
                requiredHostCapabilities = setOf("core.room.automation"))
        }
        return PluginCatalog.scan(directory).also { catalog ->
            assertEquals(setOf("sdk-writer", "rival"), catalog.descriptors.map { it.id }.toSet())
            assertEquals(listOf(PluginApiLevel.CURRENT, PluginApiLevel.CURRENT), catalog.descriptors.map { it.apiVersion })
        }
    }

    @Test fun sdkMapSelectionUsesProductionLeaseAndWriterConfiguration() {
        for (selected in listOf<String?>(null, "sdk-writer", "rival")) {
            val directory = root.resolve(selected ?: "none").resolve("plugins")
            val catalog = install(directory)
            val writers = RoomWriteSelection(settings = selected)
            val spec = ResolvedRoomSpec(
                specId = "writer-test", schema = 1, desiredRevision = 1, roomType = StandardRoomTypes.GAME,
                components = emptySet(), includeDefaults = true, excludedDefaults = emptySet(),
                enabledPlugins = setOf("sdk-writer", "rival"), disabledPlugins = emptySet(), requiredPlugins = writers.owners,
                authorizations = emptyMap(), policySelection = PolicySelection(), connectionAdmissionSelection = ConnectionAdmissionSelection(),
                selectedPolicyProviders = emptySet(), plugins = catalog.descriptors.associate { it.id to ResolvedRoomPlugin(it.id, it.version, it.apiVersion) },
                recommendationImports = emptyList(), fieldSources = emptyMap(), effectiveValues = emptyMap(), effectiveDigest = "0".repeat(64),
                lobbyWriters = writers)
            val server = ServerRef(ClusterId("test"), ServerId("writers"))
            val game = FakeGame().apply { players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1,
                team = LobbyTeam.Fixed(0), ai = false, spectator = false)) }
            var settings = LobbySettings(LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("old.tmx")),
                AiDifficulty.EASY, StartingUnitsId("1"), FogMode.BASIC, StartingCredits.Default, 1f, false, false)
            val destination = LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId("基础-锈迹峡谷.tmx"))
            game.catalog = LobbyCatalog(game.generation, listOf(LobbyMapOption(destination, "Canyon")), emptyList())
            val observation = object : MatchObservation by game {
                override fun snapshot() = game.snapshot().copy(lobbySettings = settings)
            }
            val applied = mutableListOf<LobbyAction>()
            val control = object : RoomControl by game {
                override fun lobbyOperationSupport(): Set<LobbyOperationKind> = setOf(LobbyOperationKind.UPDATE_SETTINGS)
                override fun applyGuardedLobbyAction(request: LobbyRequest, expected: LobbyWritePrecondition): OperationResult {
                    val scope = tserver.api.MessageScope(expected.sessionId.value, expected.instanceId,
                        expected.generation.value, tserver.api.RoomPhase.LOBBY)
                    assertEquals(LobbyFactsProjector.precondition(scope, observation.snapshot()), expected,
                        "The production path must supply the full final write precondition")
                    return applyLobbyAction(request)
                }
                override fun applyLobbyAction(request: LobbyRequest): OperationResult {
                    applied += request.action
                    settings = settings.copy(map = (request.action as LobbyAction.UpdateSettings).patch.map!!)
                    return OperationResult.Accepted
                }
            }
            lateinit var room: ComposedGameRoom
            room = ComposedGameRoom(server, { RoomRef(server, RoomInstanceId(UUID.randomUUID().toString())) },
                OfficialRoomMode.GAME, OfficialRoomFactory { ref, _ ->
                    val policies = requireNotNull(room.roomPolicyRuntime)
                    HostedGameRoom(GameSession(game.ports().copy(room = control, observation = observation), policyRuntime = policies), directory.parent,
                        catalog, roomRef = ref, policyRuntime = policies)
                }, ComposedRoomPlugins(directory, catalog, required = writers.owners, resolvedSpec = spec))
            try {
                assertEquals(OperationResult.Accepted, room.open())
                assertTrue(room.admissionOpen())
                room.step()
                for (id in listOf("sdk-writer", "rival")) {
                    val actual = Files.readAllLines(directory.resolve("$id/results.txt")).single()
                    assertEquals((if (id == selected) "ACCEPTED" else "NOT_ALLOWED") + ":old.tmx:old.tmx", actual)
                }
                assertEquals(if (selected == null) 0 else 1, applied.size)
                assertEquals(if (selected == null) "old.tmx" else destination.id.value, settings.map.id.value)
                room.step()
                assertEquals(if (selected == null) 0 else 1, applied.size)
            } finally { assertEquals(OperationResult.Accepted, room.close()) }
        }
    }
}
