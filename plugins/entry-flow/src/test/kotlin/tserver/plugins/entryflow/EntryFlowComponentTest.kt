package tserver.plugins.entryflow

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.io.IoFailure
import tserver.api.io.IoResult
import tserver.api.io.IoValue
import tserver.api.room.*
import tserver.room.*
import java.time.Duration

class EntryFlowComponentTest {
    private val ref = RoomRef(ServerRef(ClusterId("test"), ServerId("server")), RoomInstanceId("entry"))
    private val connection = ConnectionRef(ref, ConnectionId("client"))
    private inner class Fixture(strategy: EntryWaitStrategy, defaultPool: PoolId? = PoolId("default"), ready: Boolean = true) {
        var now = 0L
        var live = listOf(connection)
        var route: RoomEntryRouteState = RoomEntryRouteState.Rejected(RoomFailure.FULL)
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
        val routing = object : RoomEntryRoutingCapability {
            override fun route(connection: ConnectionRef, pool: PoolId): RoomEntryRouteState { calls++; routedPools += pool.value; return route }
            override fun state(connection: ConnectionRef) = route
            override fun forget(connection: ConnectionRef) { forgotten++ }
        }
        val flow = EntryFlowComponent { now }.also {
            if (ready) {
                val settings = "routePool=${defaultPool?.value.orEmpty()}\nentryStrategy=$strategy"
                it.configurationLoaded(IoResult.Completed(IoValue.Array(listOf(IoValue.Bytes(settings.toByteArray())))))
            }
        }
        init {
            flow.start(object : RoomComponentContext {
                override val room = ref
                override val isAdmissionOpen = true
                override fun <T : Any> publish(key: RoomCapabilityKey<T>, implementation: T) {}
                override fun <T : Any> require(key: RoomCapabilityKey<T>): T = key.contract.cast(
                    when (key) {
                        StandardRoomCapabilityContracts.QUESTION -> questions
                        StandardRoomCapabilityContracts.CONNECTION -> connections
                        StandardRoomCapabilityContracts.ENTRY_ROUTING -> routing
                        else -> error("Unexpected capability: $key")
                    })
            })
        }
        fun answer(text: String) { tickets[tickets.keys.last()] = RoomQuestionState.Answered(text) }
    }

    @Test fun `pending configuration never prompts or routes and completion enables selection`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT, ready = false)
        repeat(2) { f.flow.step() }
        assertEquals(0, f.calls)
        assertTrue(f.prompts.isEmpty())
        f.flow.configurationLoaded(IoResult.Completed(IoValue.Array(emptyList())))
        f.flow.step()
        assertEquals(1, f.sequence)
        assertEquals(0, f.calls)
    }

    @Test fun `failed and unknown configuration reads fail the critical component without routing`() {
        assertTrue(EntryFlowComponent.DEFINITION.admissionCritical)
        for (result in listOf(IoResult.OutcomeUnknown(1), IoResult.Failed(IoFailure.EXECUTION_FAILED),
            IoResult.CancelledBeforeStart)) {
            val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT, ready = false)
            f.flow.configurationLoaded(result)
            assertThrows(IllegalStateException::class.java) { f.flow.step() }
            assertEquals(0, f.calls)
            assertTrue(f.prompts.isEmpty())
        }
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
        f.route = RoomEntryRouteState.Unknown
        f.answer("cancel")
        f.now += Duration.ofMinutes(31).toNanos()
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
        f.now += Duration.ofMinutes(31).toNanos()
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
        f.route = RoomEntryRouteState.Rejected(RoomFailure.UNAVAILABLE)
        f.flow.step()
        assertTrue(f.prompts.single().contains("2001 号房间正在对局中"))
        assertTrue(f.prompts.single().contains("本局结束后会自动跳转"))
    }

    @Test fun `full room prompt names the room and the full state`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT, PoolId("2001"))
        f.route = RoomEntryRouteState.Rejected(RoomFailure.FULL)
        f.flow.step()
        assertTrue(f.prompts.single().contains("2001 号房间已满"))
    }

    @Test fun `missing pool prompt names the room and invites another number`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT, PoolId("2001"))
        f.route = RoomEntryRouteState.Rejected(RoomFailure.NOT_FOUND)
        f.flow.step()
        assertTrue(f.prompts.single().contains("2001"))
        assertTrue(f.prompts.single().contains("其他房间号"))
    }

    @Test fun `close uses cleanup leases to withdraw the prompt and release routing state`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT)
        f.flow.step()
        var releases = 0
        val cleanupRouting = object : RoomEntryRoutingCapability by f.routing {
            override fun forget(connection: ConnectionRef) { releases++ }
        }
        f.flow.close(object : RoomCleanupContext {
            override val room = ref
            override fun <T : Any> require(key: RoomCapabilityKey<T>): T = key.contract.cast(when (key) {
                StandardRoomCapabilityContracts.QUESTION -> f.questions
                StandardRoomCapabilityContracts.ENTRY_ROUTING -> cleanupRouting
                else -> error("Unexpected cleanup capability: $key")
            })
        })
        assertTrue(f.tickets.isEmpty())
        assertEquals(1, releases)
        assertEquals(0, f.forgotten)
    }

    @Test fun `submitted redirect ends selection and never submits a second transfer`() {
        val f = Fixture(EntryWaitStrategy.AUTO_REDIRECT)
        f.flow.step()
        f.route = RoomEntryRouteState.Redirected
        f.flow.step()
        f.now += Duration.ofMinutes(31).toNanos()
        f.route = RoomEntryRouteState.Idle
        f.flow.step()
        assertEquals(1, f.calls)
        assertNull(f.disconnected)
    }
}
