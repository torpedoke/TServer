package tserver.runtime.room

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import tserver.game.OperationFailureCode
import tserver.game.OperationResult

class SyncAdmissionLedgerTest {
    private val token = "a".repeat(64)
    private class Fixture(capacity: Int = 1) {
        var now = 0L
        val ledger = RoomAdmissionLedger(roomRef("target"), testCompatibility, testEndpoint, capacity,
            accepting = true, mode = AdmissionMode.OPEN, nanoTime = { now }).apply { publishSyncScope("scope") }
    }
    @Test fun `sync normal handoff and AI compete atomically for the last real slot`() {
        val pool = Executors.newFixedThreadPool(4)
        try { repeat(50) {
            val f = Fixture()
            val start = CountDownLatch(1)
            val jobs = listOf<() -> Any>(
                { f.ledger.reserveSync("scope", token) },
                { f.ledger.claimDirect(connection("target", "ordinary")) },
                { f.ledger.reserve(reservation("handoff")).result() },
                { f.ledger.addExistingSlot { true } },
            ).map { action -> pool.submit<Any> { start.await(); action() } }
            start.countDown()
            assertEquals(1, jobs.map { it.get() }.count { it is RoomResult.Value<*> || it == true })
            assertEquals(0, f.ledger.capacitySnapshot().available)
        } } finally { pool.shutdownNow() }
    }
    @Test fun `reservation survives denied start and blocks legacy players until its token is admitted`() {
        val f = Fixture()
        val gate = LedgerRegistrationAdmission(f.ledger)
        assertTrue(f.ledger.reserveSync("scope", token) is RoomResult.Value)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.beginStart())
        assertNotNull(gate.beforeRegister(ConnectionId("legacy"), null))
        assertNull(gate.beforeRegister(ConnectionId("owner"), "txjsmd2_$token"))
        assertNull(gate.beforeRegister(ConnectionId("owner"), "txjsmd2_$token"))
        assertNotNull(gate.beforeRegister(ConnectionId("thief"), "txjsmd2_$token"))
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.beginStart())
        assertTrue(gate.registered(ConnectionId("owner")))
        assertEquals(0, f.ledger.syncPendingCount())
        assertEquals(ReservationState.ADMITTED, f.ledger.renewSync("scope", token).value().state)
        assertEquals(RoomResult.Value(Unit), f.ledger.beginStart())
        f.ledger.publishSyncScope("next-game")
        assertEquals(ReservationState.ADMITTED, f.ledger.renewSync("scope", token).value().state)
        f.ledger.releaseSync("scope", token)
        assertEquals(0, f.ledger.capacitySnapshot().available)
        gate.closed(ConnectionId("owner"))
        assertEquals(1, f.ledger.capacitySnapshot().available)
    }
    @Test fun `reserve retry cannot renew but explicit renew extends ttl with a maximum life`() {
        val f = Fixture()
        assertEquals(90_000, f.ledger.reserveSync("scope", token).value().remainingMillis)
        f.now = Duration.ofSeconds(60).toNanos()
        assertEquals(30_000, f.ledger.reserveSync("scope", token).value().remainingMillis)
        assertEquals(90_000, f.ledger.renewSync("scope", token).value().remainingMillis)
        f.now = Duration.ofSeconds(150).toNanos()
        assertEquals(RoomResult.Rejected(RoomFailure.EXPIRED), f.ledger.renewSync("scope", token))
        assertEquals(1, f.ledger.capacitySnapshot().available)
        val long = Fixture()
        long.ledger.reserveSync("scope", token)
        repeat(119) { long.now += Duration.ofSeconds(30).toNanos(); assertTrue(long.ledger.renewSync("scope", token) is RoomResult.Value) }
        long.now = Duration.ofHours(1).toNanos()
        assertEquals(RoomResult.Rejected(RoomFailure.EXPIRED), long.ledger.renewSync("scope", token))
    }
    @Test fun `cancelled or expired claimed handshake holds capacity until actual close and cannot be admitted`() {
        for (expired in listOf(false, true)) {
            val f = Fixture()
            val player = connection("target", "owner")
            f.ledger.reserveSync("scope", token)
            f.ledger.claimSync(token, player)
            if (expired) f.now = Duration.ofSeconds(90).toNanos() else f.ledger.releaseSync("scope", token)
            assertEquals(0, f.ledger.capacitySnapshot().available)
            assertTrue(f.ledger.admit(player) is RoomResult.Rejected)
            f.ledger.left(player)
            assertEquals(1, f.ledger.capacitySnapshot().available)
        }
    }
    @Test fun `scope change and cancellation release an unclaimed reservation idempotently`() {
        val f = Fixture()
        f.ledger.reserveSync("scope", token)
        assertEquals(RoomResult.Value(Unit), f.ledger.releaseSync("scope", token))
        assertEquals(RoomResult.Value(Unit), f.ledger.releaseSync("scope", token))
        assertEquals(1, f.ledger.capacitySnapshot().available)
        f.ledger.reserveSync("scope", "b".repeat(64))
        f.ledger.publishSyncScope("new")
        assertEquals(1, f.ledger.capacitySnapshot().available)
        assertTrue(f.ledger.claimSync("b".repeat(64), connection("target", "late")) is RoomResult.Rejected)
    }
    @Test fun `AI increments occupancy before publication and stale samples cannot overwrite the change`() {
        val f = Fixture()
        val revision = f.ledger.existingOccupancyRevision()
        assertTrue(f.ledger.addExistingSlot { true })
        f.ledger.publish(true, 0, expectedExistingRevision = revision)
        assertEquals(0, f.ledger.capacitySnapshot().available)
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), f.ledger.reserveSync("scope", token))
    }
    @Test fun `configured capacity is bounded by actual physical slots and cannot be enlarged later`() {
        val f = Fixture(capacity = 4)
        f.ledger.limitToPhysical(1)
        f.ledger.limitToPhysical(10)
        assertEquals(1, f.ledger.capacitySnapshot().limit)
        assertTrue(f.ledger.reserveSync("scope", token) is RoomResult.Value)
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), f.ledger.reserveSync("scope", "b".repeat(64)))
    }

    @Test fun `sync blocks the shared start guard without closing admission or cancelling handoff`() {
        val f = Fixture(capacity = 3)
        f.ledger.reserveSync("scope", token).value()
        val handoff = f.ledger.reserve(reservation("waiting")).result().value()
        var called = false
        val result = StartAdmissionGuard(f.ledger).start { called = true; OperationResult.Accepted }
        assertFalse(called)
        assertEquals(OperationFailureCode.MOD_SYNC_PENDING, (result as OperationResult.Rejected).detail?.code)
        assertFalse(f.ledger.startInProgress())
        assertEquals(ReservationState.RESERVED, f.ledger.renewSync("scope", token).value().state)
        assertTrue(f.ledger.claim(handoff.token, connection("target", "handoff")) is RoomResult.Value)
        assertEquals(RoomResult.Value(Unit), f.ledger.claimDirect(connection("target", "direct")))
    }

    @Test fun `revoked sync claim holds exactly one seat and cannot change token until real close`() {
        val f = Fixture()
        val owner = connection("target", "owner")
        f.ledger.reserveSync("scope", token).value()
        f.ledger.claimSync(token, owner).value()
        f.ledger.revokeRegistration(owner)
        f.ledger.revokeRegistration(owner)
        assertEquals(RoomCapacity(1, 0, 1), f.ledger.capacitySnapshot())
        assertEquals(1, f.ledger.syncPendingCount())
        assertTrue(f.ledger.admit(owner) is RoomResult.Rejected)
        assertTrue(f.ledger.claimDirect(owner) is RoomResult.Rejected)
        assertTrue(f.ledger.claimSync(token, owner) is RoomResult.Rejected)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.tryBeginStart())
        assertFalse(f.ledger.startInProgress())
        assertFalse(f.ledger.addExistingSlot { fail("Retiring connection still owns the slot") })
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), f.ledger.reserveSync("scope", "b".repeat(64)))
        f.now = Duration.ofMinutes(11).toNanos()
        f.ledger.maintain()
        assertEquals(RoomCapacity(1, 0, 1), f.ledger.capacitySnapshot())
        f.ledger.left(owner)
        f.ledger.left(owner)
        assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
        assertEquals(0, f.ledger.syncPendingCount())
        assertTrue(f.ledger.reserveSync("scope", "b".repeat(64)) is RoomResult.Value)
    }

    @Test fun `confirmed release invalidates every sync state and old occupancy publications`() {
        val f = Fixture(capacity = 4)
        val claimedToken = "b".repeat(64)
        val admittedToken = "c".repeat(64)
        val claimed = connection("target", "claimed")
        val admitted = connection("target", "admitted")
        f.ledger.reserveSync("scope", token).value()
        f.ledger.reserveSync("scope", claimedToken).value()
        f.ledger.claimSync(claimedToken, claimed).value()
        f.ledger.reserveSync("scope", admittedToken).value()
        f.ledger.claimSync(admittedToken, admitted).value()
        f.ledger.admit(admitted).value()
        f.ledger.revokeRegistration(claimed)
        assertTrue(f.ledger.addExistingSlot { true })
        val revision = f.ledger.existingOccupancyRevision()
        f.ledger.resetAfterConfirmedRoomRelease()
        assertEquals(RoomCapacity(4, 0, 0), f.ledger.capacitySnapshot())
        assertEquals(0, f.ledger.syncPendingCount())
        assertFalse(f.ledger.startInProgress())
        assertTrue(f.ledger.renewSync("scope", admittedToken) is RoomResult.Rejected)
        assertTrue(f.ledger.claimSync(claimedToken, claimed) is RoomResult.Rejected)
        f.ledger.publish(true, 0, expectedExistingRevision = revision)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.claimDirect(connection("target", "late")))
        f.ledger.publishSyncScope("next")
        assertTrue(f.ledger.reserveSync("next", token) is RoomResult.Rejected)
        f.ledger.publish(true, 0, expectedExistingRevision = f.ledger.existingOccupancyRevision())
        assertTrue(f.ledger.reserveSync("next", "d".repeat(64)) is RoomResult.Value)
        assertTrue(f.ledger.admit(admitted) is RoomResult.Rejected)
    }

    @Test fun `generation scope change preserves admitted identity but retires an in flight sync claim`() {
        val f = Fixture(capacity = 2)
        val admitted = connection("target", "admitted")
        val pending = connection("target", "pending")
        f.ledger.reserveSync("scope", token).value()
        f.ledger.claimSync(token, admitted).value()
        f.ledger.admit(admitted).value()
        f.ledger.reserveSync("scope", "b".repeat(64)).value()
        f.ledger.claimSync("b".repeat(64), pending).value()
        f.ledger.publishSyncScope("next-generation")
        assertEquals(ReservationState.ADMITTED, f.ledger.renewSync("scope", token).value().state)
        assertEquals(RoomCapacity(2, 1, 1), f.ledger.capacitySnapshot())
        assertTrue(f.ledger.admit(pending) is RoomResult.Rejected)
        assertTrue(f.ledger.claimDirect(pending) is RoomResult.Rejected)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.tryBeginStart())
        assertFalse(f.ledger.startInProgress())
        f.ledger.left(pending)
        assertEquals(RoomCapacity(2, 1, 0), f.ledger.capacitySnapshot())
        assertEquals(RoomResult.Value(Unit), f.ledger.tryBeginStart())
    }

    @Test fun `handoff queue waiting still consumes its budget when sync leases share capacity`() {
        val f = Fixture(capacity = 2)
        f.ledger.reserveSync("scope", token).value()
        val request = reservation("queued")
        val grant = f.ledger.reserveWithRemaining(request, Duration.ofSeconds(2)).result().value()
        assertEquals(grant, f.ledger.reserve(request).result().value())
        f.now = Duration.ofSeconds(2).toNanos()
        assertEquals(RoomResult.Rejected(RoomFailure.EXPIRED), f.ledger.reserve(request).result())
        assertEquals(RoomCapacity(2, 0, 1), f.ledger.capacitySnapshot())
    }

    @Test fun `dynamic capacity can shrink and grow without dropping sync or AI occupancy`() {
        val f = Fixture()
        f.ledger.reserveSync("scope", token).value()
        f.ledger.updateCapacity(3)
        assertTrue(f.ledger.addExistingSlot { true })
        val direct = connection("target", "direct")
        val syncing = connection("target", "syncing")
        f.ledger.claimDirect(direct).value()
        f.ledger.updateCapacity(1)
        assertEquals(RoomCapacity(1, 1, 2), f.ledger.capacitySnapshot())
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), f.ledger.admit(direct))
        f.ledger.updateCapacity(3)
        f.ledger.claimSync(token, syncing).value()
        f.ledger.admit(direct).value()
        f.ledger.admit(syncing).value()
        assertEquals(RoomCapacity(3, 3, 0), f.ledger.capacitySnapshot())
    }
}
