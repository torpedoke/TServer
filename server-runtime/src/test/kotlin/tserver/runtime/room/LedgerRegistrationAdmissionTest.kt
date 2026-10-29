package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*

class LedgerRegistrationAdmissionTest {
    @Test fun `registration bridge consumes target token and releases closed connection`() {
        val ledger = RoomAdmissionLedger(roomRef("target"), testCompatibility, testEndpoint, 1, accepting = true)
        val gate = LedgerRegistrationAdmission(ledger)
        val grant = ledger.reserve(reservation("transfer")).result().value()
        val id = ConnectionId("network-connection")
        assertNotNull(gate.beforeRegister(id, null))
        assertNull(gate.beforeRegister(id, grant.token.value))
        assertNotNull(gate.beforeRegister(ConnectionId("other"), grant.token.value))
        assertTrue(gate.registered(id))
        assertEquals(ReservationState.ADMITTED, ledger.lookup(grant.target, grant.transfer).result().value().state)
        gate.closed(id)
        assertEquals(1, ledger.capacitySnapshot().available)
        assertNotNull(gate.beforeRegister(ConnectionId("reconnect"), grant.token.value))
    }
}
