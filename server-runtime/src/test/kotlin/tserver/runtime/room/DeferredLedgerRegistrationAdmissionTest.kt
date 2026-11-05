package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.game.*
import tserver.room.*
import java.time.Duration

class DeferredLedgerRegistrationAdmissionTest {
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
    private var now = 0L
    private fun ledger() = RoomAdmissionLedger(room, CompatibilityKey("p", "c"), RedirectEndpoint("localhost", 5123), 1,
        accepting = true, mode = AdmissionMode.OPEN, nanoTime = { now })
    private fun runtime() = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(PolicyId("p", "check"))),
        supported = true, nanoTime = { now }).also {
        it.attach(MessageScope("s", "i", 1, RoomPhase.LOBBY), GamePhase.LOBBY, RoomSampleQuality.FRESH, 1)
    }
    private fun attempt(id: String = "a", query: String? = null) = RegistrationAttempt(ConnectionId(id), query, id, "client-fingerprint", "127.0.0.1")
    @Test fun stagedEvidenceDoesNotClaimOrAdmitEarly() {
        val l = ledger(); val r = runtime(); val stages = mutableListOf<ConnectionAdmissionStage>()
        r.forOwner("p") { true }.register("check") { f, c -> stages += f.stage; assertNull(f.identity.verifiedSubject); c.complete(ConnectionAdmissionDecision.Allow) }
        val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val ticket = gate.enqueue(attempt())
        assertEquals(DeferredRegistrationDecision.Pending, ticket.poll())
        assertEquals(0, l.capacitySnapshot().pending)
        r.step(); r.step()
        assertEquals(DeferredRegistrationDecision.Pending, ticket.poll())
        assertEquals(0, l.capacitySnapshot().pending)
        r.step(); r.step()
        assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
        assertEquals(listOf(ConnectionAdmissionStage.DIRECT, ConnectionAdmissionStage.FINAL_REGISTER), stages)
        assertNull(gate.beforeRegister(ConnectionId("a"), null))
        assertEquals(1, l.capacitySnapshot().pending); assertEquals(0, l.capacitySnapshot().occupied)
        assertTrue(gate.registered(ConnectionId("a")))
        ticket.cancel(); r.revokeOwner("p"); r.step()
        assertEquals(1, l.capacitySnapshot().occupied)
        assertTrue(gate.registered(ConnectionId("a")))
        assertEquals(1, l.capacitySnapshot().occupied)
        gate.closed(ConnectionId("a")); assertEquals(0, l.capacitySnapshot().occupied)
    }
    @Test fun finalStageDenialAndDisconnectNeverClaimCapacity() {
        for (disconnect in listOf(false, true)) {
            val l = ledger(); val r = runtime()
            r.forOwner("p") { true }.register("check") { f, c -> c.complete(
                if (f.stage == ConnectionAdmissionStage.FINAL_REGISTER) ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.POLICY)
                else ConnectionAdmissionDecision.Allow) }
            val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val ticket = gate.enqueue(attempt())
            r.step(); r.step(); ticket.poll()
            if (disconnect) gate.closed(ConnectionId("a"))
            r.step(); r.step()
            assertTrue(ticket.poll() is DeferredRegistrationDecision.Deny)
            assertFalse(ticket.validateAllow()); assertNotNull(gate.beforeRegister(ConnectionId("a"), null))
            assertEquals(0, l.capacitySnapshot().pending)
        }
    }
    @Test fun oldTokenAndChangedAttemptFailClosed() {
        val l = ledger(); val r = runtime()
        r.forOwner("p") { true }.register("check") { _, c -> c.complete(ConnectionAdmissionDecision.Allow) }
        val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val old = gate.enqueue(attempt(query = "unknown-token"))
        r.step(); r.step(); old.poll(); r.step(); r.step()
        assertEquals(DeferredRegistrationDecision.Allow, old.poll())
        assertNotNull(gate.beforeRegister(ConnectionId("a"), "unknown-token"))
        assertFalse(gate.registered(ConnectionId("a")))
        val original = gate.enqueue(attempt("b")); val conflict = gate.enqueue(attempt("b").copy(claimedName = "changed"))
        assertTrue(conflict.poll() is DeferredRegistrationDecision.Deny)
        assertFalse(original.validateAllow())
        assertEquals(0, l.capacitySnapshot().occupied)
    }
    @Test fun finalCapacityScopeAndDeadlineAreRechecked() {
        for (mode in 0..2) {
            val l = ledger(); val r = runtime()
            r.forOwner("p") { true }.register("check") { _, c -> c.complete(ConnectionAdmissionDecision.Allow) }
            val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val ticket = gate.enqueue(attempt())
            r.step(); r.step(); ticket.poll(); r.step(); r.step()
            assertTrue(ticket.validateAllow())
            when (mode) {
                0 -> l.publish(true, 1)
                1 -> r.attach(MessageScope("s", "i", 2, RoomPhase.LOBBY), GamePhase.LOBBY, RoomSampleQuality.FRESH, 2)
                else -> now = Duration.ofSeconds(5).toNanos()
            }
            assertNotNull(gate.beforeRegister(ConnectionId("a"), null))
            assertFalse(gate.registered(ConnectionId("a")))
        }
    }
}
