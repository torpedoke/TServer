package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class TrackedRoomRequestQueueTest {
    private val first = MatchGeneration(1)
    private val second = MatchGeneration(2)
    private val player = PlayerId("player-connection-1")
    private val session = SessionId("room")
    private val connection = MessageConnectionRef(session, "adapter-instance", player)

    private fun start(generation: MatchGeneration = first) = ControllerStartRequest(player, generation)
    private fun queue(ledger: RoomRequestReceiptLedger, capacity: Int = 4) =
        TrackedRoomRequestQueue<ControllerStartRequest>(capacity, RoomRequestKind.START, ledger,
            { it.generation }, { RoomActor.Player(it.actor) })

    @Test fun uncertainStartAfterGenerationAdvanceKeepsDispatchedReceiptUnknown() {
        val ledger = RoomRequestReceiptLedger()
        val queue = queue(ledger)
        val request = start()
        val id = queue.offer(request).receipt!!.id
        queue.drain()
        queue.invalidateScope(second)
        assertEquals(RoomRequestState.UNKNOWN, ledger.query(id)!!.state)
        val unknown = OperationResult.Rejected(RejectReason.LOAD_FAILED, OperationRejectionDetail(
            OperationFailureCode.START_EXECUTION_UNCERTAIN, "start-lifecycle"))
        queue.complete(request, unknown.toRoomRequestResult())
        assertEquals(RoomRequestState.UNKNOWN, ledger.query(id)!!.state)
        assertTrue(ledger.query(id)!!.result is RoomRequestResult.Unknown)
        assertTrue(ledger.query(id)!!.history.none { it.state == RoomRequestState.REJECTED })
    }

    @Test
    fun `queue overflow has queryable rejected receipt and exhausted reserve reports gap`() {
        val ledger = RoomRequestReceiptLedger(capacity = 4, rejectionCapacity = 1)
        val queue = queue(ledger, capacity = 1)
        val admitted = queue.offer(start()).receipt!!
        val rejected = queue.offer(start()) as RoomRequestOfferResult.Rejected
        assertEquals(RoomRequestRejection.QUEUE_FULL, rejected.reason)
        assertFalse(rejected.accepted)
        assertFalse(rejected.receiptGap)
        assertEquals(RoomRequestState.REJECTED, rejected.receipt!!.state)
        assertEquals(rejected.receipt, ledger.query(rejected.receipt!!.id))
        val gap = queue.offer(start()) as RoomRequestOfferResult.Rejected
        assertEquals(RoomRequestRejection.QUEUE_FULL, gap.reason)
        assertTrue(gap.receiptGap)
        assertNull(gap.receipt)
        assertEquals(1, queue.size)
        assertEquals(RoomRequestState.QUEUED, ledger.query(admitted.id)!!.state)
        assertEquals(2, ledger.history().size)
        assertEquals(2L, ledger.stats().rejectedOffers)
        assertEquals(1L, ledger.stats().receiptGaps)
    }

    @Test
    fun `receipt capacity blocks all queues without evicting active or unknown`() {
        val ledger = RoomRequestReceiptLedger(capacity = 2, rejectionCapacity = 1)
        val queue = queue(ledger)
        val unknown = start()
        val unknownId = queue.offer(unknown).receipt!!.id
        queue.drain()
        queue.invalidateScope()
        val active = queue.offer(start(second)).receipt!!
        val other = queue(ledger)
        val rejected = other.offer(start()) as RoomRequestOfferResult.Rejected
        assertEquals(RoomRequestRejection.RECEIPT_CAPACITY, rejected.reason)
        repeat(100) { assertFalse(other.offer(start()).accepted) }
        assertEquals(RoomRequestState.UNKNOWN, ledger.query(unknownId)!!.state)
        assertEquals(RoomRequestState.QUEUED, ledger.query(active.id)!!.state)
        assertEquals(3, ledger.history().size)
        assertEquals(2, ledger.stats().activeOrUnknown)
        assertEquals(100L, ledger.stats().receiptGaps)
        assertEquals(0, other.size)
    }

    @Test
    fun `scope invalidation distinguishes queued stale from dispatched unknown`() {
        val ledger = RoomRequestReceiptLedger()
        val queue = queue(ledger)
        val dispatched = start()
        val dispatchedId = queue.offer(dispatched).receipt!!.id
        assertSame(dispatched, queue.drain().single())
        val queuedId = queue.offer(start()).receipt!!.id
        val current = start(second)
        val currentId = queue.offer(current).receipt!!.id
        assertEquals(2, queue.invalidateScope(second).size)
        assertEquals(RoomRequestState.UNKNOWN, ledger.query(dispatchedId)!!.state)
        assertEquals(RoomRequestState.STALE, ledger.query(queuedId)!!.state)
        assertEquals(RoomRequestState.QUEUED, ledger.query(currentId)!!.state)
        assertSame(current, queue.drain().single())
        assertTrue(queue.drain().isEmpty())
    }

    @Test
    fun `close cancels queued but cannot cancel dispatched and never drops receipts`() {
        val ledger = RoomRequestReceiptLedger()
        val queue = queue(ledger)
        val dispatched = start()
        val dispatchedId = queue.offer(dispatched).receipt!!.id
        queue.drain()
        val pendingId = queue.offer(start()).receipt!!.id
        assertEquals(2, queue.close().size)
        assertEquals(RoomRequestState.UNKNOWN, ledger.query(dispatchedId)!!.state)
        assertEquals(RoomRequestResult.Unknown(RoomRequestUnknownReason.CLOSED), ledger.query(dispatchedId)!!.result)
        assertEquals(RoomRequestState.CANCELLED, ledger.query(pendingId)!!.state)
        assertTrue(queue.close().isEmpty())
        assertTrue(queue.drain().isEmpty())
        val rejected = queue.offer(start()) as RoomRequestOfferResult.Rejected
        assertEquals(RoomRequestRejection.CLOSED, rejected.reason)
        assertEquals(3, ledger.history().size)
    }

    @Test
    fun `unknown reconciles same id and fixed submittedAt without rewriting history`() {
        val clock = MutableClock(Instant.parse("2026-11-02T12:00:00Z"))
        val ledger = RoomRequestReceiptLedger(clock = clock)
        val queue = queue(ledger)
        val request = start()
        val offered = queue.offer(request, connection).receipt!!
        clock.advance()
        queue.drain()
        clock.advance()
        queue.invalidateScope()
        val unknown = ledger.query(offered.id)!!
        repeat(20) {
            queue.close()
            queue.complete(request, RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN))
        }
        assertEquals(3, ledger.query(offered.id)!!.history.size)
        clock.advance()
        val reconciled = queue.complete(request, OperationResult.Accepted)!!
        assertEquals(offered.id, reconciled.id)
        assertEquals(offered.submittedAt, reconciled.submittedAt)
        assertEquals(first, reconciled.generation)
        assertEquals(RoomActor.Player(player), reconciled.actor)
        assertEquals(connection, reconciled.connection)
        assertEquals(RoomRequestResult.Accepted, reconciled.result)
        assertEquals(listOf(RoomRequestState.QUEUED, RoomRequestState.DISPATCHED,
            RoomRequestState.UNKNOWN, RoomRequestState.ACCEPTED), reconciled.history.map { it.state })
        assertEquals(RoomRequestState.UNKNOWN, unknown.state)
        assertEquals(3, unknown.history.size)
        assertEquals(4, reconciled.history.map { it.at }.distinct().size)
        // Duplicate/conflicting results cannot rewrite an already known terminal.
        assertEquals(reconciled, queue.complete(request, OperationResult.Rejected(RejectReason.INVALID_STATE)))
    }

    @Test
    fun `identity binding prevents duplicate dispatch and copy acknowledgements`() {
        val ledger = RoomRequestReceiptLedger()
        val queue = queue(ledger)
        val request = start()
        val originalId = queue.offer(request).receipt!!.id
        assertEquals(RoomRequestRejection.DUPLICATE_REQUEST,
            (queue.offer(request) as RoomRequestOfferResult.Rejected).reason)
        assertEquals(RoomRequestState.QUEUED, queue.complete(request, OperationResult.Accepted)!!.state)
        assertNull(queue.complete(request.copy(), OperationResult.Accepted))
        val equalButDistinct = request.copy()
        val distinctId = queue.offer(equalButDistinct).receipt!!.id
        assertNotEquals(originalId, distinctId)
        assertEquals(2, queue.drain().size)
        assertTrue(queue.drain().isEmpty())
        queue.invalidateScope()
        assertFalse(queue.offer(request).accepted)
        assertTrue(queue.drain().isEmpty())
        queue.complete(request, OperationResult.Rejected(RejectReason.NOT_AUTHORIZED))
        assertFalse(queue.offer(request).accepted)
        assertEquals(RoomRequestState.UNKNOWN, ledger.query(distinctId)!!.state)
        assertEquals(RoomRequestResult.Rejected(RejectReason.NOT_AUTHORIZED), ledger.query(originalId)!!.result)
    }

    @Test
    fun `terminal retention is bounded and frees capacity without touching unresolved receipts`() {
        val ledger = RoomRequestReceiptLedger(capacity = 3, rejectionCapacity = 1, terminalRetention = 1)
        val queue = queue(ledger)
        val unknownId = queue.offer(start()).receipt!!.id
        queue.drain()
        queue.invalidateScope()
        var previous: RoomRequestId? = null
        repeat(100) {
            val request = start(second)
            val id = queue.offer(request).receipt!!.id
            queue.drain()
            queue.complete(request, OperationResult.Accepted)
            previous?.let { old -> assertNull(ledger.query(old)) }
            previous = id
            assertEquals(2, ledger.history().size)
            assertEquals(1, ledger.stats().retainedTerminal)
            assertEquals(RoomRequestState.UNKNOWN, ledger.query(unknownId)!!.state)
        }
        assertEquals(99L, ledger.stats().evictedTerminalReceipts)
        assertEquals(1, ledger.stats().activeOrUnknown)
    }

    @Test
    fun `admission evicts oldest known terminal only when admitted capacity is full`() {
        val ledger = RoomRequestReceiptLedger(capacity = 2)
        val queue = queue(ledger)
        val request = start()
        val oldest = queue.offer(request).receipt!!.id
        queue.drain()
        queue.complete(request, OperationResult.Accepted)
        val pending = queue.offer(start()).receipt!!.id
        assertTrue(queue.offer(start()).accepted)
        assertNull(ledger.query(oldest))
        assertEquals(RoomRequestState.QUEUED, ledger.query(pending)!!.state)
        assertEquals(2, ledger.stats().activeOrUnknown)
        assertEquals(1L, ledger.stats().evictedTerminalReceipts)
    }

    @Test
    fun `four typed queues share host ids and text acknowledgement is type safe`() {
        val ledger = RoomRequestReceiptLedger()
        val starts = queue(ledger)
        val lobby = TrackedRoomRequestQueue<LobbyRequest>(2, RoomRequestKind.LOBBY, ledger, { it.generation }, { it.actor })
        val kicks = TrackedRoomRequestQueue<PlayerKickRequest>(2, RoomRequestKind.KICK, ledger, { it.generation }, { it.actor })
        val texts = TrackedRoomRequestQueue<PlayerTextCommand>(2, RoomRequestKind.TEXT, ledger,
            { it.generation }, { RoomActor.Player(it.player) })
        val text = PlayerTextCommand(player, session, first, "invalid command")
        starts.offer(start(), connection)
        lobby.offer(LobbyRequest(RoomActor.Player(player), first, LobbyAction.AddAi), connection)
        kicks.offer(PlayerKickRequest(RoomActor.Player(player), session, first, PlayerId("target")), connection)
        texts.offer(text, connection)
        val receipts = ledger.history()
        assertEquals(RoomRequestKind.entries.toList(), receipts.map { it.kind })
        assertEquals(4, receipts.map { it.id }.distinct().size)
        assertEquals(1, receipts.map { it.id.value.substringBefore(':') }.distinct().size)
        texts.drain()
        texts.complete(text, RoomRequestResult.Rejected(RejectReason.INVALID_ARGUMENT))
        assertEquals(RoomRequestResult.Rejected(RejectReason.INVALID_ARGUMENT), ledger.history().last().result)
        assertEquals(4, ledger.history().size)
    }

    @Test
    fun `connection invalidation is targeted and mismatched actor is rejected`() {
        val ledger = RoomRequestReceiptLedger()
        val queue = queue(ledger)
        val firstId = queue.offer(start(), connection).receipt!!.id
        val otherPlayer = PlayerId("reconnected-player")
        val otherConnection = connection.copy(player = otherPlayer)
        val other = ControllerStartRequest(otherPlayer, first)
        val otherId = queue.offer(other, otherConnection).receipt!!.id
        val rejected = queue.offer(start(), otherConnection) as RoomRequestOfferResult.Rejected
        assertEquals(RoomRequestRejection.INVALID_CONNECTION, rejected.reason)
        queue.invalidateConnection(connection)
        assertEquals(RoomRequestState.STALE, ledger.query(firstId)!!.state)
        assertEquals(RoomRequestState.QUEUED, ledger.query(otherId)!!.state)
        assertSame(other, queue.drain().single())
    }

    @Test
    fun `public snapshots cannot mutate retained state`() {
        val ledger = RoomRequestReceiptLedger()
        val queue = queue(ledger)
        val receipt = queue.offer(start()).receipt!!
        assertThrows(UnsupportedOperationException::class.java) {
            (receipt.history as MutableList<RoomRequestTransition>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (ledger.history() as MutableList<RoomRequestReceipt>).clear()
        }
        assertEquals(1, ledger.query(receipt.id)!!.history.size)
    }

    @Test
    fun `concurrent duplicate offers and drains dispatch one object at most once`() {
        val ledger = RoomRequestReceiptLedger()
        val queue = queue(ledger)
        val request = start()
        val executor = Executors.newFixedThreadPool(8)
        try {
            val offers = executor.invokeAll(List(64) { Callable { queue.offer(request) } }).map { it.get() }
            assertEquals(1, offers.count { it.accepted })
            val drains = executor.invokeAll(List(64) { Callable { queue.drain() } }).flatMap { it.get() }
            assertEquals(1, drains.size)
            assertSame(request, drains.single())
            assertEquals(RoomRequestState.DISPATCHED, ledger.history().single().state)
        } finally { executor.shutdownNow() }
    }

    @Test
    fun `invalid capacity cannot create an unbounded or unusable store`() {
        assertThrows(IllegalArgumentException::class.java) { RoomRequestReceiptLedger(capacity = 0) }
        assertThrows(IllegalArgumentException::class.java) { RoomRequestReceiptLedger(rejectionCapacity = -1) }
        assertThrows(IllegalArgumentException::class.java) { RoomRequestReceiptLedger(capacity = 1, terminalRetention = 2) }
        assertThrows(IllegalArgumentException::class.java) { queue(RoomRequestReceiptLedger(), capacity = 0) }
    }

    @Test
    fun `legacy invalid state cannot discard possibly executed work but trusted result can reconcile`() {
        val ledger = RoomRequestReceiptLedger(capacity = 1, rejectionCapacity = 1)
        val queue = queue(ledger)
        val request = start()
        val id = queue.offer(request).receipt!!.id
        queue.drain()
        val uncertain = queue.complete(request, OperationResult.Rejected(RejectReason.INVALID_STATE))!!
        assertEquals(RoomRequestState.UNKNOWN, uncertain.state)
        assertEquals(RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN), uncertain.result)
        assertFalse(queue.offer(start()).accepted)
        assertEquals(1, ledger.stats().activeOrUnknown)
        val definitive = queue.complete(request, RoomRequestResult.Rejected(RejectReason.INVALID_STATE))!!
        assertEquals(id, definitive.id)
        assertEquals(RoomRequestState.REJECTED, definitive.state)
        assertEquals(listOf(RoomRequestState.QUEUED, RoomRequestState.DISPATCHED,
            RoomRequestState.UNKNOWN, RoomRequestState.REJECTED), definitive.history.map { it.state })
        assertEquals(0, ledger.stats().activeOrUnknown)
        assertTrue(queue.offer(start()).accepted)
    }

    @Test
    fun `per actor queue capacity records rejection without starving another actor`() {
        val ledger = RoomRequestReceiptLedger()
        val queue = TrackedRoomRequestQueue<ControllerStartRequest>(4, RoomRequestKind.START, ledger,
            { it.generation }, { RoomActor.Player(it.actor) }, perActorCapacity = 1)
        assertTrue(queue.offer(start()).accepted)
        val rejected = queue.offer(start()) as RoomRequestOfferResult.Rejected
        assertEquals(RoomRequestRejection.QUEUE_FULL, rejected.reason)
        assertEquals(RoomRequestState.REJECTED, ledger.query(rejected.receipt!!.id)!!.state)
        assertTrue(queue.offer(ControllerStartRequest(PlayerId("other"), first)).accepted)
        assertEquals(2, queue.drain().size)
        assertTrue(queue.offer(start()).accepted)
    }

    private class MutableClock(private var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now
        fun advance() { now = now.plusSeconds(1) }
    }
}
