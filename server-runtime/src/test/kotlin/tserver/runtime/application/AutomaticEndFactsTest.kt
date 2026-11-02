package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.Registration
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.game.*
import tserver.room.*
import tserver.runtime.*
import tserver.runtime.policy.RoomPolicyRuntime
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class AutomaticEndFactsTest {
    private class Fixture(policy: RoomAutoReturnPolicy = RoomAutoReturnPolicy(ResultReturnPolicy.DISABLED, emptyGrace = Duration.ZERO)) {
        var nanos = 0L
        var wall = Instant.parse("2026-11-02T00:00:00Z")
        var origin: MatchTimeOrigin? = null
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH; deferReturn = true }
        val clock = object : Clock() {
            override fun instant() = wall
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
        }
        val runtime = RoomPolicyRuntime(ROOM, clock = clock, nanoTime = { nanos })
        private val host = object : HostLifecycle by game {
            override fun report() = game.report().copy(matchTimeOrigin = origin)
        }
        val session = GameSession(game.ports().copy(lifecycle = host), policyRuntime = runtime, lifecycleNanoTime = { nanos })
        val auto = RoomAutoReturn(policy, { nanos }, runtime)
        val seen = mutableListOf<AutomaticEndFacts>()
        fun scope() = MessageScope("fake", game.messageInstanceId, game.generation.value, RoomPhase.IN_MATCH)
        fun player() = PlayerView(PlayerId("p"), game.generation, 0, true, true, 1, ai = false, spectator = false)
        fun select(block: (AutomaticEndFacts) -> AutomaticEndDecision): Registration {
            val registration = runtime.forOwner("timer") { true }.registerAutomaticEnd("end") { facts -> seen += facts; block(facts) }
            runtime.select(PolicySelection(automaticEnd = PolicyId("timer", "end")))
            return registration
        }
        fun observe() { val snapshot = game.snapshot(); session.pollMatchEvents(snapshot); auto.observe(session, snapshot) }
        fun protect(kind: AutomaticEndProtectionKind, seconds: Long = 10) = runtime.forOwnerProtection("settlement") { true }.acquire(
            AutomaticEndProtectionRequest(scope(), kind, "settlement", "hold", Duration.ofSeconds(seconds)))
        fun seconds(value: Long) { nanos = Duration.ofSeconds(value).toNanos() }
    }

    @Test fun `unknown start stays unknown rather than using plugin enable or first observation`() {
        val f = Fixture()
        f.game.players = listOf(f.player())
        f.select { AutomaticEndDecision.Wait }
        f.observe(); f.seconds(600); f.observe()
        assertTrue(f.seen.all { it.matchId == null && it.matchStartedAt == null && it.matchElapsed == null })
        assertEquals(0, f.game.returnCalls)
    }

    @Test fun `authoritative elapsed time triggers custom end despite wall clock rollback and default disabled`() {
        val f = Fixture()
        f.game.players = listOf(f.player())
        val started = f.wall
        f.origin = MatchTimeOrigin("real-match", started, f.nanos)
        f.select { facts ->
            if (facts.matchElapsed?.let { it >= Duration.ofSeconds(30) } == true)
                AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, Duration.ofSeconds(4), "deadline")
            else AutomaticEndDecision.Wait
        }
        f.observe()
        f.seconds(29); f.wall = started.minusSeconds(86_400); f.observe()
        assertEquals(0, f.game.returnCalls)
        f.seconds(30); f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(4, f.game.lastReturnDelay)
        assertEquals(started, f.seen.last().matchStartedAt)
        assertEquals(Duration.ofSeconds(30), f.seen.last().matchElapsed)
        assertEquals(SessionEndReason.POLICY, f.session.lifecycleStatus()?.request?.reason)
        assertNull(f.session.matchResult())
    }

    @Test fun `logical match clock survives technical generation and epoch without retaining old execution scope`() {
        val f = Fixture()
        f.origin = MatchTimeOrigin("match", f.wall, 0)
        f.game.players = listOf(f.player())
        f.select { AutomaticEndDecision.Wait }
        f.seconds(5); f.observe()
        val firstScope = f.seen.last().scope
        f.game.epoch = SimulationEpoch(4)
        f.game.generation = MatchGeneration(2)
        f.game.players = listOf(f.player())
        f.seconds(30); f.observe()
        assertNotEquals(firstScope, f.seen.last().scope)
        assertEquals("match", f.seen.last().matchId)
        assertEquals(Duration.ofSeconds(30), f.seen.last().matchElapsed)
        f.origin = null
        f.game.generation = MatchGeneration(3)
        f.seconds(40); f.observe()
        assertNull(f.seen.last().matchElapsed, "unknown continuity must not create a new start")
    }

    @Test fun `operation acceptance time and state are facts rather than the current wall time`() {
        val f = Fixture()
        f.game.players = listOf(f.player())
        val acceptedAt = f.wall
        f.session.returnToLobby(10)
        val id = requireNotNull(f.session.lifecycleStatus()).id
        f.select { AutomaticEndDecision.Wait }
        f.wall = f.wall.minusSeconds(500)
        f.seconds(5); f.observe()
        val pending = requireNotNull(f.seen.last().currentOperation)
        assertEquals(id.toString(), pending.key)
        assertEquals(acceptedAt, pending.submittedAt)
        assertEquals(AutomaticEndOperationState.PENDING, pending.state)
        assertEquals(Duration.ofSeconds(5), pending.remainingDelay)
        f.seconds(41); f.session.pollLifecycle(); f.observe()
        assertEquals(AutomaticEndOperationState.UNKNOWN, f.seen.last().currentOperation?.state)
        assertEquals(acceptedAt, f.seen.last().currentOperation?.submittedAt)
    }

    @Test fun `fact revisions change independently of configuration revisions`() {
        val f = Fixture()
        f.select { AutomaticEndDecision.Wait }
        f.observe(); f.seconds(1); f.observe()
        val (a, b) = f.seen
        assertTrue(b.revision > a.revision)
        assertEquals(a.configurationRevision, b.configurationRevision)
        f.runtime.select(f.runtime.selection())
        f.observe()
        assertTrue(f.seen.last().configurationRevision > b.configurationRevision)
    }

    @Test fun `protection pauses accumulated empty time and does not reset the existing twenty seconds`() {
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.DISABLED, emptyGrace = Duration.ofSeconds(30)))
        f.select { AutomaticEndDecision.UseDefault }
        f.observe(); f.seconds(20); f.observe()
        f.protect(AutomaticEndProtectionKind.MATCH_DISPOSAL)
        f.seconds(30); f.observe()
        assertEquals(Duration.ofSeconds(20), f.seen.last().emptyDuration)
        assertEquals(Duration.ofSeconds(30), f.seen.last().continuousEmptyDuration)
        assertEquals(0, f.game.returnCalls)
        f.seconds(39); f.observe(); assertEquals(0, f.game.returnCalls)
        f.seconds(40); f.observe(); assertEquals(1, f.game.returnCalls)
    }

    @Test fun `a protection acquired and closed between observations still pauses exact empty interval`() {
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.DISABLED, emptyGrace = Duration.ofSeconds(30)))
        f.select { AutomaticEndDecision.UseDefault }
        f.observe()
        f.seconds(20); val lease = f.protect(AutomaticEndProtectionKind.EMPTY_ROOM, 30)
        f.seconds(30); lease.close()
        f.seconds(39); f.observe()
        assertEquals(Duration.ofSeconds(29), f.seen.last().emptyDuration)
        assertEquals(0, f.game.returnCalls)
        f.seconds(40); f.observe(); assertEquals(1, f.game.returnCalls)
    }

    @Test fun `empty protection is narrow but match protection covers custom close and time limit`() {
        for (kind in listOf(AutomaticEndProtectionKind.EMPTY_ROOM, AutomaticEndProtectionKind.MATCH_DISPOSAL)) {
            val f = Fixture()
            f.game.players = listOf(f.player())
            f.auto.observeScope(f.session)
            f.protect(kind)
            f.select { AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, operationKey = "custom") }
            f.observe()
            assertEquals(if (kind == AutomaticEndProtectionKind.EMPTY_ROOM) 1 else 0, f.game.returnCalls)
            assertEquals(kind, f.seen.single().protections.single().kind)
        }
    }

    @Test fun `failed sampling restarts empty evidence rather than charging the unknown interval`() {
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.DISABLED, emptyGrace = Duration.ofSeconds(30)))
        f.select { AutomaticEndDecision.UseDefault }
        f.observe(); f.seconds(20); f.observe()
        f.auto.observationUnavailable()
        f.seconds(100); f.observe()
        assertEquals(Duration.ZERO, f.seen.last().emptyDuration)
        f.seconds(129); f.observe(); assertEquals(0, f.game.returnCalls)
        f.seconds(130); f.observe(); assertEquals(1, f.game.returnCalls)
    }

    @Test fun `self revocation during decision cannot execute an obsolete result`() {
        val f = Fixture()
        lateinit var registration: Registration
        registration = f.select {
            registration.close()
            AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, operationKey = "revoked")
        }
        f.observe()
        assertEquals(0, f.game.returnCalls)
        assertNull(f.session.lifecycleStatus())
    }

    @Test fun `subsecond delay is rounded up not shortened by the backend second resolution`() {
        val f = Fixture()
        f.select { AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, Duration.ofMillis(1200), "fraction") }
        f.observe()
        assertEquals(2, f.game.lastReturnDelay)
    }

    @Test fun `same logical match keeps the protection barrier across technical scope retirement`() {
        val f = Fixture()
        f.origin = MatchTimeOrigin("match", f.wall, 0)
        f.game.players = listOf(f.player())
        f.auto.observeScope(f.session)
        val old = f.protect(AutomaticEndProtectionKind.MATCH_DISPOSAL, 30)
        f.select { AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, operationKey = "end") }
        f.observe()
        f.game.generation = MatchGeneration(2)
        f.game.players = listOf(f.player())
        f.seconds(10); f.observe()
        assertEquals(0, f.game.returnCalls, "scope retirement must not open a disposal window")
        old.close()
        f.seconds(20); f.observe()
        assertEquals(0, f.game.returnCalls, "retired handle cannot release the carried obligation")
        f.seconds(30); f.observe()
        assertEquals(1, f.game.returnCalls)
    }

    @Test fun `replacing the same provider registration during callback invalidates the old decision`() {
        val f = Fixture()
        lateinit var registration: Registration
        registration = f.select {
            registration.close()
            f.runtime.forOwner("timer") { true }.registerAutomaticEnd("end") { AutomaticEndDecision.Wait }
            AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, operationKey = "obsolete")
        }
        f.observe()
        assertEquals(0, f.game.returnCalls)
    }

    private companion object {
        val ROOM = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
    }
}
