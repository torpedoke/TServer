package tserver.runtime.room

import tserver.game.*
import tserver.room.*
import tserver.runtime.room.RoomAdmissionLedger.StartAttempt

/** One shared start boundary for deployment workers and standalone rooms. */
class StartAdmissionGuard(private val ledger: RoomAdmissionLedger) {
    fun start(action: () -> OperationResult): OperationResult {
        val attempt = when (val result = ledger.tryBeginStartWithDetail()) {
            is StartAttempt.Blocked -> return rejection(result)
            is StartAttempt.Begun -> result
        }
        try {
            return action().also { result ->
                if (result is OperationResult.Rejected) {
                    ledger.onRejectedStart(attempt, result.toRoomRequestResult() is RoomRequestResult.Rejected)
                }
            }
        } catch (error: Throwable) {
            // Submission might already have happened. Do not reopen from an unknown outcome.
            ledger.onRejectedStart(attempt, executionNotStarted = false)
            throw error
        }
    }

    private fun rejection(attempt: StartAttempt.Blocked): OperationResult.Rejected {
        val pending = attempt.pending
        val code = when (attempt.reason) {
            RoomFailure.NOT_READY -> if (pending.syncTotal > 0) OperationFailureCode.MOD_SYNC_PENDING
                else OperationFailureCode.HANDSHAKES_PENDING
            RoomFailure.INVALID_STATE -> OperationFailureCode.ALREADY_STARTING
            else -> OperationFailureCode.FACTS_UNAVAILABLE
        }
        val context = buildMap {
            put(EXECUTION_NOT_STARTED, "true")
            put("failure", attempt.reason.name)
            attempt.blocker?.let { put("blocker", it.contextValue) }
            put("pending", attempt.capacity.pending.toString())
            put("occupied", attempt.capacity.occupied.toString())
            put("limit", attempt.capacity.limit.toString())
            put("syncReserved", pending.syncReserved.toString())
            put("syncRegistering", pending.syncRegistering.toString())
            put("connectionClosing", pending.connectionClosing.toString())
            put("handshakes", pending.handshakes.toString())
            put("handoffReserved", pending.handoffReserved.toString())
            put("syncClosing", pending.syncClosing.toString())
        }
        return OperationResult.Rejected(RejectReason.INVALID_STATE, OperationRejectionDetail(code, "admission", context))
    }
}
