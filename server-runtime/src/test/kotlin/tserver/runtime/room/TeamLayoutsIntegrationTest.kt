package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
import tserver.game.*
import tserver.plugins.fixedteams.FixedTeamsPlugin
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.command.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger

/** Real plugin -> command authorization -> change subscription -> writer coordinator -> guarded backend. */
class TeamLayoutsIntegrationTest {
    @Test fun builtInCommandsUseRealPermissionAndCoordinatedWrites(@TempDir dir: Path) {
        Fixture(dir).use { f ->
            f.step()
            assertEquals(CommandStatus.DENIED, f.command("setteams ffa", "guest").status)
            assertTrue(f.actions.isEmpty())
            assertEquals(CommandStatus.ACCEPTED, f.command("setteams ffa", "host").status)
            assertTrue(f.actions.isEmpty(), "Command only records intent; no stale snapshot writes")
            f.step()
            assertTrue(f.actions.isNotEmpty())
            assertEquals(3, f.game.players.map { it.team }.toSet().size)
            assertTrue(f.command("fixedteams").text.contains("已应用=false"))
            f.step()
            assertTrue(f.command("fixedteams").text.contains("已应用=true"))
            val count = f.actions.size
            repeat(4) { f.step() }
            assertEquals(count, f.actions.size)
            f.game.players += f.player("new", 3, 0)
            f.step()
            assertEquals(count, f.actions.size, "One-shot layout does not become a hidden persistent mode")
            f.game.phase = EnginePhase.IN_MATCH
            assertEquals(CommandStatus.DENIED, f.command("setteams ffa", "host").status)
        }
    }

    @Test fun builtInPersistentModeReactsToMembershipWithoutRewritingEveryone(@TempDir dir: Path) {
        Fixture(dir).use { f ->
            f.step()
            assertEquals(CommandStatus.ACCEPTED, f.command("teammode ffa", "host").status)
            f.step(); f.step()
            val prior = f.game.players.associate { it.id to it.team }
            f.actions.clear()
            f.game.players += f.player("new", 3, 0)
            f.step(); f.step()
            assertEquals(prior, f.game.players.filter { it.id.value != "new" }.associate { it.id to it.team })
            assertEquals(listOf(PlayerId("new")), f.actions.filterIsInstance<LobbyAction.SetTeam>().map { it.player })
            assertEquals(4, f.game.players.map { it.team }.toSet().size)
            f.actions.clear()
            f.game.players = f.game.players.filter { it.id.value != "guest" }
            f.step(); f.step()
            assertTrue(f.actions.isEmpty(), "Leaving creates a vacancy, never a reshuffle")
        }
    }

    @Test fun unselectedWriterIsRejectedRatherThanBypassingCoordination(@TempDir dir: Path) {
        Fixture(dir, selected = false).use { f ->
            f.step()
            assertEquals(CommandStatus.ACCEPTED, f.command("setteams ffa", "host").status)
            f.step()
            assertTrue(f.actions.isEmpty())
            assertTrue(f.command("fixedteams").text.contains("room.spec.writers.teams=tserver-fixed-teams"))
        }
    }

    @Test fun deferredControllerIntentIsRecheckedBeforeWriting(@TempDir dir: Path) {
        Fixture(dir).use { f ->
            f.step()
            f.command("setteams ffa", "host")
            f.game.controller = PlayerId("guest")
            f.step()
            assertTrue(f.actions.isEmpty())
            assertTrue(f.command("fixedteams").text.contains("命令已过期"))
        }
    }

    private class Fixture(dir: Path, selected: Boolean = true) : AutoCloseable {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            controller = PlayerId("host")
        }
        var locked = false
        var rules = LobbyRulesObservation(false, true, 16)
        val actions = mutableListOf<LobbyAction>()
        fun player(id: String, slot: Int, team: Int) = PlayerView(PlayerId(id), game.generation, slot, true, true,
            slot.toLong() + 1, team = LobbyTeam.Fixed(team), ai = false, spectator = false)
        init { game.players = listOf(player("host", 0, 0), player("guest", 1, 0), player("other", 2, 0)) }
        fun raw() = game.snapshot().copy(teamsLocked = locked, lobbyRules = rules, lobbySettings = LobbySettings(
            tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.SKIRMISH, LobbyMapId("test-map")),
            AiDifficulty.NORMAL, StartingUnitsId("1"), FogMode.BASIC, StartingCredits.Default, 1f, false, false))
        fun scope() = MessageScope(game.report().sessionId.value, game.messageInstanceId, game.generation.value,
            if (game.phase == EnginePhase.LOBBY) RoomPhase.LOBBY else RoomPhase.IN_MATCH)
        val control = object : RoomControl by game {
            override fun lobbyOperationSupport() = LobbyOperationKind.entries.toSet()
            override fun applyGuardedLobbyAction(request: LobbyRequest, expected: LobbyWritePrecondition): OperationResult {
                assertEquals(LobbyFactsProjector.precondition(scope(), raw()), expected)
                actions += request.action
                when (val action = request.action) {
                    is LobbyAction.SetTeam -> game.players = game.players.map { if (it.id == action.player) it.copy(team = action.team) else it }
                    is LobbyAction.UpdateSettings -> {
                        locked = action.patch.teamsLocked ?: locked
                        rules = rules.copy(fixedTeams = action.patch.fixedTeams ?: rules.fixedTeams,
                            allowSpectators = action.patch.allowSpectators ?: rules.allowSpectators)
                    }
                    is LobbyAction.MovePlayer -> game.players = game.players.map {
                        if (it.id == action.player) it.copy(slot = (action.position as? LobbyPosition.Slot)?.index ?: (100 + it.joinSequence.toInt()),
                            spectator = action.position == LobbyPosition.Spectator, team = action.team ?: it.team) else it
                    }
                    is LobbyAction.SwapPlayers -> {
                        val first = game.players.single { it.id == action.first.player }
                        val second = game.players.single { it.id == action.second.player }
                        game.players = game.players.map { when (it.id) { first.id -> it.copy(slot = second.slot); second.id -> it.copy(slot = first.slot); else -> it } }
                    }
                    else -> error("Unexpected layout effect: " + action)
                }
                return OperationResult.Accepted
            }
        }
        val session = GameSession(game.ports().copy(room = control, observation = object : MatchObservation by game {
            override fun snapshot() = raw()
        }))
        val commands = SessionCommands(session)
        val plugin = FixedTeamsPlugin()
        private var active = true
        init {
            Files.createDirectories(dir)
            Files.writeString(dir.resolve("fixed-teams.properties"), "enabled=false\nlockTeams=false\n")
            commands.configureLobbyWriters(RoomWriteSelection(teams = if (selected) "tserver-fixed-teams" else null))
            plugin.onEnable(object : PluginContext {
                override val dataDirectory = dir
                override val logger = Logger.getAnonymousLogger()
                override val commands = this@Fixture.commands.pluginCommands("tserver-fixed-teams") { active }
                override val roomAutomation = this@Fixture.commands.pluginRoomAutomation("tserver-fixed-teams") { active }
            })
        }
        fun step() = commands.observePlugins(raw(), scope())
        fun command(text: String, actor: String? = null): CommandMessage {
            val replies = mutableListOf<CommandMessage>()
            val submitted = commands.dispatcher.submit(text, CommandInvocation(
                actor?.let { CommandSource.Player(PlayerId(it)) } ?: CommandSource.Console,
                CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it }))
            commands.dispatcher.drain()
            return replies.lastOrNull() ?: submitted
        }
        override fun close() { plugin.onDisable(); active = false; commands.close() }
    }
}
