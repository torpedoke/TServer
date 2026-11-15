package tserver.plugins.fixedteams

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
import tserver.api.io.CancellationSignal
import tserver.api.policy.*
import tserver.api.room.*
import tserver.room.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.logging.Logger

class FixedSlotAiBootstrapTest {
    private fun rejectBeforeExecution(h: Harness, code: String = "PLAN_PRECONDITION_CHANGED") {
        val id = h.results.keys.last()
        val old = h.results.getValue(id)
        h.results[id] = LobbyPlanResult(id, old.scope, old.expectedRevision, LobbyPlanStatus.REJECTED,
            old.changes.map { LobbyChangeResult(it.index, LobbyChangeStatus.REJECTED, code) })
        h.revision++
    }

    @Test fun mapChangeBeforeAddCanReplanWithoutDuplicateAi(@TempDir dir: Path) {
        val h = Harness(dir)
        h.autoExecute = false
        h.observe(); h.observe()
        rejectBeforeExecution(h)
        h.observe()
        assertTrue(h.status().contains("PRECONDITION_REPLAN"), h.status())
        assertTrue(h.members.isEmpty())
        h.autoExecute = true
        h.settle()
        assertEquals(2, h.addCount(), "First plan was rejected without executing any change")
        assertEquals(1, h.members.size)
        assertEquals(1, h.members.single().slot)
        assertEquals(h.operationKeys.size, h.operationKeys.distinct().size, "Replan must not reuse rejected operation key")
    }

    @Test fun repeatedPreconditionChangesHaveBoundedRetries(@TempDir dir: Path) {
        val h = Harness(dir); h.autoExecute = false
        h.observe(); h.observe()
        repeat(4) { index ->
            rejectBeforeExecution(h); h.observe()
            if (index < 3) h.observe()
        }
        repeat(5) { h.observe() }
        assertEquals(4, h.addCount())
        assertTrue(h.status().contains("AI初始化=BLOCKED"), h.status())
        assertTrue(h.members.isEmpty())
    }

    @Test fun otherRejectionsAndIncompleteReceiptsNeverReplan(@TempDir dir: Path) {
        for (kind in listOf("denied", "incomplete", "affected")) {
            val h = Harness(dir.resolve(kind)); h.autoExecute = false
            h.observe(); h.observe()
            rejectBeforeExecution(h, if (kind == "denied") "NOT_ALLOWED" else "PLAN_PRECONDITION_CHANGED")
            val id = h.results.keys.last(); val result = h.results.getValue(id)
            if (kind != "denied") h.results[id] = LobbyPlanResult(id, result.scope, result.expectedRevision,
                result.status, if (kind == "incomplete") result.changes.take(1) else result.changes.map {
                    LobbyChangeResult(it.index, it.status, it.code, listOf(ai("unexpected", 0).ref))
                })
            repeat(6) { h.observe() }
            assertEquals(1, h.addCount())
            assertTrue(h.status().contains("AI初始化=BLOCKED"), h.status())
        }
    }


    @Test fun emptyHostYieldsOnceThenAddsMovesAndReadsBackMapping(@TempDir dir: Path) {
        val h = Harness(dir)
        assertTrue(h.plans.isEmpty(), "onEnable only registers")
        assertEquals(GateDecision.Deny(GateReason.NOT_READY), h.start())
        ConnectionAdmissionStage.entries.forEach { assertEquals(denied(), h.admit(it)) }
        h.observe()
        assertTrue(h.plans.isEmpty(), "First observation must let the ledger publish")
        assertEquals(1, h.wakeups)
        assertTrue(h.status().contains("AI初始化=WAITING"))
        h.observe()
        assertEquals(1, h.addCount())
        assertEquals(0, h.members.single().slot, "Backend AddAi picks smallest free slot")
        assertTrue(h.status().contains("AI初始化=ADD_PENDING"))
        assertEquals(denied(), h.admit())
        h.observe()
        val move = h.plans.flatMap { it.changes }.filterIsInstance<LobbyChange.Move>().single()
        assertEquals(0, move.member.slot)
        assertEquals(1, move.slot)
        assertEquals(h.members.single().joinSequence, move.member.joinSequence)
        assertTrue(h.status().contains("AI初始化=MOVE_PENDING"))
        assertEquals(denied(), h.admit())
        h.observe()
        assertTrue(h.status().contains("AI初始化=VERIFYING"))
        assertEquals(denied(), h.admit(), "Executed team patch still needs next authoritative observation")
        h.observe()
        assertTrue(h.status().contains("AI初始化=COMPLETE"), h.status())
        assertEquals(1, h.members.single().slot)
        assertEquals(1, h.members.single().team)
        assertEquals(true, h.settings.teamsLocked)
        assertEquals(GateDecision.Allow, h.start())
        ConnectionAdmissionStage.entries.forEach { assertEquals(ConnectionAdmissionDecision.Allow, h.admit(it)) }
        assertEquals(1, h.wakeups, "No timer/poll loop for stable snapshots")
        assertEquals(0, h.roomAdmissionRegistrations, "Closing room ledger would deadlock AddAi")
    }

    @Test fun existingAiIsAcceptedWithoutAddingOrMoving(@TempDir dir: Path) {
        val h = Harness(dir)
        h.members = listOf(ai("existing", 1, 0, 42))
        h.settle()
        assertEquals(0, h.addCount())
        assertTrue(h.plans.flatMap { it.changes }.none { it is LobbyChange.Move })
        assertEquals(1, h.members.single().team)
        assertTrue(h.status().contains("AI初始化=COMPLETE"))
    }

    @Test fun emptyTargetAddsOneAiWithoutRepurposingAnAiInAnotherSlot(@TempDir dir: Path) {
        val h = Harness(dir)
        val original = ai("original", 0, 0, 77)
        h.members = listOf(original)
        h.settle()
        assertEquals(1, h.addCount(), "An AI outside the target does not satisfy target initialization")
        assertEquals(2, h.members.size, "Bootstrap is not a global one-AI limit")
        assertEquals(original, h.members.single { it.id == original.id }, "Do not move, replace or remove the existing AI")
        val target = h.members.single { it.slot == 1 }
        assertNotEquals(original.id, target.id)
        assertEquals(true, target.ai)
        assertEquals(1, target.team)
        assertTrue(h.plans.flatMap { it.changes }.none {
            it is LobbyChange.Move || it is LobbyChange.RemoveAi || it is LobbyChange.KickPlayer || it is LobbyChange.SwapPlayers
        }, "AddAi already selected free slot 1; never borrow an AI from another slot")
        assertTrue(h.status().contains("AI初始化=COMPLETE"))
    }

    @Test fun targetHumanAndUnknownAreNeverOverwrittenEvenAfterLeaving(@TempDir dir: Path) {
        listOf(human("human", 1), ai("unknown", 1).copy(ai = null)).forEachIndexed { index, member ->
            val h = Harness(dir.resolve(index.toString()))
            h.members = listOf(member)
            h.observe()
            assertTrue(h.status().contains("AI初始化=BLOCKED"), h.status())
            assertTrue(h.status().contains(if (index == 0) "TARGET_HUMAN" else "TARGET_NOT_CONFIRMED_AI"))
            assertTrue(h.plans.isEmpty())
            h.members = emptyList(); h.revision++
            repeat(4) { h.observe() }
            assertTrue(h.plans.isEmpty(), "Consumed initial observation cannot respawn once obstacle leaves")
            assertEquals(denied(), h.admit())
        }
    }

    @Test fun stableNotificationsAndAiRemovalDoNotRecreateIt(@TempDir dir: Path) {
        val h = Harness(dir)
        h.settle()
        repeat(30) { h.observe() }
        assertEquals(1, h.addCount())
        h.members = emptyList(); h.revision++
        repeat(5) { h.observe() }
        assertEquals(1, h.addCount())
        assertTrue(h.status().contains("AI初始化=COMPLETE"))
        assertTrue(h.status().contains("BOOTSTRAP_AI_MISSING"))
        assertEquals(GateDecision.Deny(GateReason.NOT_READY), h.start())
        assertEquals(ConnectionAdmissionDecision.Allow, h.admit(), "Bootstrap-only admission need not close after completion")
    }

    @Test fun sameHostAcrossMatchesDoesNotInitializeButNewHostDoes(@TempDir dir: Path) {
        val h = Harness(dir)
        h.settle()
        h.scope = h.scope.copy(generation = 2, phase = RoomPhase.IN_MATCH); h.observe()
        ConnectionAdmissionStage.entries.forEach {
            assertEquals(ConnectionAdmissionDecision.Allow, h.admit(it), "Completed bootstrap must not override joinInMatch/reconnect")
        }
        h.members = emptyList(); h.revision++
        h.scope = h.scope.copy(generation = 3, phase = RoomPhase.LOBBY); repeat(4) { h.observe() }
        assertEquals(1, h.addCount())
        val original = h.scope
        h.scope = h.scope.copy(sessionId = "rebuilt"); h.settle()
        assertEquals(2, h.addCount())
        h.members = emptyList(); h.revision++
        h.scope = h.scope.copy(instanceId = "next-instance"); h.settle()
        assertEquals(3, h.addCount(), "Instance change without session change is still a new host")
        h.scope = original; h.members = emptyList(); h.revision++; repeat(3) { h.observe() }
        assertEquals(3, h.addCount(), "A previously consumed host is never forgotten")
    }

    @Test fun uncertainAcceptedAddAndMissingReceiptsNeverRetryAcrossGeneration(@TempDir dir: Path) {
        listOf("unknown", "missing", "affected", "partial").forEach { failure ->
            val h = Harness(dir.resolve(failure))
            h.observe(); h.observe()
            val id = h.results.keys.last()
            val old = h.results.getValue(id)
            when (failure) {
                "unknown" -> h.results[id] = LobbyPlanResult(id, old.scope, old.expectedRevision, LobbyPlanStatus.UNKNOWN, old.changes)
                "missing" -> h.queryFailure = LobbyPlanCode.NOT_FOUND
                "affected" -> h.results[id] = LobbyPlanResult(id, old.scope, old.expectedRevision, old.status,
                    old.changes.map { LobbyChangeResult(it.index, it.status, it.code) })
                "partial" -> h.results[id] = LobbyPlanResult(id, old.scope, old.expectedRevision, LobbyPlanStatus.PARTIAL, old.changes)
            }
            repeat(3) { h.observe() }
            assertEquals(1, h.addCount())
            assertTrue(h.plans.flatMap { it.changes }.none { it is LobbyChange.Move })
            assertTrue(h.status().contains(if (failure == "partial") "AI初始化=BLOCKED" else "AI初始化=UNKNOWN"), h.status())
            h.scope = h.scope.copy(generation = 7); h.members = emptyList(); h.revision++
            repeat(3) { h.observe() }
            assertEquals(1, h.addCount())
            assertNotEquals(GateDecision.Allow, h.start())
        }
    }

    @Test fun pendingAddIsNotRepeatedAndScopeExpiryDoesNotReplay(@TempDir dir: Path) {
        val h = Harness(dir)
        h.autoExecute = false
        h.observe(); h.observe()
        repeat(12) { h.observe() }
        assertEquals(1, h.addCount())
        assertTrue(h.status().contains("AI初始化=ADD_PENDING"))
        h.scope = h.scope.copy(generation = 2)
        h.observe()
        assertTrue(h.status().contains("SCOPE_EXPIRED"))
        assertTrue(h.status().contains("AI初始化=UNKNOWN"))
        repeat(8) { h.observe() }
        assertEquals(1, h.addCount())
    }

    @Test fun staleAiIncarnationCannotMoveReplacementHuman(@TempDir dir: Path) {
        val h = Harness(dir)
        h.observe(); h.observe()
        val added = h.members.single()
        val replacement = human(added.id, added.slot).copy(joinSequence = added.joinSequence + 100)
        h.members = listOf(replacement); h.revision++
        repeat(3) { h.observe() }
        assertEquals(listOf(replacement), h.members)
        assertTrue(h.status().contains("STALE_AI"))
        assertEquals(1, h.addCount())
        assertTrue(h.plans.flatMap { it.changes }.none { it is LobbyChange.Move })
    }

    @Test fun targetRaceAfterAddBlocksWithoutSwapKickOrReadd(@TempDir dir: Path) {
        val h = Harness(dir)
        h.observe(); h.observe()
        h.members += human("racing", 1); h.revision++
        repeat(4) { h.observe() }
        assertTrue(h.status().contains("TARGET_OCCUPIED_AFTER_ADD"))
        assertEquals(1, h.addCount())
        assertEquals(1, h.members.single { it.id == "racing" }.slot)
        assertTrue(h.plans.flatMap { it.changes }.none { it is LobbyChange.Move || it is LobbyChange.SwapPlayers || it is LobbyChange.KickPlayer })
        assertEquals(denied(), h.admit(ConnectionAdmissionStage.FINAL_REGISTER))
    }

    @Test fun leavingAndJoiningOtherSlotsUseStablePairsNotShuffle(@TempDir dir: Path) {
        val h = Harness(dir)
        h.settle()
        h.members += (0..12).filter { it != 1 }.map { human("p$it", it) }; h.revision++
        repeat(3) { h.observe() }
        assertTrue(h.members.all { it.team == TEAMS.getValue(it.slot) })
        val before = h.members.associate { it.id to it.team }
        h.members = h.members.filterNot { it.slot == 7 }; h.revision++; h.observe()
        assertTrue(h.members.all { it.team == before[it.id] })
        h.members += human("replacement", 7); h.revision++; repeat(3) { h.observe() }
        assertEquals(0, h.members.single { it.id == "replacement" }.team)
        assertEquals(1, h.addCount())
    }

    @Test fun unavailableGateDomainOrWriterRefusesBeforeAddingWithDiagnosis(@TempDir dir: Path) {
        listOf("policies", "connection", "start-denied", "members", "teams").forEach { missing ->
            val h = Harness(dir.resolve(missing), capabilities = when (missing) {
                "policies" -> setOf(HostCapability.CONNECTION_ADMISSION)
                "connection" -> setOf(HostCapability.POLICIES)
                else -> setOf(HostCapability.POLICIES, HostCapability.CONNECTION_ADMISSION)
            }, startAuthorized = missing != "start-denied")
            if (missing == "members" || missing == "teams") h.deniedWriter = missing
            repeat(5) { h.observe() }
            assertTrue(h.members.isEmpty(), h.status())
            assertTrue(h.status().contains("AI初始化=BLOCKED"))
            assertTrue(h.status().contains(when (missing) {
                "policies" -> "START_GATE_UNAVAILABLE"
                "connection" -> "CONNECTION_ADMISSION_UNAVAILABLE"
                "start-denied" -> "START_GATE_NOT_AUTHORIZED"
                else -> "room.spec.writers.$missing=tserver-fixed-teams"
            }), h.status())
            assertTrue(h.submissions <= 1, "No admission retry on stable facts")
        }
    }

    @Test fun disabledConfigAndUnconfiguredBootstrapNeverAdd(@TempDir dir: Path) {
        val h = Harness(dir, enabled = false)
        repeat(5) { h.observe() }
        assertTrue(h.plans.isEmpty())
        assertEquals(GateDecision.Allow, h.start())
        assertEquals(ConnectionAdmissionDecision.Allow, h.admit())
        assertTrue(h.status().contains("AI初始化=DISABLED"))
    }

    @Test fun droppedReceiptsDoNotResetWithMatchGeneration(@TempDir dir: Path) {
        val h = Harness(dir)
        h.observe(); h.observe()
        h.receipts = AutomationExecutionBatch(droppedThroughSequence = 9)
        h.observe()
        assertTrue(h.status().contains("RECEIPT_GAP"))
        h.scope = h.scope.copy(generation = 2); h.members = emptyList(); h.revision++
        repeat(4) { h.observe() }
        assertEquals(1, h.addCount())
        assertTrue(h.status().contains("AI初始化=UNKNOWN"))
    }

    @Test fun disableAndReenableSamePluginInstanceCannotResurrect(@TempDir dir: Path) {
        val h = Harness(dir)
        h.settle(); h.plugin.onDisable()
        assertNull(h.listener); assertNull(h.startPolicy); assertNull(h.connectionPolicy)
        h.members = emptyList(); h.revision++
        h.plugin.onEnable(h); repeat(5) { h.observe() }
        assertEquals(1, h.addCount())
        assertTrue(h.status().contains("AI初始化=COMPLETE"))
    }

    private class Harness(override val dataDirectory: Path, enabled: Boolean = true,
                          private val capabilities: Set<HostCapability> = setOf(HostCapability.POLICIES, HostCapability.CONNECTION_ADMISSION),
                          private val startAuthorized: Boolean = true) : PluginContext {
        override val logger = Logger.getAnonymousLogger()
        override fun supports(capability: HostCapability) = capability in capabilities
        val plugin = FixedTeamsPlugin()
        var scope = MessageScope("session", "instance", 1, RoomPhase.LOBBY)
        var revision = 1L
        var members = emptyList<LobbyMemberState>()
        var settings = LobbySettingsState(teamsLocked = false, fixedTeams = false, allowSpectators = true, capacity = 13)
        var listener: RoomAutomationListener? = null
        var startPolicy: StartGatePolicy? = null
        var connectionPolicy: ConnectionAdmissionPolicy? = null
        var wakeups = 0
        var roomAdmissionRegistrations = 0
        var submissions = 0
        var autoExecute = true
        var deniedWriter: String? = null
        var queryFailure: LobbyPlanCode? = null
        var receipts = AutomationExecutionBatch()
        private var sequence = 100L
        val plans = mutableListOf<LobbyPlan>()
        val operationKeys = mutableListOf<String>()
        val results = linkedMapOf<LobbyOperationId, LobbyPlanResult>()
        private val handlers = mutableMapOf<String, PluginCommandHandler>()
        private val room = RoomRef(ServerRef(ClusterId("test"), ServerId("fixed-ai")), RoomInstanceId("room"))
        override val commands = object : PluginCommands {
            override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration {
                handlers[command.name] = handler
                return Registration { handlers.remove(command.name) }
            }
        }
        override val policies = object : PluginPolicies {
            override fun registerController(name: String, policy: ControllerPolicy): Registration = error("not used")
            override fun registerStartGate(name: String, policy: StartGatePolicy): Registration {
                check(startAuthorized) { "domain not granted" }
                assertEquals("fixed-teams", name)
                startPolicy = policy
                return Registration { startPolicy = null }
            }
            override fun registerAdmissionGate(name: String, policy: AdmissionGatePolicy): Registration {
                roomAdmissionRegistrations++
                error("Room-wide gate deadlocks AI occupancy; use request-specific provider")
            }
            override fun registerAutomaticEnd(name: String, policy: AutomaticEndPolicy): Registration = error("not used")
        }
        override val connectionAdmission = object : PluginConnectionAdmission {
            override fun register(name: String, policy: ConnectionAdmissionPolicy): Registration {
                assertEquals("bootstrap-ai", name)
                connectionPolicy = policy
                return Registration { connectionPolicy = null }
            }
        }
        override val roomAutomation = object : PluginRoomAutomation {
            override fun subscribe(listener: RoomAutomationListener): Registration = error("No tick polling")
            override fun subscribeChanges(listener: RoomAutomationListener): Registration {
                this@Harness.listener = listener
                return Registration { this@Harness.listener = null }
            }
            override fun requestObservation(): Boolean { wakeups++; return listener != null }
            override fun requestStart(snapshot: AutomationSnapshot) = RoomStartResult.UNAVAILABLE
            override fun drainExecutions(): AutomationExecutionBatch = receipts.also { receipts = AutomationExecutionBatch() }
            override val lobbyAutomation = object : PluginLobbyAutomation {
                override fun snapshot(snapshot: AutomationSnapshot): LobbyStateResult = LobbyStateResult.Available(
                    LobbyState(scope, revision, null, members, settings, null, LobbyOperation.entries.toList()))
                override fun submit(snapshot: AutomationSnapshot, operationKey: String, plan: LobbyPlan): LobbyPlanSubmission {
                    submissions++
                    if (deniedWriter == "members" && plan.changes.any { it == LobbyChange.AddAi } ||
                        deniedWriter == "teams" && plan.changes.any { it is LobbyChange.SettingsPatch || it is LobbyChange.Move || it is LobbyChange.SetTeam })
                        return LobbyPlanSubmission.Rejected(LobbyPlanCode.NOT_ALLOWED)
                    operationKeys += operationKey
                    plans += plan
                    val id = LobbyOperationId("plan-${plans.size}")
                    val changes = plan.changes.mapIndexed { index, change ->
                        val affected = if (autoExecute) apply(change) else emptyList()
                        LobbyChangeResult(index, if (autoExecute) LobbyChangeStatus.CONFIRMED else LobbyChangeStatus.PENDING,
                            if (autoExecute) "CONFIRMED" else "PENDING", affected)
                    }
                    if (autoExecute) revision++
                    results[id] = LobbyPlanResult(id, scope, plan.expectedRevision,
                        if (autoExecute) LobbyPlanStatus.CONFIRMED else LobbyPlanStatus.PENDING, changes)
                    return LobbyPlanSubmission.Accepted(id)
                }
                override fun operation(id: LobbyOperationId): LobbyPlanLookup = queryFailure?.let { LobbyPlanLookup.Rejected(it) }
                    ?: results[id]?.let { LobbyPlanLookup.Available(it) } ?: LobbyPlanLookup.Rejected(LobbyPlanCode.NOT_FOUND)
                override fun players(snapshot: AutomationSnapshot): LobbyPlayersResult = error("use snapshot")
                override fun setTeam(snapshot: AutomationSnapshot, playerId: String, team: Int, expectedSlot: Int?): LobbyAutomationResult = error("use plan")
                override fun movePlayer(snapshot: AutomationSnapshot, playerId: String, slot: Int?, team: Int?, expectedSlot: Int?): LobbyAutomationResult = error("use plan")
                override fun setMap(snapshot: AutomationSnapshot, map: LobbyMapSelection): LobbyAutomationResult = error("use plan")
                override fun updateSettings(snapshot: AutomationSnapshot, aiDifficulty: LobbyAiDifficulty?,
                    startingUnits: String?, fog: LobbyFogMode?, startingCredits: LobbyStartingCredits?, incomeMultiplier: Float?,
                    noNukes: Boolean?, sharedControl: Boolean?, teamsLocked: Boolean?): LobbyAutomationResult = error("use plan")
            }
        }
        init {
            Files.createDirectories(dataDirectory)
            Files.writeString(dataDirectory.resolve("fixed-teams.properties"),
                "enabled=$enabled\nlockTeams=true\nbootstrapAiSlot=1\n" + TEAMS.entries.joinToString("") { "slot.${it.key}=${it.value}\n" })
            plugin.onEnable(this)
        }
        fun observe() { listener!!.observe(AutomationSnapshot(scope, members.map {
            AutomationPlayer(it.id, it.slot, it.connected, it.remoteHuman, it.ai, it.spectator)
        })) }
        fun settle() { repeat(7) { observe() }; assertTrue(status().contains("AI初始化=COMPLETE"), status()) }
        fun addCount() = plans.sumOf { it.changes.count { change -> change == LobbyChange.AddAi } }
        fun status() = handlers.getValue("fixedteams").execute(object : CommandCall {
            override fun argument(name: String): String? = null
            override val room: RoomActions get() = error("unused")
        }).text
        fun start(): GateDecision = startPolicy!!.decide(StartFacts(room, scope, revision, GamePhase.LOBBY,
            RoomViewSnapshot(scope, revision, null, members.filter { it.connected }.map {
                ConnectionView(it.id, null, it.id, it.slot, it.team, false, it.remoteHuman, it.ai, it.spectator, null)
            }, null, null, settings.teamsLocked)))
        fun admit(stage: ConnectionAdmissionStage = ConnectionAdmissionStage.DIRECT): ConnectionAdmissionDecision {

            var result: ConnectionAdmissionDecision? = null
            connectionPolicy!!.evaluate(ConnectionAdmissionFacts("request", room, null, null, stage, 1, AdmissionIdentity(),
                scope, if (scope.phase == RoomPhase.LOBBY) GamePhase.LOBBY else GamePhase.IN_MATCH,
                RoomSampleQuality.FRESH, revision, 1, Instant.now().plusSeconds(10),
                Duration.ofSeconds(10), Duration.ofSeconds(5)), object : ConnectionAdmissionCompletion {
                override val cancellation = CancellationSignal { false }
                override fun complete(decision: ConnectionAdmissionDecision): Boolean { result = decision; return true }
            })
            return requireNotNull(result)
        }
        private fun apply(change: LobbyChange): List<LobbyMemberRef> = when (change) {
            LobbyChange.AddAi -> {
                val slot = (0 until requireNotNull(settings.capacity)).first { slot -> members.none { it.slot == slot } }
                val next = ai("ai-${++sequence}", slot, slot % 2, sequence)
                members += next
                listOf(next.ref)
            }
            is LobbyChange.SettingsPatch -> {
                settings = settings.copy(teamsLocked = change.teamsLocked ?: settings.teamsLocked,
                    fixedTeams = change.fixedTeams ?: settings.fixedTeams)
                emptyList()
            }
            is LobbyChange.SetTeam -> {
                val current = members.single { it.ref == change.member }
                val updated = current.copy(team = change.team)
                members = members.map { if (it.ref == current.ref) updated else it }
                listOf(updated.ref)
            }
            is LobbyChange.Move -> {
                val current = members.single { it.ref == change.member }
                check(members.none { it.slot == change.slot && it.id != current.id })
                val updated = current.copy(slot = requireNotNull(change.slot), team = change.team ?: current.team)
                members = members.map { if (it.ref == current.ref) updated else it }
                listOf(updated.ref)
            }
            else -> error("Bootstrap must not swap, kick or remove members")
        }
    }

    companion object {
        private val TEAMS = mapOf(0 to 0, 7 to 0, 1 to 1, 2 to 2, 8 to 2, 3 to 3, 9 to 3,
            4 to 4, 10 to 4, 5 to 5, 11 to 5, 6 to 6, 12 to 6)
        private fun ai(id: String, slot: Int, team: Int = 0, join: Long = slot.toLong() + 1) =
            LobbyMemberState(id, join, slot, true, false, true, false, team)
        private fun human(id: String, slot: Int) =
            LobbyMemberState(id, slot.toLong() + 1, slot, true, true, false, false, 0)
        private fun denied() = ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.NOT_READY)
    }
}
