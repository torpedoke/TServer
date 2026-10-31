package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.room.*
import tserver.game.OperationResult
import tserver.room.*
import tserver.runtime.room.entry.*
import java.time.Duration

class EntryFlowComponentTest {
    private val ref = RoomRef(ServerRef(ClusterId("test"), ServerId("server")), RoomInstanceId("entry"))
    private val connection = ConnectionRef(ref, ConnectionId("client"))
    private inner class Fixture(strategy: EntryWaitStrategy, defaultPool: PoolId? = PoolId("default")) {
        var now = 0L
        var live = listOf(connection)
        var route: EntryRouteState = EntryRouteState.Rejected(RoomFailure.FULL)
        var calls = 0
        var forgotten = 0
        var disconnected: RoomDisconnectReason? = null
        val tickets = linkedMapOf<RoomQuestionTicket, RoomQuestionState>()
        var sequence = 0
        val questions = object : RoomQuestionCapability {
            override fun ask(connection: ConnectionRef, prompt: RoomQuestionPrompt): RoomQuestionSubmission {
                val ticket = RoomQuestionTicket(connection, (++sequence).toString())
                tickets[ticket] = RoomQuestionState.Pending
                return RoomQuestionSubmission.Asked(ticket)
            }
            override fun poll(ticket: RoomQuestionTicket): RoomQuestionState = tickets.getValue(ticket)
            override fun withdraw(ticket: RoomQuestionTicket) { tickets.remove(ticket) }
        }
        val connections = object : RoomConnectionCapability {
            override fun connections() = live
            override fun disconnect(connection: ConnectionRef, reason: RoomDisconnectReason): RoomResult<Unit> {
                disconnected = reason
                return RoomResult.Value(Unit)
            }
        }
        val flow = EntryFlowComponent(EntryFlowConfig(defaultPool, strategy, maxWait = Duration.ofSeconds(10)), object : EntryRouting {
            override fun route(connection: ConnectionRef, pool: PoolId): EntryRouteState { calls++; return route }
            override fun state(connection: ConnectionRef) = route
            override fun forget(connection: ConnectionRef) { forgotten++ }
        }) { now }
        init {
            flow.start(object : RoomComponentContext {
                override val room = ref
                override val isAdmissionOpen = true
                override fun <T : Any> publish(key: RoomCapabilityKey<T>, implementation: T) {}
                override fun <T : Any> require(key: RoomCapabilityKey<T>): T = key.contract.cast(
                    if (key == StandardRoomCapabilityContracts.QUESTION) questions else connections)
            })
        }
        fun answer(text: String) { tickets[tickets.keys.last()] = RoomQuestionState.Answered(text) }
    }

    @Test fun `auto retries without replacing unanswered question and refresh creates next question`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT)
        f.flow.step()
        assertEquals(1, f.calls)
        assertEquals(1, f.sequence)
        f.now += Duration.ofSeconds(3).toNanos()
        f.flow.step()
        assertEquals(2, f.calls)
        assertEquals(1, f.sequence)
        f.answer("hi")
        f.flow.step()
        assertEquals(3, f.calls)
        assertEquals(2, f.sequence)
        f.answer("cancel")
        f.flow.step()
        assertEquals(RoomDisconnectReason.CANCELLED, f.disconnected)
    }

    @Test fun `answer then recheck waits for input and unknown never resubmits`() {
        val f = Fixture(EntryWaitStrategy.ANSWER_THEN_RECHECK)
        f.flow.step()
        f.now += Duration.ofSeconds(4).toNanos()
        f.flow.step()
        assertEquals(1, f.calls)
        f.answer("")
        f.flow.step()
        assertEquals(2, f.calls)
        f.route = EntryRouteState.Unknown
        f.answer("cancel")
        f.now += Duration.ofMinutes(1).toNanos()
        f.flow.step()
        assertEquals(2, f.calls)
        assertNull(f.disconnected)
        f.live = emptyList()
        f.flow.step()
        assertEquals(1, f.forgotten)
    }

    @Test fun `selection rejects invalid pools and expires waiting connections`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT, null)
        f.flow.step()
        f.answer("bad pool")
        f.flow.step()
        assertEquals(0, f.calls)
        assertEquals(2, f.sequence)
        f.answer("default")
        f.flow.step()
        assertEquals(1, f.calls)
        f.now += Duration.ofSeconds(11).toNanos()
        f.flow.step()
        assertEquals(RoomDisconnectReason.EXPIRED, f.disconnected)
    }
}
