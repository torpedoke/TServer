package tserver.launcher

import java.time.Duration
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.EnginePhase
import tserver.room.*
import tserver.runtime.room.RoomAdmissionLedger

class LocalAdmissionPublicationTest {
    private fun ledger(maxRecords: Int = 4096, now: () -> Long = System::nanoTime) = RoomAdmissionLedger(
        RoomRef(ServerRef(ClusterId("local"), ServerId("server")), RoomInstanceId("room")),
        CompatibilityKey("176", "fixture"), RedirectEndpoint("127.0.0.1", 5123), 1,
        accepting = true, mode = AdmissionMode.OPEN, maxRecords = maxRecords, nanoTime = now,
    ).apply { publishSyncScope("scope") }

    @Test fun `return from a real match reopens admission but a pending lobby start does not`() {
        val ledger = ledger()
        val publisher = LocalAdmissionPublication()
        fun publish(phase: EnginePhase) = publisher.publish(ledger, phase, phase == EnginePhase.LOBBY, 0,
            ledger.existingOccupancyRevision())
        publish(EnginePhase.LOBBY)
        assertEquals(RoomResult.Value(Unit), ledger.beginStart())
        publish(EnginePhase.LOBBY)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.reserveSync("scope", "a".repeat(64)))
        publish(EnginePhase.IN_MATCH)
        publish(EnginePhase.READY)
        publish(EnginePhase.LOBBY)
        assertTrue(ledger.reserveSync("scope", "a".repeat(64)) is RoomResult.Value)
    }

    @Test fun `single server publication maintains expired idempotency records`() {
        var now = 0L
        val ledger = ledger(maxRecords = 2, now = { now })
        val publisher = LocalAdmissionPublication()
        for (token in listOf("a".repeat(64), "b".repeat(64))) {
            assertTrue(ledger.reserveSync("scope", token) is RoomResult.Value)
            ledger.releaseSync("scope", token)
        }
        assertEquals(RoomResult.Rejected(RoomFailure.LIMIT_REACHED), ledger.reserveSync("scope", "c".repeat(64)))
        now = Duration.ofMinutes(11).toNanos()
        publisher.publish(ledger, EnginePhase.LOBBY, true, 0, ledger.existingOccupancyRevision())
        assertTrue(ledger.reserveSync("scope", "c".repeat(64)) is RoomResult.Value)
    }
}
