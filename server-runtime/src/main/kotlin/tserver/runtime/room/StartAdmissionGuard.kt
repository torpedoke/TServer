package tserver.runtime.room

import tserver.game.*
import tserver.room.*

/** One shared start boundary for deployment workers and standalone rooms. */
class StartAdmissionGuard(private val ledger: RoomAdmissionLedger) {
    fun start(action: () -> OperationResult): OperationResult {
        val attempt = ledger.tryBeginStart()
        if (attempt is RoomResult.Rejected) {
            val code = if (attempt.reason == RoomFailure.NOT_READY && ledger.syncPendingCount() > 0) OperationFailureCode.MOD_SYNC_PENDING
                else if (attempt.reason == RoomFailure.NOT_READY) OperationFailureCode.HANDSHAKES_PENDING
                else if (attempt.reason == RoomFailure.INVALID_STATE) OperationFailureCode.ALREADY_STARTING
                else OperationFailureCode.FACTS_UNAVAILABLE
            val capacity = ledger.capacitySnapshot()
            return OperationResult.Rejected(RejectReason.INVALID_STATE, OperationRejectionDetail(code, "admission",
                mapOf(EXECUTION_NOT_STARTED to "true", "failure" to attempt.reason.name, "pending" to capacity.pending.toString(),
                    "occupied" to capacity.occupied.toString(), "limit" to capacity.limit.toString())))
        }
        try {
            return action().also { result ->
                if (result is OperationResult.Rejected) {
                    if (result.toRoomRequestResult() is RoomRequestResult.Rejected) ledger.endStart()
                    else ledger.invalidatePublication()
                }
            }
        } catch (error: Throwable) {
            // Submission might already have happened. Do not reopen from an unknown outcome.
            ledger.invalidatePublication()
            throw error
        }
    }
}
