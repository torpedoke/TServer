package tserver.headless

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.game.EnginePhase
import tserver.game.LockstepCommand
import tserver.game.MatchGeneration
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.game.Submission

class Official115AdapterTest {
    @Test
    fun `unloaded adapter rejects operations and returns an empty snapshot`() {
        val adapter = Official115Adapter()

        assertEquals(EnginePhase.ABSENT, adapter.report().phase)
        assertEquals(OperationResult.Rejected(RejectReason.UNSUPPORTED), adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.UNSUPPORTED), adapter.openLobby())
        assertTrue(adapter.snapshot().players.isEmpty())
        assertEquals(adapter.report().generation, adapter.snapshot().generation)
        assertEquals(
            Submission.Rejected(RejectReason.UNSUPPORTED),
            adapter.submit(LockstepCommand(MatchGeneration(0), "spawn", emptyMap(), null)),
        )
    }

    @Test
    fun `destroy is repeatable and closes later operations`() {
        val adapter = Official115Adapter()

        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(EnginePhase.DESTROYED, adapter.report().phase)
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.sendChat("x"))
        assertEquals(
            Submission.Rejected(RejectReason.DESTROYED),
            adapter.submit(LockstepCommand(MatchGeneration(0), "spawn", emptyMap(), null)),
        )
    }
}
