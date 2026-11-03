package tserver.runtime.room

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*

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
}
