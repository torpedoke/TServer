package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*

class Official115SpawnSubmissionTest {
    private val context = GameplayContext(SessionId("spawn"), MatchGeneration(1), SimulationEpoch(1))

    @Test
    fun `wipe alone does not block spawn but other terminal checks remain`() {
        val active = PlayerMatchState(victory = false, defeatedByTech = false, wipedOut = false)
        assertFalse(spawnBlockedByPlayerState(active))
        assertFalse(spawnBlockedByPlayerState(active.copy(wipedOut = true)))
        assertTrue(spawnBlockedByPlayerState(active.copy(wipedOut = true, victory = true)))
        assertTrue(spawnBlockedByPlayerState(active.copy(defeatedByTech = true)))
        assertTrue(spawnBlockedByPlayerState(active.copy(surrendered = true)))
    }

    @Test
    fun `preparation failure rejects without submitting a command`() {
        var submissions = 0
        val result = submitSpawnCommand(context, { error("cannot encode") }, { submissions++ }, { 42 })
        assertEquals(UnitSpawnSubmission.Rejected(UnitGameplayFailure.ENGINE_FAILURE), result)
        assertEquals(0, submissions)
    }

    @Test
    fun `enqueue exception after side effect is unknown and is not retried`() {
        val command = Any()
        val submitted = mutableListOf<Any>()
        val result = submitSpawnCommand(context, { command }, {
            submitted += it
            error("response lost after enqueue")
        }, { error("must not read tick") })
        assertEquals(UnitSpawnSubmission.Unknown(context), result)
        assertEquals(listOf(command), submitted)
    }

    @Test
    fun `receipt read failure after successful enqueue is unknown`() {
        var submissions = 0
        val result = submitSpawnCommand(context, { Any() }, { submissions++ }, { error("cannot read tick") })
        assertEquals(UnitSpawnSubmission.Unknown(context), result)
        assertEquals(1, submissions)
    }

    @Test
    fun `successful enqueue returns the official receipt`() {
        val command = Any()
        var submitted: Any? = null
        val result = submitSpawnCommand(context, { command }, { submitted = it }, {
            assertSame(command, submitted)
            42
        })
        assertEquals(UnitSpawnSubmission.Queued(context, 42), result)
    }

    @Test
    fun `reflection preserves interruption and does not swallow engine errors`() {
        try {
            assertEquals(UnitSpawnSubmission.Unknown(context), submitSpawnCommand(context, { Any() }, {
                throw java.lang.reflect.InvocationTargetException(InterruptedException("cancelled"))
            }, { 42 }))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertThrows(AssertionError::class.java) {
            submitSpawnCommand(context, { Any() }, {
                throw java.lang.reflect.InvocationTargetException(AssertionError("engine fatal"))
            }, { 42 })
        }
    }
}
