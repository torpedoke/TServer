package tserver.runtime.room

import tserver.api.policy.ConnectionAdmissionOutcomeState
import tserver.api.policy.ConnectionAdmissionReason
import tserver.api.policy.ConnectionAdmissionStage
import tserver.room.*
import java.time.Duration
import java.util.ArrayDeque

/** Worker reserve inbox. HTTP methods touch only local metadata; step is the sole policy/execution owner. */
class DeferredReservationQueue(
    private val ledger: RoomAdmissionLedger,
    private val policiesRequired: Boolean = false,
    private val maxPending: Int = 64,
    private val maxHistory: Int = 4096,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val ownerThread = Thread.currentThread()
    private val lock = Any()
    private class Record(val operationId: String, val request: ReservationRequest, val accepted: Long) {
        var result: RoomResult<ReservationGrant>? = null
        var completedAt: Long? = null
        var admission: ConnectionAdmissionRequest? = null
        var initialReceipt: ConnectionAdmissionReceipt? = null
    }
    private val records = linkedMapOf<String, Record>()
    private val transfers = mutableMapOf<TransferId, Record>()
    // Scheduling order is independent of the insertion-ordered idempotency history.
    private val pendingOrder = ArrayDeque<Record>()
    private var runtime: ConnectionAdmissionRuntime? = null
    private var closed = false
    // Match the ledger default and exceed the maximum five-minute request budget.
    private val historyRetentionNanos = Duration.ofMinutes(10).toNanos()
    init { require(maxPending > 0 && maxHistory >= maxPending) }
    fun attach(runtime: ConnectionAdmissionRuntime) {
        check(Thread.currentThread() === ownerThread)
        require(runtime.room == ledger.room)
        synchronized(lock) { this.runtime = runtime }
    }
    /** null is the existing operation protocol's OUTCOME_UNKNOWN, not a grant or a reservation. */
    fun submit(operationId: String, request: ReservationRequest): RoomResult<ReservationGrant>? = synchronized(lock) {
        require(operationId.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")))
        maintainHistory()
        records[operationId]?.let { return@synchronized if (it.request == request) status(operationId) else RoomResult.Rejected(RoomFailure.KEY_CONFLICT) }
        transfers[request.transfer]?.let { return@synchronized if (it.request == request && it.operationId == operationId) it.result else RoomResult.Rejected(RoomFailure.KEY_CONFLICT) }
        if (closed || request.target != ledger.room) return@synchronized RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (records.values.count { it.result == null } >= maxPending || records.size >= maxHistory)
            return@synchronized RoomResult.Rejected(RoomFailure.LIMIT_REACHED)
        val r = Record(operationId, request, nanoTime())
        records[operationId] = r; transfers[request.transfer] = r
        pendingOrder.addLast(r)
        null
    }
    fun status(operationId: String): RoomResult<ReservationGrant>? {
        val expired = synchronized(lock) {
            val r = records[operationId] ?: return@synchronized null
            if (r.result == null && remaining(r).isZero) {
                complete(r, RoomResult.Rejected(RoomFailure.EXPIRED))
                r to r.admission
            } else null
        }
        if (expired != null) {
            val (r, request) = expired
            if (request != null &&
                runtime?.settle(request, ConnectionAdmissionOutcomeState.EXPIRED, ConnectionAdmissionReason.EXPIRED) != true)
                runtime?.cancel(request.requestId)
            return r.result
        }
        return synchronized(lock) { records[operationId]?.result }
    }
    fun contains(operationId: String): Boolean = synchronized(lock) { operationId in records }
    fun cancel(transfer: TransferId): RoomResult<Unit> = synchronized(lock) {
        val r = transfers[transfer]
        if (r != null && r.result == null) {
            complete(r, RoomResult.Rejected(RoomFailure.INVALID_STATE))
            r.admission?.let { runtime?.cancel(it.requestId) }
            RoomResult.Value(Unit)
        } else ledger.cancel(ledger.room, transfer).poll() ?: RoomResult.Unknown
    }
    private fun knownTerminal(result: RoomResult<ReservationGrant>?): Boolean =
        result is RoomResult.Value || result is RoomResult.Rejected && result.reason != RoomFailure.OUTCOME_UNKNOWN

    /** All result publication and retirement share the queue lock; queries never renew retention. */
    private fun complete(r: Record, result: RoomResult<ReservationGrant>) {
        pendingOrder.remove(r)
        r.result = result
        if (r.completedAt == null && knownTerminal(result)) r.completedAt = nanoTime()
    }
    private fun maintainHistory() {
        val now = nanoTime()
        records.entries.removeIf { (_, record) ->
            val completed = record.completedAt
            val remove = knownTerminal(record.result) && completed != null && now - completed >= historyRetentionNanos
            if (remove) transfers.remove(record.request.transfer, record)
            remove
        }
    }

    private fun remaining(r: Record) = Duration.ofNanos((r.request.budget.duration.toNanos() - (nanoTime() - r.accepted)).coerceAtLeast(0))
    fun step() {
        check(Thread.currentThread() === ownerThread)
        val pending = synchronized(lock) {
            maintainHistory()
            List(minOf(8, pendingOrder.size)) {
                pendingOrder.removeFirst().also { pendingOrder.addLast(it) }
            }
        }
        pending.forEach { r ->
            var rejection: RoomFailure? = null
            if (remaining(r).isZero) rejection = RoomFailure.EXPIRED
            val evaluator = runtime
            if (rejection == null && evaluator == null && policiesRequired) rejection = RoomFailure.UNSUPPORTED
            if (rejection == null && evaluator != null) {
                val req = synchronized(lock) {
                    if (r.result != null) return@forEach
                    if (remaining(r).isZero) { complete(r, RoomResult.Rejected(RoomFailure.EXPIRED)); return@forEach }
                    r.admission ?: ConnectionAdmissionRequest("reserve:" + java.util.UUID.randomUUID().toString(), ledger.room,
                    source = r.request.source, stage = ConnectionAdmissionStage.RESERVE,
                    timeout = remaining(r), binding = r.request.transfer.value).also { r.admission = it; r.initialReceipt = evaluator.submit(it) }
                }
                when (val receipt = evaluator.status(req.requestId) ?: r.initialReceipt) {
                    null -> rejection = RoomFailure.OUTCOME_UNKNOWN
                    else -> when (receipt.state) {
                        ConnectionAdmissionState.QUEUED, ConnectionAdmissionState.WAITING, ConnectionAdmissionState.COMMITTING -> return@forEach
                        ConnectionAdmissionState.ALLOWED -> if (!evaluator.consume(req)) rejection = RoomFailure.NOT_READY
                        else -> rejection = when (receipt.reason) {
                            ConnectionAdmissionReason.EXPIRED -> RoomFailure.EXPIRED
                            ConnectionAdmissionReason.QUEUE_FULL -> RoomFailure.LIMIT_REACHED
                            ConnectionAdmissionReason.UNSUPPORTED -> RoomFailure.UNSUPPORTED
                            ConnectionAdmissionReason.STALE -> RoomFailure.STALE_ROOM
                            else -> RoomFailure.NOT_AUTHORIZED
                        }
                    }
                }
            }
            // This lock protects cancel, the authoritative RESERVE commit and its terminal publication.
            synchronized(lock) {
                if (r.result == null) {
                    val request = r.admission
                    val result = rejection?.let { RoomResult.Rejected(it) }
                        ?: if (evaluator != null && request != null && !evaluator.beginCommit(request))
                            RoomResult.Rejected(RoomFailure.NOT_READY)
                        else ledger.reserveWithRemaining(r.request, remaining(r)).poll() ?: RoomResult.Unknown
                    complete(r, result)
                    settleReservation(r, result)
                }
            }
        }
    }
    private fun settleReservation(r: Record, result: RoomResult<ReservationGrant>) {
        val request = synchronized(lock) { r.admission } ?: return
        val evaluator = runtime ?: return
        when (result) {
            is RoomResult.Value -> evaluator.settle(request, ConnectionAdmissionOutcomeState.GRANTED)
            is RoomResult.Rejected -> when (result.reason) {
                RoomFailure.EXPIRED -> evaluator.settle(request, ConnectionAdmissionOutcomeState.EXPIRED,
                    ConnectionAdmissionReason.EXPIRED)
                RoomFailure.STALE_ROOM -> evaluator.settle(request, ConnectionAdmissionOutcomeState.STALE,
                    ConnectionAdmissionReason.STALE)
                RoomFailure.OUTCOME_UNKNOWN -> evaluator.settle(request, ConnectionAdmissionOutcomeState.UNKNOWN,
                    ConnectionAdmissionReason.HANDLER_FAILED)
                else -> evaluator.settle(request, ConnectionAdmissionOutcomeState.DENIED,
                    result.reason.toAdmissionReason())
            }
            RoomResult.Unknown -> evaluator.settle(request, ConnectionAdmissionOutcomeState.UNKNOWN)
        }
    }
    private fun RoomFailure.toAdmissionReason(): ConnectionAdmissionReason = when (this) {
        RoomFailure.FULL, RoomFailure.LIMIT_REACHED -> ConnectionAdmissionReason.CAPACITY
        RoomFailure.STALE_ROOM, RoomFailure.STALE_CONNECTION -> ConnectionAdmissionReason.STALE
        RoomFailure.NOT_READY, RoomFailure.UNAVAILABLE -> ConnectionAdmissionReason.NOT_READY
        RoomFailure.UNSUPPORTED -> ConnectionAdmissionReason.UNSUPPORTED
        RoomFailure.EXPIRED -> ConnectionAdmissionReason.EXPIRED
        RoomFailure.NOT_AUTHORIZED -> ConnectionAdmissionReason.POLICY
        RoomFailure.OUTCOME_UNKNOWN, RoomFailure.FAILED -> ConnectionAdmissionReason.HANDLER_FAILED
        else -> ConnectionAdmissionReason.POLICY
    }
    fun close() = synchronized(lock) {
        closed = true
        records.values.filter { it.result == null }.forEach {
            complete(it, RoomResult.Rejected(RoomFailure.STALE_ROOM))
            it.admission?.let { req -> runtime?.cancel(req.requestId) }
        }
    }

    /** Confirmed room release retires pending work and detaches the old scope's evaluator. */
    fun resetAfterConfirmedRoomRelease() {
        val evaluator = runtime
        val retired = synchronized(lock) {
            records.values.filter { it.result == null }.map {
                complete(it, RoomResult.Rejected(RoomFailure.STALE_ROOM))
                it.admission
            }.also { runtime = null }
        }
        retired.forEach { request -> request?.let {
            if (evaluator?.settle(it, ConnectionAdmissionOutcomeState.STALE, ConnectionAdmissionReason.STALE) != true)
                evaluator?.cancel(it.requestId)
        } }
    }
}
