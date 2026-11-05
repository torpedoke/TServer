package tserver.game

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GuardedUnitSpawnRequestTest {
    @Test fun `default guarded entry stays unsupported even when old spawn exists`() {
        var legacyCalls = 0
        val legacy = object : UnitGameplay {
            override fun spawnUnit(request: UnitSpawnRequest): UnitSpawnSubmission {
                legacyCalls++
                return UnitSpawnSubmission.Queued(current(), 9L)
            }
        }
        assertFalse(legacy.supportsTrackedSpawns())
        assertEquals(UnitSpawnSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED), legacy.spawnGuardedUnit(request()))
        assertEquals(0, legacyCalls)
    }

    @Test fun `guarded request validates full context and finite bounded fields`() {
        val valid = request()
        assertTrue(valid.valid())
        listOf(
            valid.copy(expectedContext = current().copy(sessionId = SessionId(" "))),
            valid.copy(expectedContext = current().copy(sessionId = SessionId("s\u0085"))),
            valid.copy(expectedContext = current().copy(sessionId = SessionId("s".repeat(257)))),
            valid.copy(expectedContext = current().copy(generation = MatchGeneration(-1L))),
            valid.copy(expectedContext = current().copy(epoch = SimulationEpoch(-1L))),
            valid.copy(expectedParticipantId = MatchParticipantId("")),
            valid.copy(expectedParticipantId = MatchParticipantId("p\t1")),
            valid.copy(expectedParticipantId = MatchParticipantId("p\u007f1")),
            valid.copy(expectedParticipantId = MatchParticipantId("p".repeat(257))),
            valid.copy(ownerSlot = -1), valid.copy(typeKey = " "), valid.copy(typeKey = "u\n"),
            valid.copy(typeKey = "u".repeat(129)), valid.copy(x = Double.NaN), valid.copy(y = Double.NEGATIVE_INFINITY),
            valid.copy(x = 100_000.1), valid.copy(y = -100_000.1),
        ).forEach { assertFalse(it.valid(), "invalid guarded request must fail before any backend call") }
        assertTrue(valid.copy(expectedParticipantId = MatchParticipantId("p".repeat(256)),
            x = 100_000.0, y = -100_000.0).valid())
        assertTrue(valid.copy(ownerSlot = Int.MAX_VALUE).valid(), "backend must enforce its actual slot capacity")
    }

    @Test fun `support opt in does not turn the default method into legacy spawn fallback`() {
        var legacyCalls = 0
        val incomplete = object : UnitGameplay {
            override fun supportsTrackedSpawns() = true
            override fun spawnUnit(request: UnitSpawnRequest): UnitSpawnSubmission {
                legacyCalls++
                return UnitSpawnSubmission.Queued(current(), 9L)
            }
        }
        assertEquals(UnitSpawnSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED), incomplete.spawnGuardedUnit(request()))
        assertEquals(0, legacyCalls)
    }

    private fun current() = GameplayContext(SessionId("session"), MatchGeneration(1L), SimulationEpoch(0L))
    private fun request() = GuardedUnitSpawnRequest(current(), MatchParticipantId("participant"), 1, "helper", 1.0, 2.0)
}
