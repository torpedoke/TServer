package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*

class DynamicAdmissionCapacityTest {
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
    private fun connection(id: String) = ConnectionRef(room, ConnectionId(id))
    private fun ledger() = RoomAdmissionLedger(room, CompatibilityKey("p", "c"), RedirectEndpoint("localhost", 5123),
        capacity = 0, accepting = true, mode = AdmissionMode.OPEN)
    @Test fun initialUnknownLimitIsClosedAndFinalAdmitChecksLatestLimit() {
        val l = ledger(); val actual = connection("human")
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.claimDirect(actual))
        Thread { l.updateCapacity(1) }.apply { start(); join() }
        assertEquals(RoomResult.Value(Unit), l.claimDirect(actual))
        l.updateCapacity(0)
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.admit(actual))
        assertEquals(1, l.capacitySnapshot().pending)
        l.updateCapacity(1)
        assertEquals(RoomResult.Value(Unit), l.admit(actual))
    }
    @Test fun shrinkingLimitPreservesAdmittedAndAiOccupancyIsNotHumanDoubleCount() {
        val l = ledger(); val actual = connection("human")
        assertThrows(IllegalArgumentException::class.java) { l.updateCapacity(-1) }
        l.updateCapacity(2); l.publish(true, 1)
        assertEquals(RoomResult.Value(Unit), l.claimDirect(actual))
        assertEquals(RoomResult.Value(Unit), l.admit(actual))
        assertEquals(RoomCapacity(2, 2, 0), l.capacitySnapshot())
        l.updateCapacity(0)
        assertEquals(RoomCapacity(0, 2, 0), l.capacitySnapshot())
        assertEquals(RoomResult.Value(Unit), l.admit(actual))
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.claimDirect(connection("new")))
        l.publish(true, 0)
        assertEquals(1, l.capacitySnapshot().occupied)
        l.left(actual); assertEquals(0, l.capacitySnapshot().occupied)
    }
    @Test fun failedPublicationBlocksInFlightStartExceptionWithoutLosingOccupancy() {
        val l = ledger(); l.updateCapacity(2); l.publish(true, 1)
        val actual = connection("human"); assertEquals(RoomResult.Value(Unit), l.claimDirect(actual))
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.beginStart())
        l.invalidatePublication()
        assertEquals(RoomCapacity(2, 1, 1), l.capacitySnapshot())
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.admit(actual))
        l.publish(false, 1, java.time.Duration.ofSeconds(5))
        assertEquals(RoomResult.Value(Unit), l.admit(actual))
    }
}
