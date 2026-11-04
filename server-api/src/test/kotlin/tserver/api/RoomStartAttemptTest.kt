package tserver.api

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RoomStartAttemptTest {
    @Test fun failureIsExplicitAndParticipatesInSnapshotEqualityAndCopy() {
        val loading = RoomStartAttempt(1, 2, RoomStartState.LOADING, "map")
        val failed = RoomStartAttempt(1, 2, RoomStartState.FAILED, "map", "START_LOAD_FAILED", "map load failed")
        val scope = MessageScope("session", "instance", 2, RoomPhase.LOBBY)
        val snapshot = AutomationSnapshot(scope, emptyList(), startAttempt = loading)
        assertFalse(loading.rebuildRequired)
        assertTrue(failed.rebuildRequired)
        assertNotEquals(snapshot, snapshot.copy(startAttempt = failed))
        assertEquals(failed, snapshot.copy(startAttempt = failed).copy().startAttempt)
        assertEquals(failed, snapshot.copy(startAttempt = failed).component5())
    }
    @Test fun boundedFailuresDoNotPermitContradictoryOrUnboundedPublishedFacts() {
        assertThrows(IllegalArgumentException::class.java) { RoomStartAttempt(0, 1, RoomStartState.LOADING) }
        assertThrows(IllegalArgumentException::class.java) { RoomStartAttempt(1, 1, RoomStartState.FAILED) }
        assertThrows(IllegalArgumentException::class.java) { RoomStartAttempt(1, 1, RoomStartState.RUNNING, rebuildRequired = true) }
        assertThrows(IllegalArgumentException::class.java) { RoomStartAttempt(1, 1, RoomStartState.FAILED,
            failureCode = "START_LOAD_FAILED", failureReason = "x".repeat(513)) }
        assertThrows(IllegalArgumentException::class.java) { RoomStartAttempt(1, 1, RoomStartState.FAILED,
            failureCode = "START_LOAD_FAILED", failureReason = "bad\nreason") }
    }
}
