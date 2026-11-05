package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*

class RoomAdmissionLedgerTest {
    @Test fun `expired published gate rejects new claims and registration without losing claims`() {
        val f = Fixture(capacity = 2, mode = AdmissionMode.OPEN)
        f.ledger.publish(true, 0, java.time.Duration.ofSeconds(5))
        val grant = f.reserve().value()
        val waiting = f.reserve("waiting").value()
        val player = connection("target", "player")
        assertTrue(f.ledger.claim(grant.token, player) is RoomResult.Value)
        f.now = java.time.Duration.ofSeconds(5).toNanos()
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.reserve("new"))
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.claim(waiting.token, connection("target", "waiting")))
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.claimDirect(connection("target", "direct")))
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.admit(player))
        assertEquals(ReservationState.CLAIMED, f.ledger.lookup(grant.target, grant.transfer).result().value().state)
        f.ledger.publish(true, 0, java.time.Duration.ofSeconds(5))
        assertEquals(RoomResult.Value(Unit), f.ledger.admit(player))
    }

    @Test fun `start cancels unclaimed reservations and publication cannot reopen gate`() {
        val ledger = RoomAdmissionLedger(roomRef("target"), testCompatibility, testEndpoint, 2, accepting = true)
        val claimed = ledger.reserve(reservation("claimed")).result().value()
        val unclaimed = ledger.reserve(reservation("unclaimed")).result().value()
        val player = connection("target", "player")
        ledger.claim(claimed.token, player).value()
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.beginStart())
        ledger.publish(true, 0)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_FOUND), ledger.claim(unclaimed.token, connection("target", "late")))
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.reserve(reservation("new")).result())
        assertEquals(RoomResult.Value(Unit), ledger.admit(player))
        assertEquals(RoomResult.Value(Unit), ledger.beginStart())
        ledger.endStart()
        ledger.publish(true, 0)
        assertTrue(ledger.reserve(reservation("after")).result() is RoomResult.Value)
    }
    @Test fun `network thread claims are atomic and start waits for in flight registration`() {
        val ledger = RoomAdmissionLedger(roomRef("target"), testCompatibility, testEndpoint, 1, accepting = true)
        val grant = ledger.reserve(reservation("transfer")).result().value()
        val gate = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val results = (1..2).map { n -> pool.submit<RoomResult<ReservationSnapshot>> {
                gate.await()
                ledger.claim(grant.token, connection("target", "p$n"))
            } }
            gate.countDown()
            val claims = results.map { it.get() }
            assertEquals(1, claims.count { it is RoomResult.Value })
            assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.beginStart())
            assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.reserve(reservation("next")).result())
            val winner = claims.filterIsInstance<RoomResult.Value<ReservationSnapshot>>().single().value.connection!!
            assertEquals(RoomResult.Value(Unit), ledger.admit(winner))
            assertEquals(RoomResult.Value(Unit), ledger.beginStart())
        } finally { pool.shutdownNow() }
    }
    private class Fixture(capacity: Int = 1, mode: AdmissionMode = AdmissionMode.HANDOFF_ONLY, records: Int = 32) {
        var now = 0L
        val ledger = RoomAdmissionLedger(roomRef("target"), testCompatibility, testEndpoint, capacity,
            accepting = true, mode = mode, maxRecords = records, nanoTime = { now })
        fun reserve(id: String = "transfer") = ledger.reserve(reservation(id)).result()
    }

    @Test fun `handoff and direct connection compete for one actual capacity budget`() {
        val f = Fixture(mode = AdmissionMode.OPEN)
        f.reserve().value()
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), f.reserve("other"))
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), f.ledger.claimDirect(connection("target", "direct")))
        assertEquals(RoomCapacity(1, 0, 1), f.ledger.capacitySnapshot())
    }

    @Test fun `retry returns same grant without reserving again or renewing ttl`() {
        val f = Fixture()
        val first = f.reserve().value()
        f.now = testBudget.duration.toNanos() - 1
        assertEquals(first, f.reserve().value())
        assertEquals(1, f.ledger.capacitySnapshot().pending)
        f.now++
        assertEquals(RoomResult.Rejected(RoomFailure.EXPIRED), f.reserve())
        assertEquals(1, f.ledger.capacitySnapshot().available)
    }

    @Test fun `same transfer with different source is a key conflict`() {
        val f = Fixture()
        f.reserve()
        val different = reservation("transfer").copy(source = connection("entry", "different"))
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), f.ledger.reserve(different).result())
    }

    @Test fun `token can only be claimed once and claimed is not admitted`() {
        val f = Fixture()
        val grant = f.reserve().value()
        val first = connection("target", "first")
        val second = connection("target", "second")
        assertEquals(ReservationState.CLAIMED, f.ledger.claim(grant.token, first).value().state)
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), f.ledger.claim(grant.token, second))
        assertEquals(RoomCapacity(1, 0, 1), f.ledger.capacitySnapshot())
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), f.ledger.cancel(grant.target, grant.transfer).result())
        assertEquals(RoomResult.Value(Unit), f.ledger.admit(first))
        assertEquals(RoomResult.Value(Unit), f.ledger.admit(first))
        assertEquals(RoomCapacity(1, 1, 0), f.ledger.capacitySnapshot())
        f.now = testBudget.duration.toNanos() * 2
        assertEquals(RoomCapacity(1, 1, 0), f.ledger.capacitySnapshot())
        f.ledger.left(first)
        assertEquals(1, f.ledger.capacitySnapshot().available)
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), f.ledger.claim(grant.token, second))
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), f.ledger.claim(grant.token, first))
    }

    @Test fun `unclaimed token and old instance cannot declare admission`() {
        val f = Fixture()
        val grant = f.reserve().value()
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_FOUND), f.ledger.admit(connection("target")))
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), f.ledger.claim(grant.token, connection("rebuilt")))
        f.ledger.close()
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), f.ledger.reserve(reservation("new")).result())
    }

    @Test fun `failed target handshake releases claim while source cannot cancel a claimed token`() {
        val f = Fixture()
        val grant = f.reserve().value()
        val target = connection("target")
        f.ledger.claim(grant.token, target)
        f.ledger.left(target)
        assertEquals(ReservationState.FAILED, f.ledger.lookup(grant.target, grant.transfer).result().value().state)
        assertEquals(1, f.ledger.capacitySnapshot().available)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_FOUND), f.ledger.admit(target))
    }

    @Test fun `bounded history cannot be cleared while reservation is active`() {
        val f = Fixture(records = 1)
        val grant = f.reserve().value()
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), f.ledger.forget(grant.transfer))
        f.ledger.cancel(grant.target, grant.transfer)
        assertEquals(RoomResult.Rejected(RoomFailure.LIMIT_REACHED), f.reserve("next"))
        assertEquals(RoomResult.Value(Unit), f.ledger.forget(grant.transfer))
        assertTrue(f.reserve("next") is RoomResult.Value)
    }

    @Test fun `direct connections require claim and obey the same admission mode`() {
        val hidden = Fixture()
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED), hidden.ledger.claimDirect(connection("target")))
        val public = Fixture(mode = AdmissionMode.OPEN)
        val target = connection("target")
        public.ledger.claimDirect(target)
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), public.reserve())
        public.ledger.admit(target)
        assertEquals(RoomCapacity(1, 1, 0), public.ledger.capacitySnapshot())
    }

    @Test fun `changed target phase and compatibility are rechecked before reserving and claiming`() {
        val f = Fixture()
        assertEquals(RoomResult.Rejected(RoomFailure.INCOMPATIBLE), f.ledger.reserve(
            reservation("bad").copy(compatibility = CompatibilityKey("official115", "different-mods")),
        ).result())
        val grant = f.reserve().value()
        f.ledger.publish(false, 0)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.claim(grant.token, connection("target")))
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.reserve("next"))
    }

    @Test fun `phase changes during handshake cannot silently admit a new player into running match`() {
        val f = Fixture()
        val grant = f.reserve().value()
        val target = connection("target")
        f.ledger.claim(grant.token, target)
        f.ledger.publish(false, 0)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.admit(target))
        assertEquals(ReservationState.CLAIMED, f.ledger.lookup(grant.target, grant.transfer).result().value().state)
        f.ledger.left(target)
        assertEquals(0, f.ledger.capacitySnapshot().pending)
    }

    @Test fun `external occupancy cannot silently overfill a reserved target`() {
        val ledger = RoomAdmissionLedger(roomRef("target"), testCompatibility, testEndpoint, 1,
            existingOccupancy = 0, accepting = true)
        val grant = ledger.reserve(reservation("transfer")).result().value()
        ledger.publish(true, 1)
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), ledger.claim(grant.token, connection("target")))
        assertEquals(0, ledger.capacitySnapshot().available)
    }

    @Test fun expiredHandoffClaimKeepsSeatAcrossHistoryRetirementUntilLeft() {
        for (explicitForget in listOf(false, true)) {
            val f = Fixture(mode = AdmissionMode.OPEN)
            val grant = f.reserve().value()
            val owner = connection("target", "owner")
            f.ledger.claim(grant.token, owner).value()
            f.now = testBudget.duration.toNanos() - 1
            assertEquals(ReservationState.CLAIMED, f.ledger.snapshots().single().state)
            f.now++
            assertEquals(ReservationState.EXPIRED, f.ledger.snapshots().single().state)
            assertEquals(RoomCapacity(1, 0, 1), f.ledger.capacitySnapshot())
            assertTrue(f.ledger.admit(owner) is RoomResult.Rejected)
            assertTrue(f.ledger.claim(grant.token, owner) is RoomResult.Rejected)
            if (explicitForget) assertEquals(RoomResult.Value(Unit), f.ledger.forget(grant.transfer))
            else {
                f.now = java.time.Duration.ofMinutes(11).toNanos()
                f.ledger.maintain()
            }
            assertTrue(f.ledger.snapshots().isEmpty(), "Terminal history may retire independently of the seat")
            assertEquals(RoomCapacity(1, 0, 1), f.ledger.capacitySnapshot())
            assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.tryBeginStart())
            assertFalse(f.ledger.startInProgress())
            assertEquals(RoomResult.Rejected(RoomFailure.FULL), f.ledger.claimDirect(connection("target", "other")))
            assertTrue(f.ledger.claimDirect(owner) is RoomResult.Rejected)
            f.ledger.left(owner)
            f.ledger.left(owner)
            assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
            assertEquals(RoomResult.Value(Unit), f.ledger.claimDirect(connection("target", "other")))
        }
    }

    @Test fun directClaimDeadlineStaysThirtySecondsWhileExpiredSeatWaitsForLeft() {
        for (expired in listOf(false, true)) {
            val f = Fixture(mode = AdmissionMode.OPEN)
            val owner = connection("target", "owner")
            f.ledger.claimDirect(owner).value()
            f.now = java.time.Duration.ofSeconds(30).toNanos() - if (expired) 0L else 1L
            if (!expired) {
                assertEquals(RoomResult.Value(Unit), f.ledger.admit(owner))
                assertEquals(RoomCapacity(1, 1, 0), f.ledger.capacitySnapshot())
                continue
            }
            assertTrue(f.ledger.admit(owner) is RoomResult.Rejected, "The direct claim still expires at exactly 30 seconds")
            assertEquals(RoomCapacity(1, 0, 1), f.ledger.capacitySnapshot())
            f.ledger.publish(true, 0)
            f.now = java.time.Duration.ofMinutes(11).toNanos()
            f.ledger.maintain()
            assertEquals(RoomCapacity(1, 0, 1), f.ledger.capacitySnapshot())
            assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.tryBeginStart())
            assertFalse(f.ledger.startInProgress())
            assertTrue(f.ledger.claimDirect(owner) is RoomResult.Rejected)
            assertEquals(RoomResult.Rejected(RoomFailure.FULL), f.ledger.claimDirect(connection("target", "other")))
            f.ledger.left(owner)
            f.ledger.left(owner)
            assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
            assertEquals(RoomResult.Value(Unit), f.ledger.claimDirect(connection("target", "other")))
        }
    }

    @Test fun confirmedRoomReleaseAndCloseClearExpiredHandshakeSeats() {
        for (permanentClose in listOf(false, true)) {
            val f = Fixture(capacity = 2, mode = AdmissionMode.OPEN)
            val grant = f.reserve().value()
            val handoff = connection("target", "handoff")
            val direct = connection("target", "direct")
            f.ledger.claim(grant.token, handoff).value()
            f.ledger.claimDirect(direct).value()
            f.now = java.time.Duration.ofSeconds(30).toNanos()
            assertEquals(RoomCapacity(2, 0, 2), f.ledger.capacitySnapshot())
            if (permanentClose) f.ledger.close() else f.ledger.resetAfterConfirmedRoomRelease()
            assertEquals(RoomCapacity(2, 0, 0), f.ledger.capacitySnapshot(), "Confirmed release must not need later left callbacks")
            repeat(2) {
                f.ledger.left(handoff)
                f.ledger.left(direct)
                assertEquals(RoomCapacity(2, 0, 0), f.ledger.capacitySnapshot())
            }
            assertTrue(f.ledger.claim(grant.token, handoff) is RoomResult.Rejected)
            val next = connection("target", "next")
            if (permanentClose) {
                assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), f.ledger.claimDirect(next))
            } else {
                assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), f.ledger.claimDirect(next))
                f.ledger.publish(true, 0)
                assertEquals(RoomResult.Value(Unit), f.ledger.claimDirect(next))
            }
        }
    }

}
