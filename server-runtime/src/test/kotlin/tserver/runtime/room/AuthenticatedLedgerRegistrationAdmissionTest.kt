package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.game.*
import tserver.room.*
import tserver.runtime.auth.RegistrationAuthentication
import java.time.Duration

class AuthenticatedLedgerRegistrationAdmissionTest {
    private val room = roomRef("authenticated-game")
    private val connection = ConnectionId("authenticated-connection")
    private val request = RegistrationAttempt(connection, "host-issued-one-shot-ticket", "Alice", "fingerprint-alice", "127.0.0.1")
    private val principal = AuthenticatedPlayerAccount("durable-account-alice", "test-name-password", "Alice")

    /** This fixture supplies host evidence through the SPI, never through caller-declared metadata. */
    private class HostAuthentication(
        private val expected: RegistrationAttempt,
        private val principal: AuthenticatedPlayerAccount,
        private val isReconnect: Boolean,
    ) : RegistrationAuthentication {
        var proofValid = true
        var registrationAllowed = true
        var expectedSlot = 3
        var claimCalls = 0
        var tokenUsed = false
        var claimed: ConnectionId? = null
        val checkedSlots = mutableListOf<Pair<ConnectionId, Int?>>()
        val registeredCalls = mutableListOf<ConnectionId>()
        val closedCalls = mutableListOf<ConnectionId>()

        override fun claim(attempt: RegistrationAttempt): String? {
            claimCalls++
            if (!proofValid || tokenUsed || attempt != expected) return "No matching host proof"
            tokenUsed = true
            claimed = attempt.connection
            return null
        }
        override fun valid(connection: ConnectionId) = proofValid && claimed == connection
        override fun reconnect(connection: ConnectionId) = valid(connection) && isReconnect
        override fun account(connection: ConnectionId) = principal.takeIf { valid(connection) }
        override fun validateSlot(connection: ConnectionId, slot: Int?): Boolean {
            checkedSlots += connection to slot
            return valid(connection) && slot == expectedSlot
        }
        override fun registered(connection: ConnectionId): Boolean {
            registeredCalls += connection
            return registrationAllowed && valid(connection)
        }
        override fun closed(connection: ConnectionId) {
            closedCalls += connection
            if (claimed == connection) claimed = null
        }
    }

    private inner class Fixture(
        existingOccupancy: Int = 0,
        reconnect: Boolean = true,
        mode: AdmissionMode = AdmissionMode.OPEN,
    ) {
        var now = 0L
        val ledger = RoomAdmissionLedger(room, testCompatibility, testEndpoint, 1, existingOccupancy = existingOccupancy,
            accepting = true, mode = mode, nanoTime = { now })
        val authentication = HostAuthentication(request, principal, reconnect)
        val gate = LedgerRegistrationAdmission(ledger, nanoTime = { now }, authentication = authentication)
        fun enqueue(): DeferredRegistrationTicket = gate.enqueue(request).also {
            assertEquals(DeferredRegistrationDecision.Allow, it.poll())
            assertTrue(it.validateAllow())
        }
        fun enter(): DeferredRegistrationTicket = enqueue().also {
            assertNull(gate.beforeRegister(connection, request.query))
        }
    }

    private fun assertDenied(ticket: DeferredRegistrationTicket) {
        assertTrue(ticket.poll() is DeferredRegistrationDecision.Deny)
        assertFalse(ticket.validateAllow())
    }

    @Test fun `full room still admits host proven reconnect into original native slot`() {
        for (mode in listOf(AdmissionMode.OPEN, AdmissionMode.HANDOFF_ONLY)) {
            val f = Fixture(existingOccupancy = 1, mode = mode)
            assertEquals(0, f.ledger.capacitySnapshot().available)
            f.enter()
            assertTrue(f.gate.registeredSlot(connection, 3), "A reconnect restores an existing participant, not a new seat; mode=$mode")
            assertEquals(listOf(connection to 3), f.authentication.checkedSlots)
            assertEquals(listOf(connection), f.authentication.registeredCalls)
            assertEquals(principal, f.gate.authenticatedAccount(connection))
            assertEquals(0, f.ledger.capacitySnapshot().available)
            assertNotNull(f.gate.beforeRegister(ConnectionId("public-caller"), request.query))
            f.gate.closed(connection)
            assertEquals(RoomCapacity(1, 1, 0), f.ledger.capacitySnapshot())
        }
    }

    @Test fun `authenticated new account cannot use reconnect capacity exception`() {
        val f = Fixture(existingOccupancy = 1, reconnect = false)
        f.enqueue()
        assertNotNull(f.gate.beforeRegister(connection, request.query))
        assertFalse(f.gate.registeredSlot(connection, 3))
        assertTrue(f.authentication.registeredCalls.isEmpty())
        assertEquals(RoomCapacity(1, 1, 0), f.ledger.capacitySnapshot())
    }

    @Test fun `public caller without authentication cannot turn ticket or declared identity into reconnect proof`() {
        val ledger = RoomAdmissionLedger(room, testCompatibility, testEndpoint, 1, existingOccupancy = 1,
            accepting = true, mode = AdmissionMode.OPEN)
        val gate = LedgerRegistrationAdmission(ledger)
        for ((index, query) in listOf(null, request.query).withIndex()) {
            val id = ConnectionId("public-$index")
            gate.enqueue(request.copy(connection = id, query = query))
            assertNotNull(gate.beforeRegister(id, query))
            assertFalse(gate.registeredSlot(id, 3))
            assertEquals(RoomCapacity(1, 1, 0), ledger.capacitySnapshot())
        }
    }

    @Test fun `synchronous callbacks cannot bypass host claim even with correct ticket text`() {
        val f = Fixture()
        assertNotNull(f.gate.beforeRegister(connection, request.query))
        assertFalse(f.gate.registeredSlot(connection, 3))
        assertFalse(f.gate.registered(connection))
        assertEquals(0, f.authentication.claimCalls)
        assertTrue(f.authentication.registeredCalls.isEmpty())
        assertNull(f.gate.authenticatedAccount(connection))
        assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
    }

    @Test fun `missing forged and replayed ticket fail before touching capacity`() {
        for (query in listOf(null, "forged", principal.accountId)) {
            val f = Fixture()
            assertDenied(f.gate.enqueue(request.copy(query = query)))
            assertNotNull(f.gate.beforeRegister(connection, query))
            assertFalse(f.gate.registeredSlot(connection, 3))
            assertNull(f.gate.authenticatedAccount(connection))
            assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
        }
        val f = Fixture()
        f.enter()
        assertTrue(f.gate.registeredSlot(connection, 3))
        val other = ConnectionId("replay-connection")
        assertDenied(f.gate.enqueue(request.copy(connection = other)))
        assertNotNull(f.gate.beforeRegister(other, request.query))
        assertFalse(f.gate.registeredSlot(other, 3))
        assertEquals(principal, f.gate.authenticatedAccount(connection))
        f.gate.closed(connection)
        assertDenied(f.gate.enqueue(request))
        assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
    }

    @Test fun `identical enqueue is idempotent but changed identity cancels original proof`() {
        val changes: List<(RegistrationAttempt) -> RegistrationAttempt> = listOf(
            { it.copy(claimedName = "Other") }, { it.copy(clientFingerprint = "other-fingerprint") },
            { it.copy(query = "other-ticket") }, { it.copy(observedRemoteAddress = "127.0.0.2") },
        )
        for (change in changes) {
            val f = Fixture()
            val original = f.enqueue()
            assertSame(original, f.gate.enqueue(request))
            assertEquals(1, f.authentication.claimCalls)
            assertDenied(f.gate.enqueue(change(request)))
            assertDenied(original)
            assertNotNull(f.gate.beforeRegister(connection, request.query))
            assertFalse(f.gate.registeredSlot(connection, 3))
            assertNull(f.gate.authenticatedAccount(connection))
            assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
        }
    }

    @Test fun `legacy registered callback cannot bypass native slot proof in authenticated room`() {
        val f = Fixture()
        f.enter()
        assertFalse(f.gate.registered(connection))
        assertTrue(f.authentication.registeredCalls.isEmpty())
        assertEquals(0, f.ledger.capacitySnapshot().occupied)
        f.gate.closed(connection)
        assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
    }

    @Test fun `registration still requires beforeRegister and exact query binding`() {
        val f = Fixture()
        f.enqueue()
        assertNotNull(f.gate.beforeRegister(connection, "changed-query"))
        assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
        assertFalse(f.gate.registeredSlot(connection, 3))
        assertTrue(f.authentication.registeredCalls.isEmpty())
    }

    @Test fun `slot mismatch and missing slot never complete authentication`() {
        for (slot in listOf<Int?>(null, 2, 4)) {
            val f = Fixture()
            val ticket = f.enter()
            assertFalse(f.gate.registeredSlot(connection, slot), "slot=$slot")
            assertEquals(listOf(connection to slot), f.authentication.checkedSlots)
            assertTrue(f.authentication.registeredCalls.isEmpty())
            assertTrue(connection in f.authentication.closedCalls)
            assertDenied(ticket)
            assertEquals(0, f.ledger.capacitySnapshot().occupied)
            assertFalse(f.gate.registeredSlot(connection, 3))
            f.gate.closed(connection)
            assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
        }
    }

    @Test fun `proof revocation and registration deadline are rechecked after native entry`() {
        for (expire in listOf(false, true)) {
            val f = Fixture()
            val ticket = f.enter()
            if (expire) f.now = Duration.ofSeconds(5).toNanos() else f.authentication.proofValid = false
            assertDenied(ticket)
            assertFalse(f.gate.registeredSlot(connection, 3))
            assertTrue(f.authentication.registeredCalls.isEmpty())
            assertEquals(0, f.ledger.capacitySnapshot().occupied)
            f.gate.closed(connection)
            assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
        }
    }

    @Test fun `closed stale or nonaccepting ledger never permits even proven reconnect`() {
        for (invalidation in 0..2) {
            val f = Fixture(existingOccupancy = 1)
            f.enqueue()
            when (invalidation) {
                0 -> f.ledger.close()
                1 -> f.ledger.invalidatePublication()
                else -> f.ledger.publish(accepting = false, existingOccupancy = 1)
            }
            assertNotNull(f.gate.beforeRegister(connection, request.query), "invalidation=$invalidation")
            assertFalse(f.gate.registeredSlot(connection, 3))
            assertTrue(f.authentication.registeredCalls.isEmpty())
        }
        val f = Fixture(mode = AdmissionMode.CLOSED)
        f.enqueue()
        assertNotNull(f.gate.beforeRegister(connection, request.query))
        assertFalse(f.gate.registeredSlot(connection, 3))
    }

    @Test fun `host registration failure must not leave an admitted or retryable connection`() {
        val f = Fixture(reconnect = false)
        f.enter()
        f.authentication.registrationAllowed = false
        assertFalse(f.gate.registeredSlot(connection, 3))
        assertEquals(listOf(connection), f.authentication.registeredCalls)
        assertNull(f.gate.authenticatedAccount(connection))
        // A native slot may remain pending retirement, but authentication failure is not admission.
        assertEquals(0, f.ledger.capacitySnapshot().occupied)
        assertFalse(f.gate.registeredSlot(connection, 3))
        f.gate.closed(connection)
        assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
    }

    @Test fun `close cancels pending proof and releases admitted connection without replay`() {
        for (entered in listOf(false, true)) {
            val f = Fixture()
            val ticket = if (entered) f.enter() else f.enqueue()
            f.gate.closed(connection)
            f.gate.closed(connection)
            assertDenied(ticket)
            assertNull(f.gate.authenticatedAccount(connection))
            assertFalse(f.gate.registeredSlot(connection, 3))
            assertDenied(f.gate.enqueue(request))
            assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
        }
        val f = Fixture()
        val ticket = f.enter()
        assertTrue(f.gate.registeredSlot(connection, 3))
        ticket.cancel() // Late ticket cancellation must not revoke an admitted connection.
        assertEquals(principal, f.gate.authenticatedAccount(connection))
        assertTrue(f.gate.registeredSlot(connection, 3))
        assertEquals(listOf(connection), f.authentication.registeredCalls)
        f.gate.closed(connection)
        assertNull(f.gate.authenticatedAccount(connection))
        assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
    }

    @Test fun `host account is propagated as authenticated policy identity through both stages`() {
        val f = Fixture(reconnect = false)
        val runtime = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(PolicyId("policy", "check"))),
            supported = true, nanoTime = { f.now })
        runtime.attach(MessageScope("server", "instance", 1, RoomPhase.LOBBY), GamePhase.LOBBY, RoomSampleQuality.FRESH, 1)
        val stages = mutableListOf<ConnectionAdmissionStage>()
        runtime.forOwner("policy") { true }.register("check") { facts, completion ->
            stages += facts.stage
            assertEquals(AdmissionIdentityTrust.AUTHENTICATED, facts.identity.trust)
            assertEquals(principal.accountId, facts.identity.verifiedSubject)
            assertEquals(request.claimedName, facts.identity.declaredName)
            assertEquals(request.clientFingerprint, facts.identity.declaredFingerprint)
            completion.complete(ConnectionAdmissionDecision.Allow)
        }
        val gate = LedgerRegistrationAdmission(f.ledger, runtime, nanoTime = { f.now }, authentication = f.authentication)
        val ticket = gate.enqueue(request)
        assertEquals(DeferredRegistrationDecision.Pending, ticket.poll())
        assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
        runtime.step(); runtime.step()
        assertEquals(DeferredRegistrationDecision.Pending, ticket.poll())
        runtime.step(); runtime.step()
        assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
        assertEquals(listOf(ConnectionAdmissionStage.CLAIM, ConnectionAdmissionStage.FINAL_REGISTER), stages)
        assertNull(gate.beforeRegister(connection, request.query))
        assertTrue(gate.registeredSlot(connection, 3))
        assertEquals(principal, gate.authenticatedAccount(connection))
        gate.closed(connection)
        assertEquals(RoomCapacity(1, 0, 0), f.ledger.capacitySnapshot())
    }
}
