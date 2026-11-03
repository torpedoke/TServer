package tserver.plugins.fixedteams

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
import tserver.api.policy.GateDecision
import tserver.api.policy.GateReason
import tserver.api.policy.PluginPolicies
import tserver.api.policy.StartGatePolicy
import tserver.api.room.ConnectionView
import tserver.api.room.RoomViewSnapshot
import tserver.room.RoomRef
import tserver.room.RoomInstanceId
import tserver.room.ServerId
import tserver.room.ServerRef
import tserver.room.ClusterId
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger

class FixedTeamsPluginTest {
    @Test fun acceptedQueueDoesNotReportAppliedAndUnknownNeverAutoRetries(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nslot.0=1\n")
        run.context.applyAccepted = false
        val state = snapshot(player("one", 0))
        run.observe(state)
        assertTrue(run.command().text.contains("已应用=false"))
        run.context.receipts += AutomationExecutionResult(1, 1, state.scope, AutomationOperationKind.SET_TEAM,
            AutomationExecutionState.UNKNOWN, "LOBBY_EFFECT_UNCONFIRMED")
        run.context.teamWrites.clear()
        run.observe(state)
        run.observe(state)
        assertTrue(run.context.teamWrites.isEmpty())
        assertTrue(run.command().text.contains("执行待人工核验=true"))
    }

    @Test
    fun `matching roster writes teams then lock using the same observation`(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=true\nslot.0=1\nslot.1=0\n")
        val snapshot = snapshot(
            player("one", 0),
            player("two", 1),
        )
        run.observe(snapshot)
        assertEquals(listOf("one:1@0", "two:0@1"), run.context.teamWrites)
        assertFalse(run.context.lockWrites.isEmpty())
        run.context.teamsLocked = true
        run.observe(snapshot)
        assertEquals(RoomPhase.LOBBY, run.context.listener!!.let { snapshot.scope.phase })
        assertTrue(run.command().text.contains("已应用=true"))
    }

    @Test
    fun `roster teams from previous observation skip redundant writes`(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=true\nslot.0=1\n")
        val initial = snapshot(player("one", 0))
        run.observe(initial)
        run.context.teamWrites.clear()
        run.context.teamsLocked = true
        run.context.lockWrites.clear()
        run.observe(initial)
        assertTrue(run.context.teamWrites.isEmpty())
        assertTrue(run.context.lockWrites.isEmpty())
    }

    @Test
    fun `failed write is not reported as locked and is retried on a later callback`(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=true\nslot.0=1\n")
        run.context.teamResult = LobbyAutomationResult.STALE
        run.observe(snapshot(player("one", 0)))
        assertTrue(run.context.lockWrites.isEmpty())
        assertTrue(run.command().text.contains("已应用=false"))

        run.context.teamResult = LobbyAutomationResult.ACCEPTED
        run.observe(snapshot(player("one", 0)))
        assertEquals(listOf(true), run.context.lockWrites)
    }

    @Test
    fun `missing configured slot is allowed but never fabricates a lock`(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=true\nslot.2=1\n")
        run.observe(snapshot(player("one", 0)))
        assertTrue(run.context.teamWrites.isEmpty())
        assertTrue(run.context.lockWrites.isEmpty())
        assertTrue(run.command().text.contains("已应用=true"),
            "an absent configured slot is not an active target")
    }

    @Test
    fun `real unlocked state is repaired once and trusted lock avoids repeated writes`(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=true\nslot.0=1\n")
        val state = snapshot(player("one", 0))
        run.context.teams["one"] = 1
        run.context.teamsLocked = false
        run.observe(state)
        assertEquals(listOf(true), run.context.lockWrites)
        assertTrue(run.context.teamWrites.isEmpty(), "correct teams are not rewritten just to repair the lock")

        run.context.lockWrites.clear()
        run.context.teamsLocked = true
        run.observe(state)
        assertEquals(emptyList<Boolean>(), run.context.lockWrites, "a fresh true readback stops retries")

        run.context.teamsLocked = false
        run.observe(state)
        assertEquals(listOf(true), run.context.lockWrites, "a fresh unlocked readback is repaired")
    }

    @Test
    fun `disabled plugin neither registers observer enforcement nor writes`(@TempDir dir: Path) {
        val run = Running(dir, "enabled=false\nlockTeams=true\nslot.0=1\n")
        run.observe(snapshot(player("one", 0)))
        assertTrue(run.context.teamWrites.isEmpty())
        assertTrue(run.context.lockWrites.isEmpty())
        assertTrue(run.command().text.contains("已应用=true"),
            "disabled mode is a no-op, not an unsuccessful application")
    }

    @Test
    fun `start gate denies only mismatched configured connections`(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=true\nslot.0=1\n")
        val scope = MessageScope("session", "instance", 1, RoomPhase.LOBBY)
        fun facts(team: Int, locked: Boolean? = null) = tserver.api.policy.StartFacts(
            RoomRef(
                ServerRef(ClusterId("cluster"), ServerId("server")),
                RoomInstanceId("room"),
            ),
            scope,
            1,
            tserver.room.GamePhase.LOBBY,
            RoomViewSnapshot(scope, 1, null, listOf(
                ConnectionView("one", null, "one", 0, team, false, true, false, false, "p1"),
            ), null, null, locked),
        )
        assertEquals(GateDecision.Deny(GateReason.POLICY), run.context.startGate!!.decide(facts(1)))
        assertEquals(GateDecision.Deny(GateReason.POLICY), run.context.startGate!!.decide(facts(0)))
        assertEquals(GateDecision.Deny(GateReason.POLICY), run.context.startGate!!.decide(facts(1, locked = false)))
        assertEquals(GateDecision.Allow, run.context.startGate!!.decide(facts(1, locked = true)))
    }

    @Test
    fun `start gate ignores absent targets and has no effect without assignments`(@TempDir dir: Path) {
        fun gate(config: String, slot: Int, locked: Boolean?): GateDecision {
            val run = Running(dir.resolve("gate-${config.hashCode()}-$slot"), config)
            val scope = MessageScope("session", "instance", 1, RoomPhase.LOBBY)
            val facts = tserver.api.policy.StartFacts(
                RoomRef(
                    ServerRef(ClusterId("cluster"), ServerId("server")),
                    RoomInstanceId("room"),
                ),
                scope,
                1,
                tserver.room.GamePhase.LOBBY,
                RoomViewSnapshot(scope, 1, null, listOf(
                    ConnectionView("one", null, "one", slot, 0, false, true, false, false, "p1"),
                ), null, null, locked),
            )
            return run.context.startGate!!.decide(facts)
        }

        assertEquals(GateDecision.Allow, gate("enabled=true\nlockTeams=true\n", slot = 0, locked = null))
        assertEquals(GateDecision.Allow,
            gate("enabled=true\nlockTeams=true\nslot.9=1\n", slot = 0, locked = null))
        assertEquals(GateDecision.Deny(GateReason.POLICY),
            gate("enabled=true\nlockTeams=false\nslot.0=1\n", slot = 0, locked = null))
        assertEquals(GateDecision.Deny(GateReason.POLICY),
            gate("enabled=true\nlockTeams=true\nslot.0=1\n", slot = 0, locked = false))
    }

    private class Running(dir: Path, config: String) {
        val context = TestContext(dir)
        val plugin = FixedTeamsPlugin()
        init {
            Files.createDirectories(dir)
            Files.writeString(dir.resolve("fixed-teams.properties"), config)
            plugin.onEnable(context)
        }
        fun observe(snapshot: AutomationSnapshot) = context.listener!!.observe(snapshot)
        fun command() = context.handler!!.execute(object : CommandCall {
            override fun argument(name: String): String? = null
            override val room: RoomActions get() = error("not used")
        })
    }

    private class TestContext(override val dataDirectory: Path) : PluginContext {
        override val logger = Logger.getAnonymousLogger()
        override fun supports(capability: HostCapability) = capability == HostCapability.POLICIES
        var handler: PluginCommandHandler? = null
        var listener: RoomAutomationListener? = null
        var startGate: StartGatePolicy? = null
        var teamResult = LobbyAutomationResult.ACCEPTED
        var lockResult = LobbyAutomationResult.ACCEPTED
        var teamsLocked: Boolean? = null
        var applyAccepted = true
        val receipts = mutableListOf<AutomationExecutionResult>()
        val teamWrites = mutableListOf<String>()
        val lockWrites = mutableListOf<Boolean>()
        val teams = mutableMapOf<String, Int?>()
        override val commands = object : PluginCommands {
            override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration {
                this@TestContext.handler = handler
                return Registration { this@TestContext.handler = null }
            }
        }
        override val policies = object : PluginPolicies {
            override fun registerController(name: String, policy: tserver.api.policy.ControllerPolicy): Registration =
                error("not used")
            override fun registerStartGate(name: String, policy: StartGatePolicy): Registration {
                startGate = policy
                return Registration { startGate = null }
            }
            override fun registerAdmissionGate(name: String,
                                               policy: tserver.api.policy.AdmissionGatePolicy): Registration =
                error("not used")
            override fun registerAutomaticEnd(name: String,
                                              policy: tserver.api.policy.AutomaticEndPolicy): Registration =
                error("not used")
        }
        override val roomAutomation = object : PluginRoomAutomation {
            override fun drainExecutions() = AutomationExecutionBatch(receipts.toList()).also { receipts.clear() }
            override fun subscribe(listener: RoomAutomationListener): Registration {
                this@TestContext.listener = listener
                return Registration { this@TestContext.listener = null }
            }
            override fun requestStart(snapshot: AutomationSnapshot) = RoomStartResult.UNAVAILABLE
            override val lobbyAutomation = object : PluginLobbyAutomation {
                override fun players(snapshot: AutomationSnapshot): LobbyPlayersResult =
                    LobbyPlayersResult.Available(snapshot.players.map { player ->
                        LobbyPlayerState(player.id, player.slot, teams[player.id], player.connected,
                            player.ai, player.spectator)
                    }, teamsLocked)
                override fun setTeam(snapshot: AutomationSnapshot, playerId: String, team: Int,
                                     expectedSlot: Int?): LobbyAutomationResult {
                    teamWrites += "$playerId:$team@$expectedSlot"
                    if (applyAccepted && teamResult == LobbyAutomationResult.ACCEPTED) teams[playerId] = team
                    return teamResult
                }
                override fun movePlayer(snapshot: AutomationSnapshot, playerId: String, slot: Int?,
                                        team: Int?, expectedSlot: Int?): LobbyAutomationResult =
                    error("not used")
                override fun updateSettings(
                    snapshot: AutomationSnapshot,
                    map: LobbyMapSelection?,
                    aiDifficulty: LobbyAiDifficulty?,
                    startingUnits: String?,
                    fog: LobbyFogMode?,
                    startingCredits: LobbyStartingCredits?,
                    incomeMultiplier: Float?,
                    noNukes: Boolean?,
                    sharedControl: Boolean?,
                    teamsLocked: Boolean?,
                ): LobbyAutomationResult {
                    if (teamsLocked != null) {
                        lockWrites += teamsLocked
                    }
                    return lockResult
                }
            }
        }
    }

    companion object {
        private fun player(id: String, slot: Int) =
            AutomationPlayer(id, slot, true, true, false, false)
        private fun snapshot(vararg players: AutomationPlayer) =
            AutomationSnapshot(MessageScope("session", "instance", 1, RoomPhase.LOBBY), players.toList())
    }
}
