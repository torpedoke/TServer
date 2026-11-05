package tserver.game

import java.time.Instant

/** Assigned by the host, shared by all four legacy room-input queues; not an engine operation ID. */
@JvmInline
value class RoomRequestId(val value: String)

enum class RoomRequestKind { START, LOBBY, KICK, TEXT }

enum class RoomRequestState {
    QUEUED, DISPATCHED,
    /** A trusted host handler accepted the request. NOT proof of engine/client completion. */
    ACCEPTED,
    REJECTED, STALE, CANCELLED,
    /** Already dispatched, so execution may have happened. Never safe to replay automatically. */
    UNKNOWN,
}

enum class RoomRequestUnknownReason { SCOPE_CHANGED, CLOSED, EXECUTION_UNCERTAIN }

enum class RoomRequestRejection { QUEUE_FULL, RECEIPT_CAPACITY, CLOSED, DUPLICATE_REQUEST, INVALID_CONNECTION }

enum class RoomRequestInvalidation { SCOPE_CHANGED, CLOSED }

/** A host-processing acknowledgement, deliberately not a lifecycle/engine-completion result. */
sealed interface RoomRequestResult {
    data object Accepted : RoomRequestResult
    /** Only a trusted handler that knows execution did not occur may assert a definite rejection. */
    data class Rejected(
        val reason: RejectReason,
        val detail: OperationRejectionDetail? = null,
    ) : RoomRequestResult
    data class Unknown(
        val reason: RoomRequestUnknownReason,
        val detail: OperationRejectionDetail? = null,
    ) : RoomRequestResult
}

/**
 * Legacy INVALID_STATE/OPEN_FAILED/RELEASE_FAILED can hide partial mutation or game-thread timeout.
 * Without trustworthy no-execution evidence it must remain UNKNOWN, never a disposable terminal.
 * START_EXECUTION_UNCERTAIN is an explicit post-dispatch outcome even when the legacy reason is LOAD_FAILED.
 * Other rejection reasons are preflight outcomes in the legacy room handlers. A handler that
 * knows an INVALID_STATE was preflight-only may explicitly supply RoomRequestResult.Rejected.
 */
fun OperationResult.toRoomRequestResult(): RoomRequestResult = when (this) {
    OperationResult.Accepted -> RoomRequestResult.Accepted
    is OperationResult.Rejected -> when {
        // A stable uncertainty code must not be weakened by the legacy LOAD_FAILED enum (or a contradictory marker).
        detail?.code == OperationFailureCode.START_EXECUTION_UNCERTAIN ->
            RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN, detail)
        reason !in setOf(RejectReason.INVALID_STATE, RejectReason.OPEN_FAILED, RejectReason.RELEASE_FAILED) ->
            RoomRequestResult.Rejected(reason, detail)
        detail?.context?.get(EXECUTION_NOT_STARTED) == "true" ->
            RoomRequestResult.Rejected(reason, detail)
        else -> RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN, detail)
    }
}

data class RoomRequestTransition(
    val state: RoomRequestState,
    val at: Instant,
    val result: RoomRequestResult? = null,
    val rejection: RoomRequestRejection? = null,
    val invalidation: RoomRequestInvalidation? = null,
)

/**
 * Immutable metadata and a detached history snapshot. submittedAt is sampled once at first offer.
 * UNKNOWN may be reconciled by a trusted result on the SAME ID; its transition remains in history.
 * No request payload/official connection object is exposed here.
 */
data class RoomRequestReceipt(
    val id: RoomRequestId,
    val kind: RoomRequestKind,
    val submittedAt: Instant,
    val generation: MatchGeneration,
    val actor: RoomActor,
    val connection: MessageConnectionRef?,
    val state: RoomRequestState,
    val history: List<RoomRequestTransition>,
) {
    val result: RoomRequestResult? get() = history.last().result
    val rejection: RoomRequestRejection? get() = history.last().rejection
}

/** A rejected offer is never enqueued, including when the bounded rejection reserve is exhausted. */
sealed interface RoomRequestOfferResult {
    val accepted: Boolean
    val receipt: RoomRequestReceipt?
    val receiptGap: Boolean

    data class Accepted(override val receipt: RoomRequestReceipt) : RoomRequestOfferResult {
        override val accepted: Boolean get() = true
        override val receiptGap: Boolean get() = false
    }

    data class Rejected(
        val reason: RoomRequestRejection,
        override val receipt: RoomRequestReceipt?,
        override val receiptGap: Boolean = receipt == null,
    ) : RoomRequestOfferResult {
        override val accepted: Boolean get() = false
    }
}

/** Counters saturate at Long.MAX_VALUE. A receipt gap explicitly means no queryable receipt exists. */
data class RoomRequestReceiptStats(
    val retained: Int,
    val activeOrUnknown: Int,
    val retainedTerminal: Int,
    val retainedAdmissionRejections: Int,
    val acceptedOffers: Long,
    val rejectedOffers: Long,
    val receiptGaps: Long,
    val evictedTerminalReceipts: Long,
    /** Adapter notices dropped by backpressure, stale connection, or send failure; never broadcast. */
    val rejectionNoticeGaps: Long = 0,
)
