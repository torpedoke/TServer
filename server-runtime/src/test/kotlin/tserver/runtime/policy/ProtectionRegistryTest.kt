package tserver.runtime.policy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.AutomaticEndProtectionKind
import tserver.api.policy.AutomaticEndProtectionRequest
import tserver.api.policy.PolicyId
import tserver.room.ClusterId
import tserver.room.RoomInstanceId
import tserver.room.RoomRef
import tserver.room.ServerId
import tserver.room.ServerRef
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** Deterministic protection-ledger/facade tests; no engine, automatic-end or match-fact clock fixtures. */
class ProtectionRegistryTest {
    @Test
    fun `public kinds are frozen and ordinary reclaim fails explicitly without acquiring protection`() {
        assertEquals(setOf("MATCH_DISPOSAL", "EMPTY_ROOM", "ORDINARY_RECLAIM"),
            AutomaticEndProtectionKind.entries.map { it.name }.toSet())
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        val error = assertThrows(IllegalArgumentException::class.java) {
            registry.acquire(owner(), request(scope, kind = AutomaticEndProtectionKind.ORDINARY_RECLAIM))
        }
        assertTrue(error.message.orEmpty().contains("ORDINARY_RECLAIM"))
        assertTrue(error.message.orEmpty().contains("unsupported", ignoreCase = true))
        assertTrue(registry.snapshot().isEmpty())
        val disposal = registry.acquire(owner(), request(scope))
        val empty = registry.acquire(owner(), request(scope, kind = AutomaticEndProtectionKind.EMPTY_ROOM))
        assertEquals(setOf(AutomaticEndProtectionKind.MATCH_DISPOSAL, AutomaticEndProtectionKind.EMPTY_ROOM),
            registry.snapshot().map { it.kind }.toSet())
        disposal.close()
        empty.close()
    }

    @Test
    fun `first acquire fixes hard deadline and changed request ids or close do not refresh it`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        val first = registry.acquire(owner(), request(scope, id = "first"))
        val deadline = time.instant().plus(LIMIT)
        assertEquals(deadline, first.protection.deadline)
        assertEquals(owner(), first.protection.owner)
        assertEquals(scope, first.protection.scope)
        time.at(10)
        val repeated = registry.acquire(owner(), request(scope, id = "second"))
        assertEquals(deadline, repeated.protection.deadline)
        first.close()
        first.close()
        assertEquals(listOf(repeated.protection), registry.snapshot())
        repeated.close()
        time.at(20)
        val reopened = registry.acquire(owner(), request(scope, id = "after-close"))
        assertEquals(deadline, reopened.protection.deadline)
        time.at(59)
        assertEquals(listOf(reopened.protection), registry.snapshot())
        time.at(60)
        assertTrue(registry.snapshot().isEmpty())
        reopened.close()
        assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner(), request(scope, id = "after-hard-deadline"))
        }
    }

    @Test
    fun `short lease expires without resetting the original hard budget`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        val first = registry.acquire(owner(), request(scope, seconds = 10))
        assertEquals(time.instant().plusSeconds(10), first.protection.deadline)
        time.at(9)
        assertEquals(listOf(first.protection), registry.snapshot())
        time.at(10)
        assertTrue(registry.snapshot().isEmpty())
        time.at(20)
        val renewed = registry.acquire(owner(), request(scope, id = "renewed"))
        assertEquals(BASE.plus(LIMIT), renewed.protection.deadline)
        time.at(60)
        assertTrue(registry.snapshot().isEmpty())
        assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner(), request(scope, id = "exhausted"))
        }
        // Expiry retains the actual historical interval, not protection through the observation time.
        assertEquals(nanos(10), registry.unprotectedNanos(scope, 0, nanos(20)))
    }

    @Test
    fun `wall clock jumps and rollback cannot extend monotonic expiry or restore a spent budget`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        val first = registry.acquire(owner(), request(scope))
        val hardDeadline = first.protection.deadline
        time.at(10)
        time.wall = BASE.plus(Duration.ofDays(1))
        assertEquals(listOf(first.protection), registry.snapshot())
        first.close()
        val forward = registry.acquire(owner(), request(scope, id = "wall-forward"))
        assertEquals(hardDeadline, forward.protection.deadline)
        forward.close()
        time.at(20)
        time.wall = BASE.minus(Duration.ofDays(1))
        val rollback = registry.acquire(owner(), request(scope, id = "wall-backward"))
        assertFalse(rollback.protection.deadline.isAfter(hardDeadline))
        time.at(59)
        time.wall = BASE.minus(Duration.ofDays(2))
        assertEquals(listOf(rollback.protection), registry.snapshot())
        time.at(60)
        time.wall = BASE.minus(Duration.ofDays(3))
        assertTrue(registry.snapshot().isEmpty())
        assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner(), request(scope, id = "rollback-after-expiry"))
        }
    }

    @Test
    fun `trusted same match retirement carries obligation until reissue takes over original budget`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val firstScope = scope()
        registry.observeScope(firstScope, "match-a")
        val retired = registry.acquire(owner(), request(firstScope))
        time.at(10)
        val nextScope = scope(generation = 2)
        registry.observeScope(nextScope, "match-a")
        // The old scope value describes the carried obligation, not usable old execution authority.
        assertEquals(listOf(retired.protection), registry.snapshot())
        assertEquals(firstScope, registry.snapshot().single().scope)
        retired.close() // Retirement must not create a protection gap before reissue.
        assertEquals(listOf(retired.protection), registry.snapshot())
        assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner(), request(firstScope, id = "stale-scope"))
        }
        time.at(20)
        assertEquals(listOf(retired.protection), registry.snapshot())
        assertEquals(0L, registry.unprotectedNanos(nextScope, nanos(10), nanos(20)))
        val current = registry.acquire(owner(), request(nextScope, id = "new-generation"))
        assertEquals(retired.protection.deadline, current.protection.deadline)
        assertEquals(nextScope, current.protection.scope)
        assertEquals(listOf(current.protection), registry.snapshot()) // Reissue takes over, not duplicates the held obligation.
        retired.close() // Retired capability cannot close the newly issued handle.
        assertEquals(listOf(current.protection), registry.snapshot())
        // Only current-scope history is guaranteed; retired scope history may be pruned.
        assertEquals(0L, registry.unprotectedNanos(nextScope, nanos(10), nanos(30)))
        time.at(60)
        assertTrue(registry.snapshot().isEmpty())
        assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner(), request(nextScope, id = "same-match-exhausted"))
        }
    }

    @Test
    fun `unknown continuity preserves obligation to lease deadline and blocks reissue to hard deadline`() {
        // Both previously unknown and previously trusted origins may lose continuity evidence.
        for (initialMatchId in listOf<String?>(null, "match-a")) {
            val time = TestTime()
            val registry = newRegistry(time)
            val firstScope = scope()
            registry.observeScope(firstScope, initialMatchId)
            val retired = registry.acquire(owner(), request(firstScope, seconds = 25))
            time.at(10)
            val nextScope = scope(generation = 2)
            registry.observeScope(nextScope, null)
            retired.close() // Old handle is retired; it cannot cancel the carried obligation.
            assertEquals(listOf(retired.protection), registry.snapshot())
            assertEquals(0L, registry.unprotectedNanos(nextScope, nanos(10), nanos(25)))
            assertThrows(IllegalStateException::class.java) {
                registry.acquire(owner(), request(nextScope, id = "unknown-reissue"))
            }
            time.at(25)
            assertTrue(registry.snapshot().isEmpty())
            assertEquals(nanos(5), registry.unprotectedNanos(nextScope, nanos(10), nanos(30)))
            time.at(59)
            assertThrows(IllegalStateException::class.java) {
                registry.acquire(owner(), request(nextScope, id = "lease-expired-budget-not-expired"))
            }
            time.at(60)
            val afterBudget = registry.acquire(owner(), request(nextScope, id = "after-original-budget"))
            assertEquals(BASE.plusSeconds(120), afterBudget.protection.deadline)
            assertEquals(nextScope, afterBudget.protection.scope)
        }
    }

    @Test
    fun `repeated unknown generations do not prolong carried obligations`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val firstScope = scope()
        registry.observeScope(firstScope, null)
        val old = registry.acquire(owner(), request(firstScope))
        for (generation in 2L..4L) {
            time.at((generation - 1) * 10)
            registry.observeScope(scope(generation), null)
            old.close()
            assertEquals(listOf(old.protection), registry.snapshot())
            assertThrows(IllegalStateException::class.java) {
                registry.acquire(owner(), request(scope(generation), id = "unknown-$generation"))
            }
        }
        time.at(60)
        assertTrue(registry.snapshot().isEmpty())
        val currentScope = scope(4)
        assertEquals(nanos(10), registry.unprotectedNanos(currentScope, nanos(30), nanos(70)))
        assertEquals(BASE.plusSeconds(120),
            registry.acquire(owner(), request(currentScope, id = "budget-expired")).protection.deadline)
    }

    @Test
    fun `improving unknown origin in the same scope does not renew budget or retire active lease`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, null)
        val first = registry.acquire(owner(), request(scope))
        time.at(10)
        registry.observeScope(scope, "match-a")
        registry.observeScope(scope, null) // Missing later evidence is not proof of a new match.
        assertEquals(listOf(first.protection), registry.snapshot())
        first.close()
        val improved = registry.acquire(owner(), request(scope, id = "improved-evidence"))
        assertEquals(first.protection.deadline, improved.protection.deadline)
        time.at(60)
        assertTrue(registry.snapshot().isEmpty())
    }

    @Test
    fun `confirmed lobby then new match resets budget and old handles cannot affect new leases`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val firstScope = scope()
        registry.observeScope(firstScope, "match-a")
        val old = registry.acquire(owner(), request(firstScope))
        time.at(60)
        assertTrue(registry.snapshot().isEmpty())
        assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner(), request(firstScope, id = "spent"))
        }
        val lobbyScope = scope(generation = 2, phase = RoomPhase.LOBBY)
        registry.observeScope(lobbyScope, null)
        assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner(), request(lobbyScope, id = "lobby-is-not-match"))
        }
        time.at(70)
        val newScope = scope(generation = 3)
        registry.observeScope(newScope, "match-b")
        val fresh = registry.acquire(owner(), request(newScope, id = "confirmed-new-match"))
        assertEquals(BASE.plusSeconds(130), fresh.protection.deadline)
        old.close()
        assertEquals(listOf(fresh.protection), registry.snapshot())
    }

    @Test
    fun `scope must be observed and exact room identity must match the request`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        assertThrows(IllegalArgumentException::class.java) { registry.acquire(owner(), request(scope)) }
        registry.observeScope(scope, "match-a")
        for (stale in listOf(scope.copy(sessionId = "other-session"), scope.copy(instanceId = "other-room"),
            scope.copy(generation = 2), scope.copy(phase = RoomPhase.LOBBY))) {
            assertThrows(IllegalStateException::class.java) { registry.acquire(owner(), request(stale)) }
        }
        assertTrue(registry.snapshot().isEmpty())
    }

    @Test
    fun `empty interval accumulates before and after a protection entirely between observations`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        assertEquals(nanos(20), registry.unprotectedNanos(scope, 0, nanos(20)))
        time.at(20)
        val lease = registry.acquire(owner(), request(scope))
        time.at(30)
        lease.close()
        time.at(40)
        registry.observeScope(scope, "match-a")
        assertTrue(registry.snapshot().isEmpty())
        assertEquals(nanos(30), registry.unprotectedNanos(scope, 0, nanos(40)))
        assertEquals(nanos(20), registry.unprotectedNanos(scope, 0, nanos(20)))
        assertEquals(0L, registry.unprotectedNanos(scope, nanos(20), nanos(30)))
        assertEquals(nanos(10), registry.unprotectedNanos(scope, nanos(30), nanos(40)))
        assertEquals(nanos(40), registry.unprotectedNanos(scope.copy(generation = 2), 0, nanos(40)))
        assertEquals(0L, registry.unprotectedNanos(scope, nanos(40), nanos(40)))
        assertEquals(0L, registry.unprotectedNanos(scope, nanos(40), nanos(30)))
    }

    @Test
    fun `overlapping protections subtract their union once including different owners and kinds`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        time.at(10)
        val first = registry.acquire(owner("first"), request(scope))
        time.at(20)
        val second = registry.acquire(owner("second"), request(scope, kind = AutomaticEndProtectionKind.EMPTY_ROOM))
        time.at(30)
        first.close()
        time.at(40)
        second.close()
        assertTrue(registry.snapshot().isEmpty())
        assertEquals(nanos(20), registry.unprotectedNanos(scope, 0, nanos(50)))
        assertEquals(0L, registry.unprotectedNanos(scope, nanos(20), nanos(30)))
        assertEquals(nanos(10), registry.unprotectedNanos(scope, nanos(35), nanos(50)))
    }

    @Test
    fun `acknowledging history clips active intervals and later close and acquisitions remain accurate`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        time.at(10)
        val first = registry.acquire(owner("first"), request(scope))
        time.at(20)
        val second = registry.acquire(owner("second"), request(scope))
        time.at(25)
        val consumed = registry.unprotectedNanos(scope, 0, nanos(25))
        assertEquals(nanos(10), consumed)
        registry.acknowledge(nanos(25))
        registry.acknowledge(nanos(25))
        assertEquals(2, registry.snapshot().size) // Acknowledgment trims history, never protection ownership.
        time.at(30)
        first.close()
        time.at(40)
        second.close()
        time.at(50)
        val next = registry.unprotectedNanos(scope, nanos(25), nanos(50))
        assertEquals(nanos(10), next)
        assertEquals(nanos(20), consumed + next)
        registry.acknowledge(nanos(50))
        time.at(55)
        val third = registry.acquire(owner("third"), request(scope))
        time.at(60)
        third.close()
        time.at(70)
        assertEquals(nanos(15), registry.unprotectedNanos(scope, nanos(50), nanos(70)))
        registry.acknowledge(nanos(70))
        assertEquals(nanos(10), registry.unprotectedNanos(scope, nanos(70), nanos(80)))
    }

    @Test
    fun `owner and room active handle bounds reject clearly and closing frees only handle capacity`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        val ownerLeases = (0 until MAX_OWNER).map {
            registry.acquire(owner(), request(scope, id = "owner-$it"))
        }
        val ownerLimit = assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner(), request(scope, id = "owner-overflow"))
        }
        assertTrue(ownerLimit.message.orEmpty().contains("limit", ignoreCase = true))
        ownerLeases.first().close()
        val replacement = registry.acquire(owner(), request(scope, id = "replacement"))
        assertEquals(ownerLeases.first().protection.deadline, replacement.protection.deadline)
        ownerLeases.forEach { it.close() }
        replacement.close()
        val roomRegistry = newRegistry(time)
        roomRegistry.observeScope(scope, "match-a")
        val roomLeases = (0 until MAX_ROOM).map {
            roomRegistry.acquire(owner("plugin$it"), request(scope, id = "room-$it"))
        }
        assertEquals(MAX_ROOM, roomRegistry.snapshot().size)
        val roomLimit = assertThrows(IllegalStateException::class.java) {
            roomRegistry.acquire(owner("overflow"), request(scope, id = "room-overflow"))
        }
        assertTrue(roomLimit.message.orEmpty().contains("limit", ignoreCase = true))
        roomLeases.first().close()
        val roomReplacement = roomRegistry.acquire(owner("plugin0"), request(scope, id = "room-replacement"))
        assertEquals(MAX_ROOM, roomRegistry.snapshot().size)
        roomLeases.forEach { it.close() }
        roomReplacement.close()
    }

    @Test
    fun `unknown retired obligations count toward room capacity until original expiry`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val originalScope = scope()
        registry.observeScope(originalScope, null)
        val retired = (0 until MAX_ROOM).map {
            registry.acquire(owner("plugin$it"), request(originalScope, id = "held-$it"))
        }
        time.at(10)
        val nextScope = scope(generation = 2)
        registry.observeScope(nextScope, null)
        retired.forEach { it.close() }
        assertEquals(MAX_ROOM, registry.snapshot().size)
        val error = assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner("new-owner"), request(nextScope, id = "held-capacity-overflow"))
        }
        assertTrue(error.message.orEmpty().contains("limit", ignoreCase = true))
        time.at(60)
        assertTrue(registry.snapshot().isEmpty())
        val fresh = registry.acquire(owner("new-owner"), request(nextScope, id = "expired-held-capacity"))
        assertEquals(listOf(fresh.protection), registry.snapshot())
    }

    @Test
    fun `closed handles do not bypass room ledger limit`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        repeat(MAX_ROOM) {
            registry.acquire(owner("plugin$it"), request(scope, id = "ledger-$it")).close()
        }
        assertTrue(registry.snapshot().isEmpty())
        val error = assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner("overflow"), request(scope, id = "ledger-overflow"))
        }
        assertTrue(error.message.orEmpty().contains("limit", ignoreCase = true))
        val existing = registry.acquire(owner("plugin0"), request(scope, id = "existing-ledger"))
        assertEquals(BASE.plus(LIMIT), existing.protection.deadline)
    }

    @Test
    fun `unconsumed history is bounded and acknowledgment frees history without restoring budget`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        repeat(MAX_HISTORY) {
            registry.acquire(owner(), request(scope, id = "history-$it")).close()
        }
        assertTrue(registry.snapshot().isEmpty())
        val error = assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner(), request(scope, id = "history-overflow"))
        }
        assertTrue(error.message.orEmpty().contains("limit", ignoreCase = true))
        registry.acknowledge(0)
        time.at(10)
        val afterAck = registry.acquire(owner(), request(scope, id = "history-consumed"))
        assertEquals(BASE.plus(LIMIT), afterAck.protection.deadline)
        time.at(60)
        afterAck.close()
        registry.acknowledge(nanos(60))
        assertThrows(IllegalStateException::class.java) {
            registry.acquire(owner(), request(scope, id = "budget-still-spent"))
        }
    }

    @Test
    fun `clear removes protection history context and budget without allowing old handle to affect new lease`() {
        val time = TestTime()
        val registry = newRegistry(time)
        val scope = scope()
        registry.observeScope(scope, "match-a")
        val old = registry.acquire(owner(), request(scope))
        time.at(10)
        registry.clear()
        assertTrue(registry.snapshot().isEmpty())
        assertEquals(nanos(10), registry.unprotectedNanos(scope, 0, nanos(10)))
        assertThrows(IllegalArgumentException::class.java) { registry.acquire(owner(), request(scope)) }
        registry.observeScope(scope, "match-a")
        val fresh = registry.acquire(owner(), request(scope, id = "after-clear"))
        assertEquals(BASE.plusSeconds(70), fresh.protection.deadline)
        old.close()
        assertEquals(listOf(fresh.protection), registry.snapshot())
    }

    @Test
    fun `production owner facade revocation preserves issued protection and first hard deadline`() {
        val time = TestTime()
        val runtime = newRuntime(time)
        val scope = scope()
        var active = true
        try {
            runtime.observeScope(scope, "match-a")
            val provider = PolicyId("settlement", "controller")
            runtime.select(tserver.api.policy.PolicySelection(controller = provider))
            runtime.forOwner("settlement") { active }.registerController("controller",
                tserver.api.policy.ControllerPolicy { tserver.api.policy.ControllerDecision.UseDefault })
            assertTrue(runtime.validateSelection().isEmpty())
            val facade = runtime.forOwnerProtection("settlement") { active }
            val first = facade.acquire(request(scope))
            assertEquals(PolicyId("settlement", "automatic-end"), first.protection.owner)
            time.at(10)
            active = false
            runtime.revokeOwner("settlement")
            assertEquals(listOf(provider), runtime.validateSelection()) // Policy registration really was revoked.
            assertEquals(listOf(first.protection), runtime.protectionSnapshot())
            assertThrows(IllegalStateException::class.java) {
                facade.acquire(request(scope, id = "inactive-owner"))
            }
            assertEquals(0L, runtime.unprotectedEmptyNanos(scope, 0, nanos(20)))
            time.at(20)
            active = true
            val restored = runtime.forOwnerProtection("settlement") { active }
            val second = restored.acquire(request(scope, id = "restored-owner"))
            assertEquals(first.protection.deadline, second.protection.deadline)
            first.close()
            assertEquals(listOf(second.protection), runtime.protectionSnapshot())
            time.at(60)
            assertTrue(runtime.protectionSnapshot().isEmpty())
            assertThrows(IllegalStateException::class.java) {
                restored.acquire(request(scope, id = "revocation-cannot-renew"))
            }
        } finally { runtime.close() }
    }

    @Test
    fun `production facade records complete between-observation protection and supports history acknowledgment`() {
        val time = TestTime()
        val runtime = newRuntime(time)
        val scope = scope()
        try {
            runtime.observeScope(scope, "match-a")
            val facade = runtime.forOwnerProtection("settlement") { true }
            time.at(20)
            val lease = facade.acquire(request(scope))
            time.at(30)
            lease.close()
            time.at(40)
            runtime.observeScope(scope, "match-a")
            assertTrue(runtime.protectionSnapshot().isEmpty())
            assertEquals(nanos(30), runtime.unprotectedEmptyNanos(scope, 0, nanos(40)))
            runtime.acknowledgeProtectionHistory(nanos(40))
            time.at(45)
            val second = facade.acquire(request(scope, id = "second-interval"))
            time.at(50)
            second.close()
            time.at(60)
            assertEquals(nanos(15), runtime.unprotectedEmptyNanos(scope, nanos(40), nanos(60)))
            val error = assertThrows(IllegalArgumentException::class.java) {
                facade.acquire(request(scope, kind = AutomaticEndProtectionKind.ORDINARY_RECLAIM))
            }
            assertTrue(error.message.orEmpty().contains("unsupported", ignoreCase = true))
        } finally { runtime.close() }
        assertTrue(runtime.protectionSnapshot().isEmpty())
        assertEquals(nanos(60), runtime.unprotectedEmptyNanos(scope, 0, nanos(60)))
    }

    private fun newRegistry(time: TestTime) = ProtectionRegistry(time, { time.nanos }, LIMIT)

    private fun newRuntime(time: TestTime) = RoomPolicyRuntime(
        RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room")),
        clock = time,
        protectionLimit = LIMIT,
        nanoTime = { time.nanos },
    )

    private fun scope(generation: Long = 1, phase: RoomPhase = RoomPhase.IN_MATCH) =
        MessageScope("session", "room", generation, phase)

    private fun owner(name: String = "settlement") = PolicyId(name, "automatic-end")

    private fun request(
        scope: MessageScope,
        id: String = "request",
        seconds: Long = 120,
        kind: AutomaticEndProtectionKind = AutomaticEndProtectionKind.MATCH_DISPOSAL,
    ) = AutomaticEndProtectionRequest(scope, kind, "settlement-pending", id, Duration.ofSeconds(seconds))

    private class TestTime : Clock() {
        var nanos: Long = 0
        var wall: Instant = BASE
        fun at(seconds: Long) { nanos = Duration.ofSeconds(seconds).toNanos(); wall = BASE.plusSeconds(seconds) }
        override fun instant(): Instant = wall
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(wall, zone)
    }

    private companion object {
        val BASE: Instant = Instant.parse("2026-11-02T00:00:00Z")
        val LIMIT: Duration = Duration.ofSeconds(60)
        const val MAX_OWNER = 32
        const val MAX_ROOM = 256
        const val MAX_HISTORY = 1024
        fun nanos(seconds: Long): Long = Duration.ofSeconds(seconds).toNanos()
    }
}
