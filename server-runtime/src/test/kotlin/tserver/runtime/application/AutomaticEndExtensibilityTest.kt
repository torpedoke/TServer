package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.RoomResultSource
import tserver.api.policy.AutomaticEndAction
import tserver.api.policy.AutomaticEndDecision
import tserver.api.policy.AutomaticEndFacts
import tserver.api.policy.AutomaticEndPolicy
import tserver.api.policy.AutomaticEndProtectionKind
import tserver.api.policy.AutomaticEndProtectionRequest
import tserver.api.policy.PolicyId
import tserver.api.policy.PolicySelection
import tserver.api.policy.ProtectionLease
import tserver.game.*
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

/** D1 regression contract: default trigger rules must not gate a selected provider's evaluation. */
class AutomaticEndExtensibilityTest {
    private class Fixture(policy: RoomAutoReturnPolicy = DEFAULT_DISABLED) {
        val game = FakeGame().apply {
            phase = EnginePhase.IN_MATCH
            deferReturn = true
            deferDestroy = true
        }
        var now = 0L
        var destroyCalls = 0
        var messageSample: (MessageRoomSnapshot?) -> MessageRoomSnapshot? = { it }
        val seen = mutableListOf<AutomaticEndFacts>()
        val runtime = RoomPolicyRuntime(
            ROOM, clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), nanoTime = { now },
        )
        private val host = object : HostLifecycle by game {
            override fun destroy(): OperationResult {
                destroyCalls++
                return game.destroy()
            }
        }
        private val room = object : RoomControl by game {
            override fun messageSnapshot(): MessageRoomSnapshot? = messageSample(game.messageSnapshot())
        }
        val session = GameSession(
            game.ports().copy(lifecycle = host, room = room),
            outcomePolicy = MatchOutcomePolicy.OBSERVE_ONLY,
            lifecycleNanoTime = { now },
            policyRuntime = runtime,
        )
        val auto = RoomAutoReturn(policy, { now }, runtime)
        val scope = MessageScope("fake", game.messageInstanceId, game.generation.value, RoomPhase.IN_MATCH)

        fun player(slot: Int = 0, victory: Boolean = false) = PlayerView(
            PlayerId("player-$slot"), game.generation, slot, true, true, slot.toLong(),
            ai = false, spectator = false, team = LobbyTeam.Fixed(slot),
            participantId = MatchParticipantId("participant-$slot"),
            matchState = PlayerMatchState(victory = victory, defeatedByTech = false, wipedOut = false, sampledTick = 4),
        )

        fun officialResult() {
            game.players = listOf(player(0, victory = true), player(1))
        }

        fun select(name: String = "selected", decide: (AutomaticEndFacts) -> AutomaticEndDecision) {
            runtime.forOwner(OWNER) { true }.registerAutomaticEnd(name, AutomaticEndPolicy { facts ->
                seen += facts
                decide(facts)
            })
            runtime.select(PolicySelection(automaticEnd = PolicyId(OWNER, name)))
        }

        fun observe(snapshot: MatchSnapshot = game.snapshot().copy(matchRules = MatchRules(false))) {
            session.pollMatchEvents(snapshot)
            auto.observe(session, snapshot)
        }

        fun protectResult(): ProtectionLease {
            // Publish the execution scope without evaluating or submitting an automatic end.
            auto.observeScope(session)
            return runtime.forOwnerProtection(OWNER) { true }.acquire(
                AutomaticEndProtectionRequest(
                    scope, AutomaticEndProtectionKind.MATCH_DISPOSAL,
                    "settlement", "settlement-1", Duration.ofMinutes(2),
                ),
            )
        }

        fun assertNoEnd() {
            assertEquals(0, game.returnCalls, "no return side effect")
            assertEquals(0, destroyCalls, "no close side effect")
            assertNull(session.lifecycleStatus(), "no lifecycle request")
            assertNull(auto.consumeRoomTransition(), "no queued room transition")
        }
    }

    @Test
    fun `selected provider sees an online human without results and can wait then end on its own business state`() {
        val f = Fixture()
        f.game.players = listOf(f.player())
        var businessReady = false
        f.select { facts ->
            assertEquals(listOf("player-0"), facts.players.map { it.playerId })
            assertTrue(facts.players.single().remoteHuman)
            assertNull(facts.recordedResult)
            assertNull(facts.resultSource)
            if (businessReady) AutomaticEndDecision.Propose(
                AutomaticEndAction.RETURN_TO_LOBBY, Duration.ofSeconds(13), "business-ready",
            ) else AutomaticEndDecision.Wait
        }

        f.observe()
        assertEquals(1, f.seen.size, "DISABLED results and ZERO empty grace are not evaluation gates")
        f.assertNoEnd()
        businessReady = true
        f.observe()

        assertEquals(2, f.seen.size)
        assertEquals(1, f.game.returnCalls)
        assertEquals(13, f.game.lastReturnDelay)
        assertEquals(SessionEndState.PENDING, f.session.lifecycleStatus()?.state)
        assertPolicyReason(f)
        assertNull(f.session.matchResult(), "ending does not create a victory or settlement")
    }

    @Test
    fun `UseDefault waits when both default trigger rules are disabled`() {
        for (scenario in listOf("online-no-result", "official-result", "empty")) {
            val f = Fixture()
            when (scenario) {
                "online-no-result" -> f.game.players = listOf(f.player())
                "official-result" -> f.officialResult()
            }
            f.select { AutomaticEndDecision.UseDefault }
            repeat(2) { f.observe() }

            assertEquals(2, f.seen.size, scenario)
            f.assertNoEnd()
            if (scenario == "official-result") {
                assertNotNull(f.session.matchResult(), "DISABLED disposal must not suppress recording")
                assertNotNull(f.seen.last().recordedResult)
            }
        }
    }

    @Test
    fun `default official result path remains effective with UseDefault or no selection`() {
        for (selected in listOf(false, true)) {
            val f = Fixture(RoomAutoReturnPolicy(delaySeconds = 23, emptyGrace = Duration.ZERO))
            f.officialResult()
            if (selected) f.select { AutomaticEndDecision.UseDefault }
            f.observe()

            assertEquals(1, f.game.returnCalls)
            assertEquals(23, f.game.lastReturnDelay)
            assertEquals(SessionEndReason.OFFICIAL_RESULT, f.session.lifecycleStatus()?.request?.reason)
            assertEquals(SessionEndTarget.RETURN_TO_LOBBY, f.session.lifecycleStatus()?.request?.target)
            assertNotNull(f.session.matchResult())
            if (selected) assertEquals(1, f.seen.size)
        }
    }

    @Test
    fun `default empty room path remains effective with UseDefault or no selection`() {
        for (selected in listOf(false, true)) {
            val f = Fixture(RoomAutoReturnPolicy(
                resultPolicy = ResultReturnPolicy.DISABLED,
                delaySeconds = 23,
                emptyGrace = Duration.ofSeconds(1),
            ))
            if (selected) f.select { AutomaticEndDecision.UseDefault }
            f.observe()
            f.assertNoEnd()
            f.now = Duration.ofSeconds(1).toNanos()
            f.observe()

            assertEquals(1, f.game.returnCalls)
            assertEquals(0, f.game.lastReturnDelay, "zero delay belongs to the default empty rule only")
            assertEquals(SessionEndReason.EMPTY_ROOM, f.session.lifecycleStatus()?.request?.reason)
            assertNull(f.session.matchResult())
            if (selected) assertTrue(f.seen.isNotEmpty())
        }
    }

    @Test
    fun `selected Wait or exception never falls back to a satisfied default result or empty rule`() {
        for (official in listOf(false, true)) {
            for (throws in listOf(false, true)) {
                val f = Fixture(RoomAutoReturnPolicy(emptyGrace = Duration.ofSeconds(1)))
                if (official) f.officialResult() else {
                    f.observe()
                    f.now = Duration.ofSeconds(1).toNanos()
                }
                f.select {
                    if (throws) error("selected provider failed")
                    AutomaticEndDecision.Wait
                }
                repeat(2) { f.observe() }

                assertEquals(2, f.seen.size, "official=$official, throws=$throws")
                f.assertNoEnd()
                assertEquals(official, f.session.matchResult() != null)
            }
        }
    }

    @Test
    fun `MATCH_DISPOSAL protection blocks execution but does not hide players or the recorded official result`() {
        val f = Fixture(RoomAutoReturnPolicy(emptyGrace = Duration.ZERO))
        f.officialResult()
        f.select {
            AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, Duration.ZERO, "settlement-ready")
        }
        val lease = f.protectResult()
        repeat(2) { f.observe() }

        assertEquals(2, f.seen.size, "a protection is an execution barrier, not an evaluation barrier")
        val recorded = requireNotNull(f.session.matchResult())
        for (facts in f.seen) {
            assertEquals(f.scope, facts.scope)
            assertEquals(setOf("player-0", "player-1"), facts.players.map { it.playerId }.toSet())
            assertTrue(facts.players.all { it.remoteHuman && it.ai == false })
            assertEquals(RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT, facts.resultSource)
            assertEquals(RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT, facts.recordedResult?.source)
            assertEquals(recorded.winners.map { it.id.value }, facts.recordedResult?.winners)
        }
        f.assertNoEnd()

        lease.close()
        f.observe()
        assertEquals(3, f.seen.size)
        assertEquals(1, f.game.returnCalls)
        assertEquals(recorded, f.session.matchResult(), "disposal must not rewrite the result")
    }

    @Test
    fun `selected custom nonzero delay is not forced to zero when the room is empty`() {
        val f = Fixture(RoomAutoReturnPolicy(
            resultPolicy = ResultReturnPolicy.DISABLED, emptyGrace = Duration.ofSeconds(1),
        ))
        var ready = false
        f.select {
            if (ready) AutomaticEndDecision.Propose(
                AutomaticEndAction.RETURN_TO_LOBBY, Duration.ofSeconds(17), "custom-empty-delay",
            ) else AutomaticEndDecision.Wait
        }
        f.observe()
        f.assertNoEnd()
        f.now = Duration.ofSeconds(1).toNanos()
        ready = true
        f.observe()

        assertTrue(f.seen.last().players.isEmpty())
        assertEquals(1, f.game.returnCalls)
        assertEquals(17, f.game.lastReturnDelay)
        assertEquals(17, f.session.lifecycleStatus()?.request?.returnDelaySeconds)
    }

    @Test
    fun `pending and uncertain operations remain observable without resubmission or policy takeover`() {
        for (uncertain in listOf(false, true)) {
            for (action in AutomaticEndAction.entries) {
                val f = Fixture(RoomAutoReturnPolicy(emptyGrace = Duration.ZERO))
                f.officialResult()
                assertEquals(OperationResult.Accepted, f.session.returnToLobby(27))
                if (uncertain) {
                    // Existing private-fixture lifecycle clock: no sleeping or new policy clock API.
                    f.now = Duration.ofSeconds(58).toNanos()
                    f.session.pollLifecycle()
                }
                val original = requireNotNull(f.session.lifecycleStatus())
                assertEquals(if (uncertain) SessionEndState.FAILED else SessionEndState.PENDING, original.state)
                assertEquals(uncertain, original.uncertain)
                if (uncertain) assertEquals(SessionEndFailure.TIMED_OUT, original.failure)

                repeat(3) { round ->
                    // Change both selected provider/configuration and business key while the operation owns execution.
                    f.select("challenger-$round") {
                        AutomaticEndDecision.Propose(action, Duration.ZERO, "replacement-$round")
                    }
                    f.observe()
                    assertEquals(original, f.session.lifecycleStatus(), "ordinary policy cannot replace the operation")
                    assertEquals(1, f.game.returnCalls, "ordinary policy cannot resubmit a return")
                    assertEquals(0, f.destroyCalls, "CLOSE/RESTART cannot preempt a pending or uncertain return")
                    assertNull(f.auto.consumeRoomTransition())
                }
                assertEquals(3, f.seen.size, "uncertain=$uncertain, action=$action")
                assertTrue(f.seen.all { it.currentOperation?.key == original.id.toString() })
                assertTrue(f.seen.all { it.recordedResult != null })
                assertEquals(27, f.game.lastReturnDelay)
                assertEquals(EnginePhase.IN_MATCH, f.game.phase)
            }
        }
    }

    @Test
    fun `invalid execution scope cannot authorize a selected proposal`() {
        val invalidSamples: List<(MessageRoomSnapshot?) -> MessageRoomSnapshot?> = listOf(
            { null },
            { it?.copy(sessionId = SessionId("other-session")) },
            { it?.copy(generation = MatchGeneration(2)) },
            { it?.copy(phase = EnginePhase.LOBBY) },
        )
        for (invalid in invalidSamples) {
            val f = Fixture(RoomAutoReturnPolicy(emptyGrace = Duration.ZERO))
            f.officialResult()
            f.select {
                AutomaticEndDecision.Propose(AutomaticEndAction.CLOSE_ROOM, Duration.ZERO, "invalid-scope")
            }
            f.messageSample = invalid
            f.observe()
            f.assertNoEnd()

            f.messageSample = { it }
            f.observe()
            assertEquals(1, f.destroyCalls, "invalid scope must not consume a later valid proposal")
            assertEquals(SessionEndTarget.CLOSE, f.session.lifecycleStatus()?.request?.target)
            assertEquals(PendingRoomTransition.CLOSE, f.auto.consumeRoomTransition())
        }
    }

    @Test
    fun `stale session or generation snapshots cannot execute a selected proposal`() {
        for (wrongSession in listOf(false, true)) {
            val f = Fixture(RoomAutoReturnPolicy(emptyGrace = Duration.ZERO))
            f.officialResult()
            f.session.pollMatchEvents(f.game.snapshot())
            val recorded = requireNotNull(f.session.matchResult())
            f.select {
                AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, Duration.ZERO, "fresh-only")
            }
            val fresh = f.game.snapshot()
            val stale = if (wrongSession) fresh.copy(sessionId = SessionId("old-session"))
                else fresh.copy(generation = MatchGeneration(0))
            f.observe(stale)
            f.assertNoEnd()
            assertEquals(recorded, f.session.matchResult())

            f.observe(fresh)
            assertEquals(1, f.game.returnCalls)
            assertEquals(1, f.seen.size, "stale observations must not reach the selected provider")
            assertEquals(f.scope, f.seen.single().scope)
        }
    }

    @Test
    fun `non match phase never authorizes a selected proposal`() {
        for (phase in listOf(EnginePhase.LOBBY, EnginePhase.ABSENT, EnginePhase.DESTROYED)) {
            val f = Fixture(RoomAutoReturnPolicy(emptyGrace = Duration.ofSeconds(1)))
            f.select {
                AutomaticEndDecision.Propose(AutomaticEndAction.CLOSE_ROOM, Duration.ZERO, "not-in-match")
            }
            f.game.phase = phase
            f.now = Duration.ofMinutes(1).toNanos()
            f.observe()
            f.assertNoEnd()
            assertEquals(phase, f.game.phase)
        }
    }

    @Test
    fun `unselected registered provider cannot replace a missing selected provider or the host default`() {
        for (missingSelected in listOf(false, true)) {
            val f = Fixture(RoomAutoReturnPolicy(emptyGrace = Duration.ZERO))
            f.officialResult()
            var unselectedCalls = 0
            f.runtime.forOwner(OWNER) { true }.registerAutomaticEnd("unselected", AutomaticEndPolicy {
                unselectedCalls++
                AutomaticEndDecision.Propose(AutomaticEndAction.CLOSE_ROOM, Duration.ZERO, "takeover")
            })
            if (missingSelected) {
                f.runtime.select(PolicySelection(automaticEnd = PolicyId(OWNER, "missing")))
            }
            f.observe()

            assertEquals(0, unselectedCalls)
            assertEquals(0, f.destroyCalls)
            assertNull(f.auto.consumeRoomTransition())
            if (missingSelected) f.assertNoEnd() else {
                assertEquals(1, f.game.returnCalls)
                assertEquals(SessionEndReason.OFFICIAL_RESULT, f.session.lifecycleStatus()?.request?.reason)
            }
        }
    }

    @Test
    fun `custom proposals are POLICY rather than fabricated official result or empty room reasons`() {
        for (official in listOf(false, true)) {
            val f = Fixture(RoomAutoReturnPolicy(emptyGrace = Duration.ofSeconds(1)))
            if (official) {
                f.officialResult()
                f.session.pollMatchEvents(f.game.snapshot())
            } else {
                f.observe()
                f.now = Duration.ofSeconds(1).toNanos()
            }
            val recorded = f.session.matchResult()
            f.select {
                AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, Duration.ZERO, "business-disposal")
            }
            f.observe()

            assertEquals(1, f.game.returnCalls)
            assertPolicyReason(f)
            assertEquals(recorded, f.session.matchResult(), "custom disposal cannot create or rewrite result facts")
            assertEquals(official, f.seen.single().recordedResult != null)
        }
    }

    private fun assertPolicyReason(f: Fixture) {
        // Assert by enum name so the pre-D1 code compiles and produces a failing behavioral baseline.
        // The intended new reason is SessionEndReason.POLICY, not TIME_LIMIT or a default trigger's reason.
        assertEquals("POLICY", f.session.lifecycleStatus()?.request?.reason?.name)
    }

    private companion object {
        const val OWNER = "d1-test"
        val DEFAULT_DISABLED = RoomAutoReturnPolicy(
            resultPolicy = ResultReturnPolicy.DISABLED, emptyGrace = Duration.ZERO,
        )
        val ROOM = RoomRef(
            ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"),
        )
    }
}
