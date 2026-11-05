package tserver.headless.official115

import tserver.game.*
import java.time.Clock
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

/**
 * One store per adapter, shared by START/LOBBY/KICK/TEXT. This is a bounded host-input receipt
 * store, NOT a lifecycle ledger. All queue operations synchronize on this store, including drain,
 * invalidation and acknowledgement; identity bindings are removed atomically on receipt eviction.
 *
 * Retention: at most [capacity] admitted receipts plus [rejectionCapacity] admission rejections.
 * QUEUED, DISPATCHED and UNKNOWN are never evicted. Known admitted terminals use FIFO eviction
 * (terminal-transition order), retaining at most [terminalRetention] and making room on admission.
 * The FIRST [rejectionCapacity] admission-rejection receipts are reserved for this store's lifetime;
 * once that reserve is full, every later rejected offer is counted with an explicit receipt gap.
 * No rejection can evict an active/unknown receipt or bypass admission backpressure.
 *
 * DTO identity deduplication lasts as long as its receipt is retained. Equal-but-distinct DTOs are
 * distinct user attempts. Callers must never resubmit old DTOs after terminal-retention expiry.
 * Each retained history has at most four transitions: QUEUED -> DISPATCHED -> UNKNOWN -> result.
 */
class RoomRequestReceiptLedger(
    val capacity: Int = 256,
    val rejectionCapacity: Int = 64,
    val terminalRetention: Int = capacity,
    private val clock: Clock = Clock.systemUTC(),
) {
    init {
        require(capacity > 0)
        require(rejectionCapacity >= 0)
        require(terminalRetention in 1..capacity)
    }

    private data class Entry(
        var receipt: RoomRequestReceipt,
        val admissionRejection: Boolean,
        val forgetIdentity: () -> Unit,
    )

    private val hostId = UUID.randomUUID().toString()
    private var sequence = 0L
    private val entries = linkedMapOf<RoomRequestId, Entry>()
    private val terminals = ArrayDeque<RoomRequestId>()
    private var admittedSize = 0
    private var rejectionSize = 0
    private var acceptedOffers = 0L
    private var rejectedOffers = 0L
    private var receiptGaps = 0L
    private var evictedTerminals = 0L

    @Synchronized
    fun query(id: RoomRequestId): RoomRequestReceipt? = entries[id]?.receipt

    /** Oldest submission first. Both the outer list and individual histories are immutable. */
    @Synchronized
    fun history(): List<RoomRequestReceipt> = Collections.unmodifiableList(entries.values.map { it.receipt })

    @Synchronized
    fun stats(): RoomRequestReceiptStats = RoomRequestReceiptStats(
        retained = entries.size,
        activeOrUnknown = admittedSize - terminals.size,
        retainedTerminal = terminals.size,
        retainedAdmissionRejections = rejectionSize,
        acceptedOffers = acceptedOffers,
        rejectedOffers = rejectedOffers,
        receiptGaps = receiptGaps,
        evictedTerminalReceipts = evictedTerminals,
    )

    /** Caller holds the store monitor. No public untyped request/ack API. */
    internal fun offer(
        kind: RoomRequestKind,
        generation: MatchGeneration,
        actor: RoomActor,
        connection: MessageConnectionRef?,
        rejection: RoomRequestRejection?,
        forgetIdentity: () -> Unit,
    ): RoomRequestOfferResult {
        var reason = rejection
        if (reason == null && admittedSize == capacity) {
            if (terminals.isNotEmpty()) evictOldestTerminal()
            else reason = RoomRequestRejection.RECEIPT_CAPACITY
        }
        if (reason != null) {
            rejectedOffers = rejectedOffers.incrementSaturated()
            if (rejectionSize == rejectionCapacity) {
                receiptGaps = receiptGaps.incrementSaturated()
                return RoomRequestOfferResult.Rejected(reason, null)
            }
        }
        val at = clock.instant()
        // Exhaustion cannot wrap into an old ID, even on an exceptionally long-lived host.
        check(sequence < Long.MAX_VALUE) { "Room request ID space exhausted" }
        val id = RoomRequestId("$hostId:${++sequence}")
        val state = if (reason == null) RoomRequestState.QUEUED else RoomRequestState.REJECTED
        val receipt = RoomRequestReceipt(id, kind, at, generation, actor, connection, state,
            immutableHistory(listOf(RoomRequestTransition(state, at, rejection = reason))))
        entries[id] = Entry(receipt, reason != null, forgetIdentity)
        return if (reason == null) {
            admittedSize++
            acceptedOffers = acceptedOffers.incrementSaturated()
            RoomRequestOfferResult.Accepted(receipt)
        } else {
            rejectionSize++
            RoomRequestOfferResult.Rejected(reason, receipt)
        }
    }

    internal fun duplicate(id: RoomRequestId): RoomRequestOfferResult.Rejected {
        rejectedOffers = rejectedOffers.incrementSaturated()
        return RoomRequestOfferResult.Rejected(RoomRequestRejection.DUPLICATE_REQUEST,
            checkNotNull(entries[id]).receipt, receiptGap = false)
    }

    internal fun dispatch(id: RoomRequestId): Boolean {
        val entry = entries[id] ?: return false
        if (entry.receipt.state != RoomRequestState.QUEUED) return false
        transition(entry, RoomRequestState.DISPATCHED)
        return true
    }

    internal fun complete(id: RoomRequestId, result: RoomRequestResult): RoomRequestReceipt? {
        val entry = entries[id] ?: return null
        val state = entry.receipt.state
        if (state != RoomRequestState.DISPATCHED && state != RoomRequestState.UNKNOWN) return entry.receipt
        if (state == RoomRequestState.UNKNOWN && result is RoomRequestResult.Unknown) return entry.receipt
        val target = when (result) {
            RoomRequestResult.Accepted -> RoomRequestState.ACCEPTED
            is RoomRequestResult.Rejected -> RoomRequestState.REJECTED
            is RoomRequestResult.Unknown -> RoomRequestState.UNKNOWN
        }
        return transition(entry, target, result = result)
    }

    internal fun invalidate(id: RoomRequestId, reason: RoomRequestInvalidation): RoomRequestReceipt? {
        val entry = entries[id] ?: return null
        return when (entry.receipt.state) {
            RoomRequestState.QUEUED -> transition(entry,
                if (reason == RoomRequestInvalidation.CLOSED) RoomRequestState.CANCELLED else RoomRequestState.STALE,
                invalidation = reason)
            RoomRequestState.DISPATCHED -> transition(entry, RoomRequestState.UNKNOWN,
                result = RoomRequestResult.Unknown(if (reason == RoomRequestInvalidation.CLOSED)
                    RoomRequestUnknownReason.CLOSED else RoomRequestUnknownReason.SCOPE_CHANGED),
                invalidation = reason)
            else -> entry.receipt
        }
    }

    private fun transition(
        entry: Entry,
        state: RoomRequestState,
        result: RoomRequestResult? = null,
        invalidation: RoomRequestInvalidation? = null,
    ): RoomRequestReceipt {
        val receipt = entry.receipt.copy(state = state, history = immutableHistory(entry.receipt.history +
            RoomRequestTransition(state, clock.instant(), result = result, invalidation = invalidation)))
        entry.receipt = receipt
        if (state.isTerminal()) {
            check(!entry.admissionRejection)
            terminals.addLast(receipt.id)
            while (terminals.size > terminalRetention) evictOldestTerminal()
        }
        return receipt
    }

    private fun evictOldestTerminal() {
        val entry = checkNotNull(entries.remove(terminals.removeFirst()))
        admittedSize--
        evictedTerminals = evictedTerminals.incrementSaturated()
        entry.forgetIdentity()
    }

    private fun immutableHistory(history: List<RoomRequestTransition>): List<RoomRequestTransition> =
        Collections.unmodifiableList(history.toList())

    private fun Long.incrementSaturated(): Long = if (this == Long.MAX_VALUE) this else this + 1
}

/**
 * Bounded, non-blocking legacy-DTO queue. Keep one instance per kind and share [ledger]. The exact
 * DTO returned by [drain] must be supplied to [complete]; copies cannot acknowledge another input.
 * The adapter must check the [offer] result to reject the CURRENT authenticated connection.
 * No method executes engine work. Invalidation does not claim a dispatched operation was cancelled.
 */
class TrackedRoomRequestQueue<T : Any>(
    val capacity: Int,
    private val kind: RoomRequestKind,
    private val ledger: RoomRequestReceiptLedger,
    private val generation: (T) -> MatchGeneration,
    private val actor: (T) -> RoomActor,
    private val perActorCapacity: Int = capacity,
) {
    init { require(capacity > 0); require(perActorCapacity in 1..capacity) }

    private val pending = ArrayDeque<T>()
    private val identities = IdentityHashMap<T, RoomRequestId>()
    private var closed = false

    val size: Int get() = synchronized(ledger) { pending.size }

    fun offer(request: T, connection: MessageConnectionRef? = null): RoomRequestOfferResult = synchronized(ledger) {
        identities[request]?.let { return@synchronized ledger.duplicate(it) }
        val requestActor = actor(request)
        val rejection = when {
            closed -> RoomRequestRejection.CLOSED
            connection != null && requestActor != RoomActor.Player(connection.player) ->
                RoomRequestRejection.INVALID_CONNECTION
            pending.size == capacity || pending.count { actor(it) == requestActor } >= perActorCapacity ->
                RoomRequestRejection.QUEUE_FULL
            else -> null
        }
        val offered = ledger.offer(kind, generation(request), requestActor, connection, rejection) {
            identities.remove(request)
        }
        offered.receipt?.let { identities[request] = it.id }
        if (offered.accepted) pending.addLast(request)
        offered
    }

    /** Dispatches once; subsequent drains do not return the same retained DTO again. */
    fun drain(): List<T> = synchronized(ledger) {
        val drained = ArrayList<T>(pending.size)
        while (pending.isNotEmpty()) {
            val request = pending.removeFirst()
            val id = identities[request] ?: continue
            if (ledger.dispatch(id)) drained.add(request)
        }
        drained
    }

    fun complete(request: T, result: OperationResult): RoomRequestReceipt? = complete(request, result.toRoomRequestResult())

    fun complete(request: T, result: RoomRequestResult): RoomRequestReceipt? = synchronized(ledger) {
        identities[request]?.let { ledger.complete(it, result) }
    }

    /** null invalidates the entire old scope; otherwise requests for currentGeneration survive. */
    fun invalidateScope(currentGeneration: MatchGeneration? = null): List<RoomRequestReceipt> = synchronized(ledger) {
        invalidate(RoomRequestInvalidation.SCOPE_CHANGED) { currentGeneration == null || it.generation != currentGeneration }
    }

    /** Connection identity, not nickname/slot. Leaves other connections untouched. */
    fun invalidateConnection(connection: MessageConnectionRef): List<RoomRequestReceipt> = synchronized(ledger) {
        invalidate(RoomRequestInvalidation.SCOPE_CHANGED) { it.connection == connection }
    }

    /** Permanently stops admission. Queued -> CANCELLED; dispatched -> UNKNOWN; receipts survive. */
    fun close(): List<RoomRequestReceipt> = synchronized(ledger) {
        closed = true
        invalidate(RoomRequestInvalidation.CLOSED) { true }
    }

    private fun invalidate(
        reason: RoomRequestInvalidation,
        matches: (RoomRequestReceipt) -> Boolean,
    ): List<RoomRequestReceipt> {
        // Snapshot first: making a terminal can evict an older terminal and its identity binding.
        val changed = identities.values.toList().mapNotNull { id ->
            val before = ledger.query(id) ?: return@mapNotNull null
            if (!matches(before) || (before.state != RoomRequestState.QUEUED && before.state != RoomRequestState.DISPATCHED))
                return@mapNotNull null
            ledger.invalidate(id, reason)
        }
        pending.removeIf { request -> identities[request]?.let { ledger.query(it)?.state } != RoomRequestState.QUEUED }
        return changed
    }
}

private fun RoomRequestState.isTerminal(): Boolean = when (this) {
    RoomRequestState.ACCEPTED, RoomRequestState.REJECTED, RoomRequestState.STALE, RoomRequestState.CANCELLED -> true
    RoomRequestState.QUEUED, RoomRequestState.DISPATCHED, RoomRequestState.UNKNOWN -> false
}
