package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.policy.ConnectionAdmissionSelection
import tserver.api.policy.PolicySelection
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
import java.util.zip.ZipInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AutomationProductionBindingTest {
    @TempDir lateinit var root: Path
    private fun install(directory: Path): PluginCatalog {
        Files.createDirectories(directory)
        val bytes = requireNotNull(javaClass.getResourceAsStream("/compat/api9-lobby-writer.jar")).use { it.readBytes() }
        assertEquals("9625dc96a9ff2b5214f6fb8f8bd36941206b98f9eb479312516c5815a93b8e09",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
        Files.write(directory.resolve("legacy-writer.jar"), bytes)
        // Same unchanged class bytes, a second descriptor/lease. No compilation against API10.
        ZipOutputStream(Files.newOutputStream(directory.resolve("rival.jar"))).use { output ->
            ZipInputStream(bytes.inputStream()).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val content = input.readBytes()
                    output.putNextEntry(ZipEntry(entry.name))
                    output.write(if (entry.name == "tserver-plugin.properties") content.toString(Charsets.UTF_8)
                        .replace("id=legacy-writer", "id=rival").toByteArray() else content)
                    output.closeEntry()
                }
            }
        }
        return PluginCatalog.scan(directory)
    }

    @Test fun frozenApi9PluginsUseProductionSelectionAndShareReadOnlyObservationBoundary() {
        for (selected in listOf<String?>(null, "legacy-writer", "rival")) {
            val directory = root.resolve(selected ?: "none").resolve("plugins")
            val catalog = install(directory)
            for ((id, team) in listOf("legacy-writer" to "1", "rival" to "2")) {
                Files.createDirectories(directory.resolve(id))
                Files.writeString(directory.resolve("$id/team.txt"), team)
            }
            val writers = RoomWriteSelection(teams = selected)
            val spec = ResolvedRoomSpec(
                specId = "writer-test", schema = 1, desiredRevision = 1, roomType = StandardRoomTypes.GAME,
                components = emptySet(), includeDefaults = true, excludedDefaults = emptySet(),
                enabledPlugins = setOf("legacy-writer", "rival"), disabledPlugins = emptySet(), requiredPlugins = writers.owners,
                authorizations = emptyMap(), policySelection = PolicySelection(), connectionAdmissionSelection = ConnectionAdmissionSelection(),
                selectedPolicyProviders = emptySet(), plugins = catalog.descriptors.associate { it.id to ResolvedRoomPlugin(it.id, it.version, it.apiVersion) },
                recommendationImports = emptyList(), fieldSources = emptyMap(), effectiveValues = emptyMap(), effectiveDigest = "0".repeat(64),
                lobbyWriters = writers)
            val server = ServerRef(ClusterId("test"), ServerId("writers"))
            val game = FakeGame().apply { players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1,
                team = LobbyTeam.Fixed(0), ai = false, spectator = false)) }
            val applied = mutableListOf<LobbyAction>()
            val control = object : RoomControl by game {
                // This fixture implements the original team writer contract, not every optional backend feature.
                override fun lobbyOperationSupport(): Set<LobbyOperationKind> = setOf(
                    LobbyOperationKind.SET_TEAM, LobbyOperationKind.MOVE_PLAYER, LobbyOperationKind.SET_TEAMS_LOCKED)
                override fun applyGuardedLobbyAction(request: LobbyRequest, expected: LobbyWritePrecondition): OperationResult {
                    val scope = tserver.api.MessageScope(expected.sessionId.value, expected.instanceId,
                        expected.generation.value, tserver.api.RoomPhase.LOBBY)
                    assertEquals(LobbyFactsProjector.precondition(scope, game.snapshot()), expected,
                        "The production path must supply the full final write precondition")
                    return applyLobbyAction(request)
                }
                override fun applyLobbyAction(request: LobbyRequest): OperationResult {
                    applied += request.action
                    if (request.action is LobbyAction.SetTeam) {
                        val action = request.action as LobbyAction.SetTeam
                        game.players = game.players.map { if (it.id == action.player) it.copy(team = action.team) else it }
                    }
                    return OperationResult.Accepted
                }
            }
            lateinit var room: ComposedGameRoom
            room = ComposedGameRoom(server, { RoomRef(server, RoomInstanceId(UUID.randomUUID().toString())) },
                OfficialRoomMode.GAME, OfficialRoomFactory { ref, _ ->
                    val policies = requireNotNull(room.roomPolicyRuntime)
                    HostedGameRoom(GameSession(game.ports().copy(room = control), policyRuntime = policies), directory.parent,
                        catalog, roomRef = ref, policyRuntime = policies)
                }, ComposedRoomPlugins(directory, catalog, required = writers.owners, resolvedSpec = spec))
            try {
                assertEquals(OperationResult.Accepted, room.open())
                assertTrue(room.admissionOpen())
                room.step()
                for (id in listOf("legacy-writer", "rival")) {
                    val actual = Files.readAllLines(directory.resolve("$id/results.txt")).single()
                    assertEquals((if (id == selected) "ACCEPTED" else "NOT_ALLOWED") + ":0:0", actual)
                }
                assertEquals(if (selected == null) 0 else 1, applied.size)
                assertEquals(LobbyTeam.Fixed(when(selected) { "legacy-writer" -> 1; "rival" -> 2; else -> 0 }), game.players.single().team)
                room.step()
                assertEquals(if (selected == null) 0 else 2, applied.size)
            } finally { assertEquals(OperationResult.Accepted, room.close()) }
        }
    }
}
