package tserver.game

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GameplayOperationsTest {
    private val context = GameplayContext(SessionId("room"), MatchGeneration(1), SimulationEpoch(1))
    private val grant = ModCapabilityGrant("probe", "fixture", 1, "a".repeat(64))
    private val request = GameplayOperationRequest(context, "operation-1", RoomActor.Server, grant)

    @Test
    fun `request cannot self attest content evidence and grants are bound to context`() {
        var current = context
        var authorized = 0
        val authorizer = GameplayOperationAuthorizer { authorized++; null }
        assertEquals(RejectReason.NOT_AUTHORIZED, GameplayOperationGate({ current }, authorizer).validate(request))
        val gate = GameplayOperationGate({ current }, authorizer) { ctx, capability ->
            grant.takeIf { ctx == context && capability == grant.capabilityId }
        }
        assertNull(gate.validate(request))
        assertEquals(RejectReason.NOT_AUTHORIZED,
            gate.validate(request.copy(grant = grant.copy(contentDigest = "b".repeat(64)))))
        current = context.copy(epoch = SimulationEpoch(2))
        assertEquals(RejectReason.STALE_GENERATION, gate.validate(request))
        assertEquals(RejectReason.NOT_AUTHORIZED, gate.validate(request.copy(context = current)))
        assertEquals(1, authorized)
    }

    @Test
    fun `reload retains unresolved operations as unknown and never permits replay`() {
        val pending = GameplayPendingOperations(2)
        pending.submitted(context, "one")
        assertThrows(IllegalArgumentException::class.java) { pending.submitted(context, "one") }
        assertEquals(listOf(GameplayOperationState.Unknown("one", GameplayOperationState.UnknownReason.RELOADED)), pending.reload())
        assertEquals(context, pending.snapshot()["one"])
        assertTrue(pending.reload().isEmpty())
        assertThrows(IllegalArgumentException::class.java) { pending.submitted(context.copy(epoch = SimulationEpoch(2)), "one") }
        assertTrue(pending.observed("one"))
        assertFalse(pending.observed("one"))
        assertTrue(pending.unknownSnapshot().isEmpty())
        assertThrows(IllegalArgumentException::class.java) { pending.submitted(context, "one") }
        pending.submitted(context, "two")
        assertEquals(listOf(GameplayOperationState.Unknown("two", GameplayOperationState.UnknownReason.TIMED_OUT)),
            pending.invalidate(GameplayOperationState.UnknownReason.TIMED_OUT))
        assertThrows(IllegalStateException::class.java) { pending.submitted(context, "three") }
    }

    @Test
    fun `receipt log rejects gaps duplicate receipts and unread overflow`() {
        val log = GameplayReceiptLog<Long>(2) { it }
        log.append(0)
        assertThrows(IllegalArgumentException::class.java) { log.append(2) }
        assertThrows(IllegalArgumentException::class.java) { log.append(0) }
        log.append(1)
        assertThrows(IllegalStateException::class.java) { log.append(2) }
        assertEquals(listOf(0L, 1L), log.drain())
        log.append(2)
        assertEquals(listOf(2L), log.drain())
    }
}
