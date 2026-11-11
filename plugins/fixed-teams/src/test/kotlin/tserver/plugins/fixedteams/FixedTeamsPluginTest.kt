package tserver.plugins.fixedteams

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
import tserver.api.policy.*
import tserver.api.room.*
import tserver.room.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger

class FixedTeamsPluginTest {
    @Test fun queueAdmissionIsNotReadbackAndAnUnknownResultNeverRetries(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nslot.0=1\n")
        run.context.members = listOf(member("one", 0, 0))
        run.context.applyAccepted = false
        run.observe()
        assertEquals(1, run.context.plans.size)
        assertTrue(run.status().contains("已应用=false"))
        run.context.outcome = LobbyPlanStatus.UNKNOWN
        run.observe()
        run.observe()
        assertEquals(1, run.context.plans.size)
        assertTrue(run.status().contains("执行待人工核验=true"))
        assertEquals(ReplyStatus.REJECTED, run.command("teammode", "ffa").status)
    }

    @Test fun configuredSlotsUseOnePlanThenReadBackTeamsAndLock(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=true\nslot.0=1\nslot.1=0\n")
        run.context.members = listOf(member("one", 0, 0), member("two", 1, 1))
        run.observe()
        val changes = run.context.plans.single().changes
        assertEquals(listOf("one", "two"), changes.filterIsInstance<LobbyChange.SetTeam>().map { it.member.id })
        assertEquals(LobbyChange.SettingsPatch(teamsLocked = true), changes.last())
        assertTrue(run.status().contains("已应用=false"))
        run.observe()
        assertTrue(run.status().contains("已应用=true"))
        run.observe()
        assertEquals(1, run.context.plans.size)
        assertTrue(run.context.changeSubscription)
    }

    @Test fun nativeFixedTeamsIsDisabledBeforeSettingCustomTeams(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nslot.0=2\n")
        run.context.settings = run.context.settings.copy(fixedTeams = true)
        run.context.members = listOf(member("one", 0, 0))
        run.observe()
        assertEquals(LobbyChange.SettingsPatch(fixedTeams = false), run.context.plans.single().changes.first())
        assertEquals(2, run.context.members.single().team)
    }

    @Test fun definiteAdmissionFailureWaitsForFactsOrExplicitCommand(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=true\nslot.0=1\n")
        run.context.members = listOf(member("one", 0, 0))
        run.context.admission = LobbyPlanCode.NOT_ALLOWED
        run.observe()
        run.observe()
        assertEquals(1, run.context.submissions)
        assertTrue(run.status().contains("room.spec.writers.teams=tserver-fixed-teams"))
        run.context.admission = null
        run.context.revision++
        run.observe()
        run.observe()
        assertTrue(run.status().contains("已应用=true"))
    }

    @Test fun oneShotCommandUsesNextAuthorizedBoundaryAndDoesNotReapplyForJoins(@TempDir dir: Path) {
        val run = Running(dir)
        run.context.members = listOf(member("host", 0, 0), member("two", 1, 0), member("three", 2, 0))
        run.observe()
        assertEquals(ReplyStatus.ACCEPTED, run.command("setteams", "ffa", actor("host")).status)
        assertEquals(1, run.context.wakeups)
        assertTrue(run.context.plans.isEmpty())
        run.observe()
        assertEquals(3, run.context.members.map { it.team }.toSet().size)
        assertTrue(run.status().contains("已应用=false"))
        run.observe()
        assertTrue(run.status().contains("已应用=true"))
        val original = run.context.members.associate { it.id to it.team }
        run.context.members += member("later", 3, 0)
        run.context.revision++
        run.observe()
        assertEquals(1, run.context.plans.size)
        assertEquals(original, run.context.members.filter { it.id != "later" }.associate { it.id to it.team })
        assertEquals(0, run.context.members.last().team)
    }

    @Test fun allBuiltInCommandsAreDeclaredAsControllerOnlyAndOnlyInLobby(@TempDir dir: Path) {
        val run = Running(dir)
        for (name in listOf("setteams", "teammode")) {
            assertEquals(CommandAccess.ROOM_CONTROLLER, run.context.commandsByName.getValue(name).first.access)
            assertEquals(setOf(RoomPhase.LOBBY), run.context.commandsByName.getValue(name).first.phases)
        }
        assertEquals(CommandAccess.EVERYONE, run.context.commandsByName.getValue("fixedteams").first.access)
        assertEquals(listOf("teams", "设置队伍"), run.context.commandsByName.getValue("setteams").first.aliases)
    }

    @Test fun persistentFfaAddsOnlyTheNewMemberAndDoesNotRenumberOnLeave(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nmode=ffa\n")
        run.context.members = listOf(member("host", 0, 0), member("two", 1, 1), member("three", 2, 2))
        run.observe()
        assertTrue(run.context.plans.isEmpty())
        run.context.members += member("later", 3, 0)
        run.context.revision++
        run.observe()
        assertEquals(setOf("later"), run.context.plans.single().changes.filterIsInstance<LobbyChange.SetTeam>().map { it.member.id }.toSet())
        run.observe()
        val laterTeam = run.context.members.last().team
        run.context.members = run.context.members.filter { it.id != "two" }
        run.context.revision++
        run.observe()
        assertEquals(1, run.context.plans.size)
        assertEquals(laterTeam, run.context.members.last().team)
        assertEquals(2, run.context.members.single { it.id == "three" }.team)
    }

    @Test fun groupsRequireExactTeamsAndIgnoreSpectatorsWhileCountingAi(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nmode=2v2v2v2\n")
        run.context.members = (0..7).map { member("p" + it, it, it / 2, ai = it == 7) }
        run.observe()
        assertEquals(GateDecision.Allow, run.gate())
        run.context.members += member("observer", 10, null, spectator = true)
        assertEquals(GateDecision.Allow, run.gate())
        run.context.members = run.context.members.filter { it.id != "p7" }
        assertEquals(GateDecision.Deny(GateReason.NOT_READY), run.gate())
        run.context.members += member("extra", 8, 0)
        assertEquals(GateDecision.Deny(GateReason.NOT_READY), run.gate())
    }

    @Test fun extraPlayerIsMovedToSpectatorOnlyWhenBackendAllowsIt(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nmode=2v2\n")
        run.context.members = (0..4).map { member("p" + it, it, it / 2) }
        run.context.settings = run.context.settings.copy(allowSpectators = false)
        run.observe()
        assertTrue(run.context.plans.isEmpty())
        assertEquals(GateDecision.Deny(GateReason.NOT_READY), run.gate())
        run.context.settings = run.context.settings.copy(allowSpectators = true)
        run.context.revision++
        run.observe()
        assertEquals(1, run.context.members.count { it.spectator == true })
        run.observe()
        assertEquals(GateDecision.Allow, run.gate())
    }

    @Test fun switchingOffDoesNotMoveMembersOrUndoAnExistingLock(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=true\nmode=ffa\n")
        run.context.members = listOf(member("host", 0, 0), member("two", 1, 1))
        run.context.settings = run.context.settings.copy(teamsLocked = true)
        run.observe()
        val before = run.context.members
        assertEquals(ReplyStatus.ACCEPTED, run.command("teammode", "off").status)
        assertEquals(GateDecision.Deny(GateReason.NOT_READY), run.gate())
        run.observe()
        assertTrue(run.status().contains("固定分队：关闭"))
        assertEquals(before, run.context.members)
        assertTrue(run.context.plans.isEmpty())
        assertEquals(true, run.context.settings.teamsLocked)
    }

    @Test fun staleControllerAndCrossGenerationIntentsNeverExecute(@TempDir dir: Path) {
        val run = Running(dir)
        run.context.members = listOf(member("host", 0, 0), member("two", 1, 0))
        run.observe()
        run.command("setteams", "ffa", actor("host"))
        run.context.controller = "two"
        run.observe()
        assertTrue(run.context.plans.isEmpty())
        assertTrue(run.status().contains("房主或连接已变化"))
        run.command("setteams", "ffa")
        run.context.scope = run.context.scope.copy(generation = 2)
        run.observe()
        assertTrue(run.context.plans.isEmpty())
    }

    @Test fun partialFailureDoesNotReplayAtTheSameRevision(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nmode=ffa\n")
        run.context.members = listOf(member("host", 0, 0), member("two", 1, 0))
        run.context.applyAccepted = false
        run.observe()
        run.context.outcome = LobbyPlanStatus.PARTIAL
        run.observe()
        run.observe()
        assertEquals(1, run.context.plans.size)
        assertTrue(run.status().contains("PARTIAL"))
    }

    @Test fun absentSlotMappingsDoNotPretendToBeStrictPlayerCounts(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=true\nslot.9=1\n")
        run.context.members = listOf(member("host", 0, 0))
        run.observe()
        assertTrue(run.context.plans.isEmpty())
        assertEquals(GateDecision.Allow, run.gate())
    }

    @Test fun disableRevokesAllRegistrations(@TempDir dir: Path) {
        val run = Running(dir)
        run.plugin.onDisable()
        assertNull(run.context.listener)
        assertNull(run.context.startGate)
        assertTrue(run.context.commandsByName.isEmpty())
    }

    @Test fun departureBetweenConfirmationAndReadbackRetainsSurvivingTeamMemory(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nmode=2t\n")
        run.context.members = listOf(member("a", 0, 0), member("b", 1, 0), member("c", 2, 0))
        run.observe()
        assertEquals(1, run.context.plans.size)
        assertEquals(1, run.context.members.single { it.id == "c" }.team)
        run.context.members = run.context.members.filter { it.id != "c" }
        run.context.revision++
        run.observe()
        assertEquals(1, run.context.plans.size, "A confirmed departed member cannot erase other players' stable assignments")
        assertEquals(listOf(0, 0), run.context.members.map { it.team })
        assertTrue(run.status().contains("满足开局编队条件=false"))
    }

    @Test fun expiredCommandDoesNotConsumeTheActiveModesOnlyJoinNotification(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nmode=ffa\n")
        run.context.members = listOf(member("host", 0, 0), member("two", 1, 1))
        run.observe()
        assertEquals(ReplyStatus.ACCEPTED, run.command("teammode", "off", actor("host")).status)
        run.context.controller = "two"
        run.context.members += member("new", 2, 0)
        run.context.revision++
        run.observe()
        assertEquals(1, run.context.plans.size, "The old mode must reconcile in the same notification as a rejected command")
        assertEquals(3, run.context.members.map { it.team }.toSet().size)
        run.observe()
        assertTrue(run.status().contains("固定分队：启用"))
    }

    @Test fun blockedNewLayoutDoesNotDiscardTheExistingModeJoinWakeup(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nmode=ffa\n")
        run.context.members = listOf(member("host", 0, 0), member("two", 1, 1))
        run.observe()
        run.command("setteams", "20v20")
        run.context.members += member("new", 2, 0)
        run.context.revision++
        run.observe()
        assertEquals(1, run.context.plans.size)
        assertEquals(3, run.context.members.map { it.team }.toSet().size)
    }

    @Test fun unknownNonRemoteAiCannotBeFilteredOutOfTheStrictGate(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nlockTeams=false\nmode=2v2v2v2\n")
        run.context.members = (0..7).map { member("p" + it, it, it / 2) }
        run.observe()
        assertEquals(GateDecision.Allow, run.gate())
        run.context.members += member("unknown", 8, 0).copy(remoteHuman = false, ai = null)
        assertEquals(GateDecision.Deny(GateReason.FACTS_UNAVAILABLE), run.gate())
        run.observe()
        assertTrue(run.context.plans.isEmpty())
        assertEquals(GateDecision.Deny(GateReason.FACTS_UNAVAILABLE), run.gate())
    }

    private class Running(dir: Path, config: String = "enabled=false\nlockTeams=false\n") {
        val context = TestContext(dir)
        val plugin = FixedTeamsPlugin()
        init {
            Files.createDirectories(dir)
            Files.writeString(dir.resolve("fixed-teams.properties"), config)
            plugin.onEnable(context)
        }
        fun observe() = context.listener!!.observe(context.automationSnapshot())
        fun command(name: String, layout: String? = null, actor: CommandActor? = null): CommandResponse =
            context.commandsByName.getValue(name).second.execute(object : CommandCall {
                override fun argument(name: String) = layout.takeIf { name == "布局" }
                override val actor = actor
                override val room: RoomActions get() = error("not used")
            })
        fun status() = command("fixedteams").text
        fun gate(): GateDecision = context.startGate!!.decide(StartFacts(
            RoomRef(ServerRef(ClusterId("test"), ServerId("teams")), RoomInstanceId("room")),
            context.scope, 1, GamePhase.LOBBY,
            RoomViewSnapshot(context.scope, context.revision, null, context.members.filter { it.connected }.map { p ->
                ConnectionView(p.id, null, p.id, p.slot, p.team, p.id == context.controller, p.remoteHuman, p.ai, p.spectator, null)
            }, null, null, context.settings.teamsLocked)))
    }

    private class TestContext(override val dataDirectory: Path) : PluginContext {
        override val logger = Logger.getAnonymousLogger()
        override fun supports(capability: HostCapability) = capability == HostCapability.POLICIES
        var listener: RoomAutomationListener? = null
        var startGate: StartGatePolicy? = null
        var changeSubscription = false
        var wakeups = 0
        var revision = 1L
        var scope = MessageScope("session", "instance", 1, RoomPhase.LOBBY)
        var controller: String? = "host"
        var members = emptyList<LobbyMemberState>()
        var settings = LobbySettingsState(
            map = LobbyMapSelection(LobbyMapType.SKIRMISH, "test-map"), aiDifficulty = LobbyAiDifficulty.NORMAL,
            startingUnits = "1", fog = LobbyFogMode.BASIC, startingCredits = LobbyStartingCredits.Default,
            incomeMultiplier = 1f, noNukes = false, sharedControl = false,
            teamsLocked = false, fixedTeams = false, allowSpectators = true, capacity = 16)
        var supported = LobbyOperation.entries.toList()
        var applyAccepted = true
        var admission: LobbyPlanCode? = null
        var outcome = LobbyPlanStatus.PENDING
        var submissions = 0
        val plans = mutableListOf<LobbyPlan>()
        val commandsByName = linkedMapOf<String, Pair<PluginCommand, PluginCommandHandler>>()
        fun automationSnapshot() = AutomationSnapshot(scope, members.map {
            AutomationPlayer(it.id, it.slot, it.connected, it.remoteHuman, it.ai, it.spectator)
        }, controller)
        override val commands = object : PluginCommands {
            override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration {
                check(command.name !in commandsByName)
                commandsByName[command.name] = command to handler
                return Registration { commandsByName.remove(command.name) }
            }
        }
        override val policies = object : PluginPolicies {
            override fun registerController(name: String, policy: ControllerPolicy): Registration = error("not used")
            override fun registerStartGate(name: String, policy: StartGatePolicy): Registration {
                startGate = policy
                return Registration { startGate = null }
            }
            override fun registerAdmissionGate(name: String, policy: AdmissionGatePolicy): Registration = error("not used")
            override fun registerAutomaticEnd(name: String, policy: AutomaticEndPolicy): Registration = error("not used")
        }
        override val roomAutomation = object : PluginRoomAutomation {
            override fun subscribe(listener: RoomAutomationListener): Registration = error("must use change-driven observation")
            override fun subscribeChanges(listener: RoomAutomationListener): Registration {
                changeSubscription = true
                this@TestContext.listener = listener
                return Registration { this@TestContext.listener = null }
            }
            override fun requestObservation(): Boolean { wakeups++; return listener != null }
            override fun requestStart(snapshot: AutomationSnapshot) = RoomStartResult.UNAVAILABLE
            override val lobbyAutomation = object : PluginLobbyAutomation {
                override fun snapshot(snapshot: AutomationSnapshot): LobbyStateResult = LobbyStateResult.Available(
                    LobbyState(scope, revision, null, members, settings, null, supported))
                override fun submit(snapshot: AutomationSnapshot, operationKey: String, plan: LobbyPlan): LobbyPlanSubmission {
                    submissions++
                    admission?.let { return LobbyPlanSubmission.Rejected(it) }
                    plans += plan
                    outcome = LobbyPlanStatus.PENDING
                    if (applyAccepted) {
                        plan.changes.forEach(::applyChange)
                        revision++
                        outcome = LobbyPlanStatus.CONFIRMED
                    }
                    return LobbyPlanSubmission.Accepted(LobbyOperationId("op-" + plans.size))
                }
                override fun operation(id: LobbyOperationId): LobbyPlanLookup = LobbyPlanLookup.Available(
                    LobbyPlanResult(id, scope, revision, outcome, plans.last().changes.indices.map {
                        LobbyChangeResult(it, if (outcome == LobbyPlanStatus.CONFIRMED) LobbyChangeStatus.CONFIRMED else LobbyChangeStatus.REJECTED,
                            if (outcome == LobbyPlanStatus.CONFIRMED) "CONFIRMED" else "TEST_RESULT")
                    }))
                override fun players(snapshot: AutomationSnapshot): LobbyPlayersResult = error("use frozen LobbyState")
                override fun setTeam(snapshot: AutomationSnapshot, playerId: String, team: Int, expectedSlot: Int?): LobbyAutomationResult = error("use plan")
                override fun movePlayer(snapshot: AutomationSnapshot, playerId: String, slot: Int?, team: Int?, expectedSlot: Int?): LobbyAutomationResult = error("use plan")
                override fun setMap(snapshot: AutomationSnapshot, map: LobbyMapSelection): LobbyAutomationResult = error("use plan")
                override fun updateSettings(snapshot: AutomationSnapshot, aiDifficulty: LobbyAiDifficulty?,
                    startingUnits: String?, fog: LobbyFogMode?, startingCredits: LobbyStartingCredits?, incomeMultiplier: Float?,
                    noNukes: Boolean?, sharedControl: Boolean?, teamsLocked: Boolean?): LobbyAutomationResult = error("use plan")
            }
        }
        private fun applyChange(change: LobbyChange) {
            when (change) {
                is LobbyChange.SetTeam -> members = members.map { if (it.id == change.member.id) it.copy(team = change.team) else it }
                is LobbyChange.SettingsPatch -> settings = settings.copy(
                    teamsLocked = change.teamsLocked ?: settings.teamsLocked,
                    fixedTeams = change.fixedTeams ?: settings.fixedTeams,
                    allowSpectators = change.allowSpectators ?: settings.allowSpectators)
                is LobbyChange.Move -> members = members.map { if (it.id == change.member.id)
                    it.copy(slot = change.slot ?: (100 + it.joinSequence.toInt()), spectator = change.slot == null,
                        team = if (change.slot == null) null else change.team ?: it.team) else it }
                is LobbyChange.SwapPlayers -> {
                    val a = members.single { it.id == change.first.id }
                    val b = members.single { it.id == change.second.id }
                    members = members.map { when (it.id) { a.id -> it.copy(slot = b.slot); b.id -> it.copy(slot = a.slot); else -> it } }
                }
                else -> error("unexpected membership operation")
            }
        }
    }

    companion object {
        private fun member(id: String, slot: Int, team: Int?, ai: Boolean = false, spectator: Boolean = false) =
            LobbyMemberState(id, slot.toLong() + 1, slot, true, !ai, ai, spectator, team)
        private fun actor(id: String) = CommandActor(id, id, 0, 0, true, MessageTarget("session", "instance", id), null)
    }
}
