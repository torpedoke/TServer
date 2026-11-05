package tserver.headless.official115

import java.io.IOException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.EXECUTION_NOT_STARTED
import tserver.game.OperationFailureCode
import tserver.game.OperationResult
import tserver.game.RegistrationAdmission
import tserver.game.RejectReason
import tserver.game.operationRejectionDetail
import tserver.room.ConnectionId

class Official115AiSlotAdmissionTest {
    @Test
    fun `without slot admission the detailed native result is returned unchanged`() {
        val native = rejected(OperationFailureCode.NO_FREE_SLOTS, executionNotStarted = true)
        var calls = 0
        assertSame(native, admitOfficial115AiSlot(null) { calls++; native })
        assertEquals(1, calls)
    }

    @Test
    fun `slot gate denial never invokes native mutation and is a definite API11 rejection`() {
        val admission = SlotAdmission(allow = false)
        val result = admitOfficial115AiSlot(admission) { fail("Slot gate must run before native add-AI") }
            as OperationResult.Rejected
        assertEquals(OperationFailureCode.POLICY_DENIED, result.detail?.code)
        assertEquals("admission", result.detail?.layer)
        assertEquals("true", result.detail?.context?.get(EXECUTION_NOT_STARTED))
        assertEquals(0, admission.occupied)
    }

    @Test
    fun `accepted AI mutation runs once inside the slot gate and charges exactly one slot`() {
        val admission = SlotAdmission()
        var calls = 0
        val caller = Thread.currentThread()
        assertSame(OperationResult.Accepted, admitOfficial115AiSlot(admission) {
            assertSame(caller, Thread.currentThread())
            assertTrue(admission.insideAction)
            calls++
            OperationResult.Accepted
        })
        assertEquals(1, calls)
        assertEquals(1, admission.occupied)
        assertFalse(admission.insideAction)
    }

    @Test
    fun `native denial or uncertain mutation keeps its detail and does not charge a confirmed slot`() {
        for (native in listOf(
            rejected(OperationFailureCode.NO_FREE_SLOTS, executionNotStarted = true),
            rejected(OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, executionNotStarted = false),
        )) {
            val admission = SlotAdmission()
            var calls = 0
            assertSame(native, admitOfficial115AiSlot(admission) { calls++; native })
            assertEquals(1, calls)
            assertEquals(0, admission.occupied)
            assertFalse(admission.insideAction)
        }
    }

    @Test
    fun `throwing native mutation propagates without fabricating a success or definite rejection`() {
        val admission = SlotAdmission()
        val failure = IOException("Native mutation failed")
        assertSame(failure, assertThrows(IOException::class.java) {
            admitOfficial115AiSlot(admission) { throw failure }
        })
        assertEquals(0, admission.occupied)
        assertFalse(admission.insideAction)
    }

    private fun rejected(code: OperationFailureCode, executionNotStarted: Boolean) = OperationResult.Rejected(
        RejectReason.INVALID_STATE,
        operationRejectionDetail(code, "engine", buildMap {
            put("operation", "add-ai")
            put("engineCapacity", "16")
            if (executionNotStarted) put(EXECUTION_NOT_STARTED, "true")
        }),
    )

    private class SlotAdmission(private val allow: Boolean = true) : RegistrationAdmission {
        var occupied = 0
            private set
        var insideAction = false
            private set
        override fun beforeRegister(connection: ConnectionId, query: String?): String? = null
        override fun registered(connection: ConnectionId) = true
        override fun closed(connection: ConnectionId) {}
        override fun addExistingSlot(action: () -> Boolean): Boolean {
            if (!allow) return false
            insideAction = true
            return try {
                action().also { if (it) occupied++ }
            } finally { insideAction = false }
        }
    }
}
