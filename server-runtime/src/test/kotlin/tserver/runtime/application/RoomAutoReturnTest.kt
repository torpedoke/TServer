package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.AutomaticEndAction
import tserver.api.policy.AutomaticEndDecision
import tserver.api.policy.AutomaticEndIntentFailure
import tserver.api.policy.AutomaticEndIntentState
import tserver.api.policy.AutomaticEndProtectionKind
import tserver.api.policy.AutomaticEndProtectionRequest
import tserver.api.policy.AutomaticEndPolicy
import tserver.api.policy.PolicyId
import tserver.api.policy.PolicySelection
import tserver.game.*
import tserver.runtime.application.WorkerReplacementRequest
import tserver.runtime.application.WorkerReplacementSubmission
import tserver.room.ClusterId
import tserver.room.RoomInstanceId
import tserver.room.RoomRef
import tserver.room.ServerId
import tserver.room.ServerRef
import tserver.runtime.*
import tserver.runtime.policy.RoomPolicyRuntime
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class RoomAutoReturnTest {
    private class Fixture(
        policy: RoomAutoReturnPolicy = RoomAutoReturnPolicy(emptyGrace = Duration.ofSeconds(30)),
        outcomePolicy: MatchOutcomePolicy = MatchOutcomePolicy.STANDARD_ELIMINATION,
        withPolicies: Boolean = false,
        replacementResult: WorkerReplacementSubmission? = null,
    ) {
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH; deferReturn = true }
        var now = 0L
        var replacementCalls = 0
        var phaseWhenReplacementRequested: EnginePhase? = null
        var replacementScope: MessageScope? = null
        var replacementOperationId: String? = null
        val replacement = replacementResult?.let { result ->
            WorkerReplacementRequest { scope, operationId ->
                replacementCalls++
                phaseWhenReplacementRequested = game.phase
                replacementScope = scope
                replacementOperationId = operationId
                result
            }
        }
        val runtime: RoomPolicyRuntime? = if (withPolicies) RoomPolicyRuntime(
            ROOM, clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), nanoTime = { now },
        ) else null
        val session = GameSession(game.ports(), outcomePolicy = outcomePolicy, policyRuntime = runtime, lifecycleNanoTime = { now })
        val auto = RoomAutoReturn(policy, { now }, runtime, replacement)
        val scope = MessageScope("fake", game.messageInstanceId, game.generation.value, RoomPhase.IN_MATCH)

        fun player(slot: Int = 0, connected: Boolean = true, human: Boolean = true, spectator: Boolean = false) = PlayerView(
            PlayerId("player-$slot"), game.generation, slot, connected, human, slot.toLong(),
            ai = !human, spectator = spectator, team = LobbyTeam.Fixed(slot),
            participantId = MatchParticipantId("participant-$slot"),
            matchState = PlayerMatchState(false, false, false, sampledTick = 4),
        )
        fun observe(snapshot: MatchSnapshot = game.snapshot().copy(matchRules = MatchRules(false))): Boolean {
            session.pollMatchEvents(snapshot)
            return auto.observe(session, snapshot)
        }
        fun infer(draw: Boolean = false) {
            game.players = listOf(player(0), player(1))
            observe()
            game.players = game.players.mapIndexed { index, player ->
                player.copy(matchState = player.matchState!!.copy(wipedOut = index == 0 || draw, sampledTick = 5))
            }
        }
        fun protect(kind: AutomaticEndProtectionKind = AutomaticEndProtectionKind.MATCH_DISPOSAL) =
            requireNotNull(runtime).forOwnerProtection(PLUGIN_OWNER) { true }.acquire(
                AutomaticEndProtectionRequest(scope, kind, "settlement", "request-1", Duration.ofMinutes(2)),
            )
    }

    @Test
    fun `official result starts countdown once and waits for lifecycle confirmation`() {
        val f = Fixture()
        f.game.players = listOf(f.player().let { it.copy(matchState = it.matchState!!.copy(victory = true)) })
        repeat(4) { f.observe() }
        assertEquals(1, f.game.returnCalls)
        assertEquals(30, f.game.lastReturnDelay)
        assertEquals(SessionEndReason.OFFICIAL_RESULT, f.session.lifecycleStatus()?.request?.reason)
        assertEquals(SessionEndState.PENDING, f.session.lifecycleStatus()?.state)
        assertEquals(EnginePhase.IN_MATCH, f.game.phase)
        f.game.completeDeferredReturn()
        assertEquals(SessionEndState.COMPLETED, f.session.pollLifecycle()?.state)
    }

    @Test
    fun `inferred winner and draw require explicit standard policy`() {
        for (draw in listOf(false, true)) {
            val official = Fixture()
            official.infer(draw)
            official.observe()
            assertNotNull(official.session.matchResult())
            assertEquals(0, official.game.returnCalls)

            val standard = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION))
            standard.infer(draw)
            standard.observe()
            assertEquals(1, standard.game.returnCalls)
            assertEquals(SessionEndReason.INFERRED_RESULT, standard.session.lifecycleStatus()?.request?.reason)
            assertEquals(draw, standard.session.matchResult()?.draw)
            assertTrue(standard.game.players.none { it.matchState?.victory == true })
        }
    }

    @Test
    fun `restart mode requests a close and one room rebuild`() {
        val f = Fixture(RoomAutoReturnPolicy(
            ResultReturnPolicy.STANDARD_ELIMINATION,
            delaySeconds = 10,
            endMode = BuiltInEndModes.RESTART_ROOM,
        ))
        f.game.deferDestroy = true
        f.infer()
        f.observe()

        assertEquals(SessionEndTarget.CLOSE, f.session.lifecycleStatus()?.request?.target)
        assertEquals(SessionEndReason.INFERRED_RESULT, f.session.lifecycleStatus()?.request?.reason)
        assertEquals(SessionEndState.PENDING, f.session.lifecycleStatus()?.state)
        assertNull(f.game.lastReturnDelay)
        assertEquals(PendingRoomTransition.RESTART, f.auto.consumeRoomTransition())
        assertNull(f.auto.consumeRoomTransition())
        assertEquals(EnginePhase.IN_MATCH, f.game.phase)
    }

    @Test
    fun `ordinary restart keeps the same worker even when replacement is available`() {
        val f = Fixture(RoomAutoReturnPolicy(
            ResultReturnPolicy.STANDARD_ELIMINATION,
            delaySeconds = 0,
            endMode = BuiltInEndModes.RESTART_ROOM,
        ), replacementResult = WorkerReplacementSubmission.ACCEPTED)
        f.infer()
        f.observe()

        assertEquals(0, f.replacementCalls)
        assertEquals(PendingRoomTransition.RESTART, f.auto.consumeRoomTransition())
    }

    @Test
    fun `settlement protection prevents restart until durable completion releases it`() {
        val f = Fixture(RoomAutoReturnPolicy(
            ResultReturnPolicy.STANDARD_ELIMINATION,
            delaySeconds = 0,
            endMode = BuiltInEndModes.RESTART_ROOM,
        ), withPolicies = true)
        f.game.deferDestroy = true
        f.observe()
        val lease = f.protect()
        f.infer()
        f.observe()
        assertNull(f.session.lifecycleStatus(), "Pending settlement must not close the game")
        assertNull(f.auto.consumeRoomTransition(), "Pending settlement must not rebuild the worker")
        f.now = Duration.ofSeconds(60).toNanos()
        f.observe()
        assertNull(f.session.lifecycleStatus())
        assertNull(f.auto.consumeRoomTransition())

        lease.close()
        f.observe()
        assertEquals(SessionEndTarget.CLOSE, f.session.lifecycleStatus()?.request?.target)
        assertEquals(SessionEndReason.INFERRED_RESULT, f.session.lifecycleStatus()?.request?.reason)
        assertEquals(PendingRoomTransition.RESTART, f.auto.consumeRoomTransition())
        assertNull(f.auto.consumeRoomTransition(), "The worker rebuild is emitted once")
        assertEquals(0, f.game.returnCalls, "Normal restart must not become a lobby return")
    }

    @Test
    fun `unknown end mode is rejected at construction instead of rewriting configuration`() {
        assertThrows(IllegalArgumentException::class.java) {
            RoomAutoReturnPolicy(endMode = "example:close-after-result")
        }
        assertThrows(IllegalStateException::class.java) { BuiltInEndModes.action("example:close-after-result") }
    }

    @Test
    fun `selected automatic end policy decides the action and delay`() {
        val f = Fixture(RoomAutoReturnPolicy(
            ResultReturnPolicy.STANDARD_ELIMINATION,
            delaySeconds = 7,
        ), withPolicies = true)
        var observedPlayers = 0
        var observedRecorded = 0
        f.runtime!!.select(PolicySelection(automaticEnd = PolicyId("example", "close-after-result")))
        f.runtime.forOwner(PLUGIN_OWNER) { true }.registerAutomaticEnd("close-after-result", AutomaticEndPolicy { facts ->
            observedPlayers = facts.players.size
            observedRecorded = facts.recordedResult?.winners?.size ?: 0
            if (facts.recordedResult == null) return@AutomaticEndPolicy AutomaticEndDecision.Wait
            AutomaticEndDecision.Propose(
                tserver.api.policy.AutomaticEndAction.CLOSE_ROOM,
                Duration.ofSeconds(3),
                "example-close",
            )
        })
        f.game.deferDestroy = true
        f.infer()
        f.observe()

        assertEquals(2, observedPlayers)
        assertEquals(1, observedRecorded)
        assertEquals(PendingRoomTransition.CLOSE, f.auto.consumeRoomTransition())
        assertEquals(SessionEndTarget.CLOSE, f.session.lifecycleStatus()?.request?.target)
        assertEquals(3, f.session.lifecycleStatus()?.request?.returnDelaySeconds)
        assertEquals(SessionEndReason.POLICY, f.session.lifecycleStatus()?.request?.reason)
    }

    @Test
    fun `worker recycle is requested before close without a same-JVM transition`() {
        val f = Fixture(withPolicies = true, replacementResult = WorkerReplacementSubmission.ACCEPTED)
        f.runtime!!.select(PolicySelection(automaticEnd = PolicyId("example", "recycle")))
        f.runtime.forOwner(PLUGIN_OWNER) { true }.registerAutomaticEnd("recycle", AutomaticEndPolicy { facts ->
            assertTrue(AutomaticEndAction.RECYCLE_WORKER in facts.supportedActions)
            if (facts.recordedResult == null) AutomaticEndDecision.Wait
            else AutomaticEndDecision.Propose(AutomaticEndAction.RECYCLE_WORKER, operationKey = "example-recycle")
        })
        f.infer()
        assertTrue(f.observe())

        assertEquals(1, f.replacementCalls)
        assertEquals(EnginePhase.IN_MATCH, f.phaseWhenReplacementRequested)
        assertEquals(f.scope, f.replacementScope)
        assertTrue(f.replacementOperationId.orEmpty().startsWith("worker-"))
        val receipt = f.runtime.forOwnerIntents(PLUGIN_OWNER) { true }.find(f.scope, "example-recycle")
        assertEquals(AutomaticEndIntentState.PENDING, receipt?.state)
        assertEquals(f.replacementOperationId, receipt?.attempts?.single()?.operationId)
        assertNull(f.session.lifecycleStatus())
        assertNull(f.auto.consumeRoomTransition())
    }

    @Test
    fun `worker recycle waits for a fresh matching proposal after its deadline`() {
        val f = Fixture(withPolicies = true, replacementResult = WorkerReplacementSubmission.ACCEPTED)
        val runtime = requireNotNull(f.runtime)
        val proposal = AutomaticEndDecision.Propose(AutomaticEndAction.RECYCLE_WORKER, Duration.ofSeconds(2), "retire")
        var decision: AutomaticEndDecision = proposal
        runtime.select(PolicySelection(automaticEnd = PolicyId("example", "fresh")))
        runtime.forOwner(PLUGIN_OWNER) { true }.registerAutomaticEnd("fresh", AutomaticEndPolicy { decision })
        assertFalse(f.observe())

        f.now += Duration.ofSeconds(3).toNanos()
        decision = AutomaticEndDecision.Wait
        assertFalse(f.observe())
        decision = proposal.copy(delay = Duration.ZERO)
        assertFalse(f.observe())
        assertEquals(0, f.replacementCalls)

        decision = proposal
        assertTrue(f.observe())
        assertEquals(1, f.replacementCalls)
    }

    @Test
    fun `worker recycle is rejected when the room has no supervised worker handoff`() {
        val f = Fixture(withPolicies = true)
        f.runtime!!.select(PolicySelection(automaticEnd = PolicyId("example", "recycle-unsupported")))
        f.runtime.forOwner(PLUGIN_OWNER) { true }.registerAutomaticEnd("recycle-unsupported", AutomaticEndPolicy { facts ->
            assertFalse(AutomaticEndAction.RECYCLE_WORKER in facts.supportedActions)
            if (facts.recordedResult == null) AutomaticEndDecision.Wait
            else AutomaticEndDecision.Propose(AutomaticEndAction.RECYCLE_WORKER, operationKey = "example-recycle-unsupported")
        })
        f.infer()
        f.observe()

        assertNull(f.session.lifecycleStatus())
        val receipt = f.runtime.forOwnerIntents(PLUGIN_OWNER) { true }.find(f.scope, "example-recycle-unsupported")
        assertEquals(AutomaticEndIntentState.REJECTED, receipt?.state)
        assertEquals(AutomaticEndIntentFailure.UNSUPPORTED_ACTION, receipt?.failure)
    }

    @Test
    fun `policy wait and provider failure both keep the room in the match`() {
        for (decide in listOf<AutomaticEndPolicy>(
            AutomaticEndPolicy { AutomaticEndDecision.Wait },
            AutomaticEndPolicy { error("provider exploded") },
        )) {
            val f = Fixture(withPolicies = true)
            f.runtime!!.select(PolicySelection(automaticEnd = PolicyId("example", "hold")))
            f.runtime.forOwner(PLUGIN_OWNER) { true }.registerAutomaticEnd("hold", decide)
            f.infer()
            f.observe()
            assertEquals(0, f.game.returnCalls)
            assertNull(f.session.lifecycleStatus())
        }
    }

    @Test fun `automatic return policy observes the actual connected account`() {
        val f = Fixture(withPolicies = true)
        val account = AuthenticatedPlayerAccount("account", "host", "subject")
        var seen: List<tserver.api.room.ConnectionView>? = null
        f.runtime!!.select(PolicySelection(automaticEnd = PolicyId("example", "account-probe")))
        f.runtime.forOwner(PLUGIN_OWNER) { true }.registerAutomaticEnd("account-probe", AutomaticEndPolicy { facts ->
            seen = facts.players
            AutomaticEndDecision.Wait
        })
        val player = f.player().copy(authenticatedAccount = account, clientFingerprint = "claim")
        f.game.players = listOf(player)
        f.observe()
        assertEquals(tserver.api.AuthenticatedAccount("account", "host", "subject"), seen!!.single().authenticatedAccount)
        f.game.players = listOf(player.copy(authenticatedAccount = null))
        f.observe()
        assertNull(seen!!.single().authenticatedAccount)
    }

    @Test
    fun `selected policy may keep the host default action`() {
        // OFFICIAL_ONLY 不认推断结果，这里用标准淘汰策略让推断结果驱动宿主默认动作。
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION), withPolicies = true)
        f.runtime!!.select(PolicySelection(automaticEnd = PolicyId("example", "default")))
        f.runtime.forOwner(PLUGIN_OWNER) { true }.registerAutomaticEnd("default", AutomaticEndPolicy {
            AutomaticEndDecision.UseDefault
        })
        f.infer()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(SessionEndTarget.RETURN_TO_LOBBY, f.session.lifecycleStatus()?.request?.target)
    }

    @Test
    fun `official only return accepts a later native victory without rewriting the recorded inferred result`() {
        val f = Fixture()
        f.infer()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        val recorded = f.session.matchResult()
        f.game.players = f.game.players.mapIndexed { index, player ->
            player.copy(matchState = player.matchState!!.copy(victory = index == 1, sampledTick = 6))
        }
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(SessionEndReason.OFFICIAL_RESULT, f.session.lifecycleStatus()?.request?.reason)
        assertEquals(recorded, f.session.matchResult())
        f.game.generation = MatchGeneration(2)
        assertFalse(f.session.hasOfficialVictoryAnnouncement())
    }

    @Test
    fun `default empty grace lasts two minutes and reconnect resets it`() {
        val f = Fixture(RoomAutoReturnPolicy())
        f.observe()
        f.now = Duration.ofSeconds(119).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.game.players = listOf(f.player())
        f.observe()
        f.game.players = emptyList()
        f.observe()
        f.now = Duration.ofSeconds(238).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.now = Duration.ofSeconds(239).toNanos()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(SessionEndReason.EMPTY_ROOM, f.session.lifecycleStatus()?.request?.reason)
    }

    @Test
    fun `empty room tolerates reconnect and counts spectators but not AI or disconnected humans`() {
        val f = Fixture()
        f.game.players = listOf(f.player(human = false), f.player(1, connected = false))
        f.observe()
        f.now = Duration.ofSeconds(29).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.game.players += f.player(2, spectator = true)
        f.now = Duration.ofSeconds(31).toNanos()
        f.observe()
        f.game.players = emptyList()
        f.observe()
        f.now = Duration.ofSeconds(60).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.now = Duration.ofSeconds(61).toNanos()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(0, f.game.lastReturnDelay)
        assertEquals(SessionEndReason.EMPTY_ROOM, f.session.lifecycleStatus()?.request?.reason)
        assertNull(f.session.matchResult(), "空房不能伪造胜负或发奖")
    }

    @Test
    fun `all humans leaving after a surrender returns as empty room without a winner`() {
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION, emptyGrace = Duration.ofSeconds(30)))
        f.game.players = listOf(f.player(0), f.player(1))
        f.observe()
        f.game.players = listOf(
            f.player(0).let {
                it.copy(matchState = it.matchState!!.copy(surrendered = true, sampledTick = 5))
            },
            f.player(1).let {
                it.copy(matchState = it.matchState!!.copy(sampledTick = 5))
            },
        )
        f.observe()
        f.game.players = listOf(
            f.player(0, connected = false).let {
                it.copy(matchState = it.matchState!!.copy(
                    surrendered = true,
                    wipedOut = true,
                    sampledTick = 6,
                ))
            },
            f.player(1, connected = false).let {
                it.copy(matchState = it.matchState!!.copy(sampledTick = 6))
            },
        )
        f.observe()
        assertNull(f.session.matchResult(), "全员离线后的采样不能伪造胜者")
        assertEquals(0, f.game.returnCalls)

        f.now = Duration.ofSeconds(30).toNanos()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(0, f.game.lastReturnDelay)
        assertEquals(SessionEndReason.EMPTY_ROOM, f.session.lifecycleStatus()?.request?.reason)
        assertNull(f.session.matchResult())
    }

    @Test
    fun `protection lease postpones the result return until it is released`() {
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION), withPolicies = true)
        f.observe()
        val lease = f.protect()
        f.infer()
        f.observe()
        assertEquals(0, f.game.returnCalls, "结算保护期间不得自动返厅")
        f.now = Duration.ofSeconds(60).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)

        lease.close()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(SessionEndReason.INFERRED_RESULT, f.session.lifecycleStatus()?.request?.reason)
    }

    @Test
    fun `protection stops accumulating empty time and expiry releases the room`() {
        val f = Fixture(RoomAutoReturnPolicy(emptyGrace = Duration.ofSeconds(30)), withPolicies = true)
        f.game.players = listOf(f.player(0))
        f.observe()
        val lease = f.protect(AutomaticEndProtectionKind.EMPTY_ROOM)
        f.game.players = emptyList()
        f.observe()
        f.now = Duration.ofSeconds(119).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls, "保护期间不累计无人时长")

        // 释放保护后重新计时：被保护的那段无人时长不计入宽限。
        lease.close()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.now = Duration.ofSeconds(148).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.now = Duration.ofSeconds(149).toNanos()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(SessionEndReason.EMPTY_ROOM, f.session.lifecycleStatus()?.request?.reason)
        assertEquals(0, f.game.lastReturnDelay)
    }

    @Test
    fun `expired protection stops holding the room without a close`() {
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION), withPolicies = true)
        // 保护只能签发给当前对局作用域，先经过一轮观测发布 scope。
        f.observe()
        val lease = f.protect()
        f.infer()
        f.observe()
        assertEquals(0, f.game.returnCalls, "保护期内不得自动返厅")
        // 每个 owner+scope+kind 的硬期限固定，到期后无人调用 close 也会自动失效。
        f.now = Duration.ofMinutes(2).toNanos() + 1
        f.observe()
        assertEquals(1, f.game.returnCalls)
        lease.close()
    }

    @Test
    fun `manual or plugin request keeps its delay and failures are never automatically retried`() {
        val f = Fixture()
        f.game.players = listOf(f.player())
        f.session.returnToLobby(27)
        f.now = Duration.ofMinutes(1).toNanos()
        repeat(4) { f.observe() }
        assertEquals(1, f.game.returnCalls)
        assertEquals(27, f.game.lastReturnDelay)

        val rejected = Fixture()
        rejected.game.rejectReturn = true
        rejected.observe()
        rejected.now = Duration.ofSeconds(30).toNanos()
        repeat(4) { rejected.observe() }
        assertEquals(1, rejected.game.returnCalls)
        assertEquals(SessionEndState.FAILED, rejected.session.lifecycleStatus()?.state)
        assertEquals(EnginePhase.IN_MATCH, rejected.game.phase)
    }

    @Test
    fun `stale observations cannot end a new match and new generation resets empty grace`() {
        val f = Fixture()
        f.observe()
        val old = f.game.snapshot()
        f.game.generation = MatchGeneration(2)
        f.now = Duration.ofSeconds(60).toNanos()
        f.observe(snapshot = old)
        f.observe()
        f.now = Duration.ofSeconds(89).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.now = Duration.ofSeconds(90).toNanos()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(MatchGeneration(2), f.session.lifecycleStatus()?.request?.generation)
    }

    @Test
    fun `empty timeout rechecks roster before requesting return`() {
        val f = Fixture()
        f.observe()
        val staleEmpty = f.game.snapshot()
        f.game.players = listOf(f.player())
        f.now = Duration.ofSeconds(30).toNanos()
        f.observe(snapshot = staleEmpty)
        assertEquals(0, f.game.returnCalls)
    }

    @Test
    fun `disabled strategies never return and lobby cannot accumulate empty time`() {
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.DISABLED, emptyGrace = Duration.ZERO))
        f.game.players = listOf(f.player().let { it.copy(matchState = it.matchState!!.copy(victory = true)) })
        f.observe()
        f.game.players = emptyList()
        f.now = Duration.ofDays(1).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)

        val lobby = Fixture()
        lobby.game.phase = EnginePhase.LOBBY
        lobby.observe()
        lobby.now = Duration.ofMinutes(1).toNanos()
        lobby.game.phase = EnginePhase.IN_MATCH
        lobby.observe()
        assertEquals(0, lobby.game.returnCalls)
    }

    @Test
    fun `protected plan fixes countdown and publishes conflicts without repeating a backend call`() {
        val f = Fixture(RoomAutoReturnPolicy(resultPolicy = ResultReturnPolicy.DISABLED, emptyGrace = Duration.ZERO), withPolicies = true)
        val runtime = f.runtime!!
        var delay = Duration.ofSeconds(30)
        var wait = false
        runtime.select(PolicySelection(automaticEnd = PolicyId(PLUGIN_OWNER, "deadline")))
        runtime.forOwner(PLUGIN_OWNER) { true }.registerAutomaticEnd("deadline") {
            if (wait) AutomaticEndDecision.Wait else AutomaticEndDecision.Propose(
                tserver.api.policy.AutomaticEndAction.RETURN_TO_LOBBY, delay, "deadline")
        }
        f.auto.observeScope(f.session)
        val lease = f.protect()
        f.game.players = listOf(f.player())
        f.observe()
        val api = runtime.forOwnerIntents(PLUGIN_OWNER) { true }
        val first = api.find(f.scope, "deadline")!!
        assertEquals(tserver.api.policy.AutomaticEndIntentState.PLANNED, first.state)
        assertEquals(tserver.api.policy.AutomaticEndIntentBlocker.PROTECTION, first.blocker)
        f.now = Duration.ofSeconds(20).toNanos()
        delay = Duration.ofSeconds(60)
        f.observe()
        assertEquals(Duration.ofSeconds(60), api.find(f.scope, "deadline")!!.conflicts.single().requestedDelay)
        wait = true // Wait creates no new intent; it cannot silently erase an accepted plan.
        lease.close()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(10, f.game.lastReturnDelay)
        assertEquals(first.id, api.find(f.scope, "deadline")!!.id)
        repeat(3) { f.observe() }
        assertEquals(1, f.game.returnCalls)
    }

    @Test
    fun `legacy automation is protected but real manual command keeps administrative authority`() {
        val f = Fixture(withPolicies = true)
        f.game.players = listOf(f.player())
        f.auto.observeScope(f.session)
        val lease = f.protect()
        val adapter = tserver.runtime.room.PluginRoomAutomationAdapter(PLUGIN_OWNER, f.session) { true }
        var result: tserver.api.RoomReturnResult? = null
        adapter.subscribe { result = adapter.requestReturnToLobby(it, 20) }
        adapter.observe(f.game.snapshot())
        assertEquals(tserver.api.RoomReturnResult.ACCEPTED, result)
        assertEquals(0, f.game.returnCalls, "accepted plan is not permission to ignore settlement protection")
        val receipt = f.runtime!!.forOwnerIntents(PLUGIN_OWNER) { true }.find(f.scope, "legacy-return-to-lobby")!!
        assertEquals(tserver.api.policy.AutomaticEndIntentSource.LEGACY_AUTOMATION, receipt.source)
        assertEquals(tserver.api.policy.AutomaticEndIntentState.PLANNED, receipt.state)
        assertEquals(OperationResult.Accepted, f.session.requestReturnToLobby(RoomActor.Server, f.game.generation, 9))
        assertEquals(1, f.game.returnCalls)
        assertEquals(9, f.game.lastReturnDelay)
        assertEquals(SessionEndReason.ADMINISTRATIVE, f.session.lifecycleStatus()!!.request.reason)
        lease.close()
        f.observe()
        assertEquals(1, f.game.returnCalls)
    }

    @Test
    fun `owner cancellation terminates a protected plan without submitting`() {
        val f = Fixture(withPolicies = true)
        f.auto.observeScope(f.session)
        val lease = f.protect()
        assertEquals(OperationResult.Accepted, f.session.requestAutomaticReturn(PLUGIN_OWNER, f.scope, 4) { true })
        val api = f.runtime!!.forOwnerIntents(PLUGIN_OWNER) { true }
        assertEquals(tserver.api.policy.AutomaticEndIntentCancelResult.CANCELLED, api.cancel(f.scope, "legacy-return-to-lobby"))
        lease.close()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        assertEquals(tserver.api.policy.AutomaticEndIntentState.CANCELLED, api.find(f.scope, "legacy-return-to-lobby")!!.state)
    }

    private companion object {
        const val PLUGIN_OWNER = "example"
        val ROOM = RoomRef(
            ServerRef(ClusterId("cluster"), ServerId("server")),
            RoomInstanceId("room"),
        )
    }
}
