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
        val routedPools = mutableListOf<String>()
        val prompts = mutableListOf<String>()
        var forgotten = 0
        var disconnected: RoomDisconnectReason? = null
        val tickets = linkedMapOf<RoomQuestionTicket, RoomQuestionState>()
        var sequence = 0
        val questions = object : RoomQuestionCapability {
            override fun ask(connection: ConnectionRef, prompt: RoomQuestionPrompt): RoomQuestionSubmission {
                val ticket = RoomQuestionTicket(connection, (++sequence).toString())
                prompts += prompt.text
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
            override fun route(connection: ConnectionRef, pool: PoolId): EntryRouteState { calls++; routedPools += pool.value; return route }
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
        f.answer("hi there")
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

    @Test fun `waiting answer switches to another pool and retries immediately`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT)
        f.flow.step()
        assertEquals(listOf("default"), f.routedPools)
        f.answer("2001")
        f.flow.step()
        assertEquals(listOf("default", "2001"), f.routedPools)
    }

    @Test fun `waiting answer with invalid pool name keeps the chosen pool`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT)
        f.flow.step()
        f.answer("bad pool")
        f.flow.step()
        assertEquals(listOf("default", "default"), f.routedPools)
    }

    @Test fun `mid-match room prompt says the match must end first`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT, PoolId("2001"))
        f.route = EntryRouteState.Rejected(RoomFailure.UNAVAILABLE)
        f.flow.step()
        assertTrue(f.prompts.single().contains("2001 号房间正在对局中"))
        assertTrue(f.prompts.single().contains("本局结束后会自动跳转"))
    }

    @Test fun `full room prompt names the room and the full state`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT, PoolId("2001"))
        f.route = EntryRouteState.Rejected(RoomFailure.FULL)
        f.flow.step()
        assertTrue(f.prompts.single().contains("2001 号房间已满"))
    }

    @Test fun `missing pool prompt names the room and invites another number`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT, PoolId("2001"))
        f.route = EntryRouteState.Rejected(RoomFailure.NOT_FOUND)
        f.flow.step()
        assertTrue(f.prompts.single().contains("2001"))
        assertTrue(f.prompts.single().contains("其他房间号"))
    }
}
