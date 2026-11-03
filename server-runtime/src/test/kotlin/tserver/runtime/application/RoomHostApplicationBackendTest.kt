package tserver.runtime.application

import java.time.Duration
import java.time.Clock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.application.ApplicationProblemKind
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.OperationFailure
import tserver.api.application.OperationState
import tserver.api.application.OperationSubmission
import tserver.api.application.RoomContext
import tserver.api.application.RoomPlayer
import tserver.api.application.RoomSnapshot
import tserver.api.application.RoomState
import tserver.api.application.ServerAction
import tserver.game.MatchGeneration
import tserver.game.EnginePhase
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.OperationResult.Accepted
import tserver.game.OperationResult.Rejected
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.game.RejectReason
import tserver.game.SessionId
import tserver.runtime.SessionEndFailure
import tserver.runtime.SessionEndOperation
import tserver.runtime.SessionEndReason
import tserver.runtime.SessionEndRequest
import tserver.runtime.SessionEndState
import tserver.runtime.SessionEndTarget
import tserver.runtime.application.ApplicationOperations
import tserver.runtime.application.BackendExecution
import tserver.runtime.application.BackendResult

class RoomHostApplicationBackendTest {
    @Test
    fun `closed host publishes no room and stays ready`() {
        val fixture = Fixture()
        fixture.backend.markReady()
        val snapshot = fixture.backend.snapshot()
        assertEquals(ApplicationState.READY, snapshot.state)
        assertNull(snapshot.room)
        assertEquals(HostContext(fixture.applicationId, fixture.host.revision), snapshot.context)
        assertNull(snapshot.problem)
    }

    @Test
    fun `open and close report completion and expose the cached room`() {
        val fixture = Fixture()
        fixture.backend.markReady()
        val opened = fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        assertEquals(OperationState.COMPLETED, opened.state)
        val room = requireNotNull(fixture.backend.snapshot().room)
        assertEquals(RoomState.LOBBY, room.state)
        assertEquals(listOf("p1"), room.players.map { it.playerId })

        val closed = fixture.execute(ServerAction.CloseRoom(fixture.backend.hostContext()))
        assertEquals(OperationState.COMPLETED, closed.state)
        assertNull(fixture.backend.snapshot().room)
        assertEquals(1, fixture.room.openCount)
        assertEquals(1, fixture.room.closeCount)
    }

    @Test
    fun `single room identity survives generation change but not recreation`() {
        val fixture = Fixture()
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        val initial = fixture.backend.snapshot().roomStates.single().ref
        fixture.room.cached = RoomSnapshot(RoomContext("session-1", 2), RoomState.LOBBY, emptyList())
        assertEquals(initial, fixture.backend.snapshot().roomStates.single().ref)
        fixture.execute(ServerAction.CloseRoom(fixture.backend.hostContext()))
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        assertTrue(initial != fixture.backend.snapshot().roomStates.single().ref)
    }

    @Test
    fun `stale host context is rejected before touching the room`() {
        val fixture = Fixture()
        val stale = HostContext(fixture.applicationId, fixture.host.revision + 1)
        val result = fixture.execute(ServerAction.OpenRoom(stale))
        assertEquals(OperationState.FAILED, result.state)
        assertEquals(OperationFailure.STALE_CONTEXT, result.failure)
        assertEquals(0, fixture.room.openCount)
    }

    @Test
    fun `failed open keeps a safe room-open problem and no room`() {
        val fixture = Fixture()
        fixture.room.openResult = Rejected(RejectReason.OPEN_FAILED)
        val result = fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        assertEquals(OperationState.FAILED, result.state)
        assertEquals(OperationFailure.EXECUTION_FAILED, result.failure)
        val snapshot = fixture.backend.snapshot()
        assertNull(snapshot.room)
        assertEquals(ApplicationProblemKind.ROOM_OPEN, snapshot.problem?.kind)
        assertTrue(snapshot.problem?.message.orEmpty().isNotBlank())
    }

    @Test
    fun `failed open with unconfirmed cleanup reports cleanup instead of room-open`() {
        val fixture = Fixture()
        fixture.room.openResult = Rejected(RejectReason.OPEN_FAILED)
        // RoomHost 会尝试释放刚创建但开放失败的实例；这里模拟释放无法确认。
        fixture.room.closeConfirmed = false

        val result = fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        assertEquals(OperationState.FAILED, result.state)
        assertEquals(OperationFailure.EXECUTION_FAILED, result.failure)
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)

        val snapshot = fixture.backend.snapshot()
        assertEquals(ApplicationProblemKind.ROOM_CLEANUP, snapshot.problem?.kind)
        assertEquals(RoomState.CLEANUP_FAILED, snapshot.room?.state)
        assertTrue(snapshot.problem?.message.orEmpty().isNotBlank())
    }

    @Test
    fun `failed close keeps the room with an explicit cleanup state`() {
        val fixture = Fixture()
        fixture.room.closeResult = Rejected(RejectReason.RELEASE_FAILED)
        fixture.room.closeConfirmed = false
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))

        val result = fixture.execute(ServerAction.CloseRoom(fixture.backend.hostContext()))
        assertEquals(OperationState.FAILED, result.state)
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)
        val snapshot = fixture.backend.snapshot()
        assertEquals(RoomState.CLEANUP_FAILED, snapshot.room?.state)
        assertEquals(ApplicationProblemKind.ROOM_CLEANUP, snapshot.problem?.kind)
    }

    @Test
    fun `cleanup failure keeps the fallback room context instead of hiding it`() {
        val fixture = Fixture()
        // 构造时的兜底快照：只有会话/代次，没有名册，也不代表引擎已加载。
        fixture.room.cached = pendingRoomSnapshot("session-0", 0)
        fixture.room.closeResult = Rejected(RejectReason.RELEASE_FAILED)
        fixture.room.closeConfirmed = false
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))

        assertEquals(OperationState.FAILED,
            fixture.execute(ServerAction.CloseRoom(fixture.backend.hostContext())).state)
        val snapshot = fixture.backend.snapshot()
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)
        assertEquals(RoomState.CLEANUP_FAILED, snapshot.room?.state)
        assertEquals(RoomContext("session-0", 0), snapshot.room?.context)
        assertEquals(ApplicationProblemKind.ROOM_CLEANUP, snapshot.problem?.kind)
    }

    @Test
    fun `snapshot only works on the orchestrator thread`() {
        val fixture = Fixture()
        val outcome = CompletableFuture<Throwable?>()
        Thread({
            outcome.complete(runCatching { fixture.backend.snapshot() }.exceptionOrNull())
        }, "non-owner-snapshot").start()
        val error = outcome.get(5, TimeUnit.SECONDS)
        assertTrue(error is IllegalStateException, "其他线程读取应失败，实际：$error")
    }

    @Test
    fun `return to lobby waits for the same lifecycle operation to complete`() {
        val fixture = Fixture()
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        val room = requireNotNull(fixture.backend.snapshot().room)
        fixture.room.endOperation = endOperation(id = 7, state = SessionEndState.PENDING)
        fixture.room.pollResult = endOperation(id = 7, state = SessionEndState.PENDING)

        val pending = fixture.executeRaw(ServerAction.ReturnToLobby(
            fixture.backend.hostContext(), room.context, delaySeconds = 3))
        assertTrue(pending is BackendExecution.Pending)
        assertEquals(listOf(3), fixture.room.returnDelays)
        val poll = (pending as BackendExecution.Pending).operation
        assertNull(poll.poll())

        fixture.room.pollResult = endOperation(id = 7, state = SessionEndState.COMPLETED)
        assertEquals(OperationState.COMPLETED, poll.poll()?.state)
    }

    @Test
    fun `return to lobby whose operation id was replaced is unknown and not resent`() {
        val fixture = Fixture()
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        val room = requireNotNull(fixture.backend.snapshot().room)
        fixture.room.endOperation = endOperation(id = 7, state = SessionEndState.PENDING)

        val pending = fixture.executeRaw(ServerAction.ReturnToLobby(fixture.backend.hostContext(), room.context))
        // 关房等新的结束操作替换了编号：旧操作只能记为结果未知。
        fixture.room.pollResult = endOperation(id = 8, state = SessionEndState.COMPLETED)
        val result = (pending as BackendExecution.Pending).operation.poll()
        assertEquals(OperationState.UNKNOWN, result?.state)
        assertEquals(OperationFailure.OUTCOME_UNKNOWN, result?.failure)
        assertEquals(1, fixture.room.returnDelays.size)
    }

    @Test
    fun `accepted return to lobby without a lifecycle id is unknown instead of failed`() {
        val fixture = Fixture()
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        val room = requireNotNull(fixture.backend.snapshot().room)
        // 已受理但拿不到结束操作编号：不能断言失败，只能记为结果未确认。
        fixture.room.endOperation = null

        val execution = fixture.executeRaw(
            ServerAction.ReturnToLobby(fixture.backend.hostContext(), room.context))
        assertTrue(execution is BackendExecution.Finished)
        val result = (execution as BackendExecution.Finished).result
        assertEquals(OperationState.UNKNOWN, result.state)
        assertEquals(OperationFailure.OUTCOME_UNKNOWN, result.failure)
        assertEquals(1, fixture.room.returnDelays.size)
    }

    @Test
    fun `return to lobby refreshes the room context for later actions in the same batch`() {
        val fixture = Fixture()
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        val before = requireNotNull(fixture.backend.snapshot().room)
        fixture.room.endOperation = endOperation(id = 7, state = SessionEndState.PENDING)
        fixture.room.pollResult = endOperation(id = 7, state = SessionEndState.PENDING)

        val pending = fixture.executeRaw(ServerAction.ReturnToLobby(
            fixture.backend.hostContext(), before.context)) as BackendExecution.Pending
        // 房间确认返厅后推进代次并刷新缓存（真实实现由 refreshRoomSnapshot 完成）。
        fixture.room.cached = RoomSnapshot(RoomContext("session-1", 2), RoomState.LOBBY, before.players)
        fixture.room.pollResult = endOperation(id = 7, state = SessionEndState.COMPLETED)
        assertEquals(OperationState.COMPLETED, pending.operation.poll()?.state)

        // 同一批次里的后续操作必须看到新代次，而不是旧 generation。
        assertEquals(RoomContext("session-1", 2), fixture.backend.snapshot().room?.context)
        val next = fixture.executeRaw(ServerAction.ReturnToLobby(
            fixture.backend.hostContext(), RoomContext("session-1", 2)))
        assertTrue(next is BackendExecution.Pending)
    }

    @Test
    fun `return to lobby with a stale room context is rejected`() {
        val fixture = Fixture()
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        val stale = RoomContext("other-session", 9)
        val result = fixture.execute(ServerAction.ReturnToLobby(fixture.backend.hostContext(), stale))
        assertEquals(OperationState.FAILED, result.state)
        assertEquals(OperationFailure.STALE_CONTEXT, result.failure)
        assertTrue(fixture.room.returnDelays.isEmpty())
    }

    @Test
    fun `failed return to lobby reports a safe failure`() {
        val fixture = Fixture()
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        val room = requireNotNull(fixture.backend.snapshot().room)
        fixture.room.returnResult = Rejected(RejectReason.INVALID_STATE)
        val result = fixture.execute(ServerAction.ReturnToLobby(fixture.backend.hostContext(), room.context))
        assertEquals(OperationState.FAILED, result.state)
        assertEquals(OperationFailure.STALE_CONTEXT, result.failure)
    }

    @Test
    fun `uncertain return rejection remains unknown in management`() {
        val fixture = Fixture()
        fixture.execute(ServerAction.OpenRoom(fixture.backend.hostContext()))
        val room = requireNotNull(fixture.backend.snapshot().room)
        fixture.room.returnResult = Rejected(RejectReason.INVALID_STATE)
        fixture.room.endOperation = endOperation(99, SessionEndState.FAILED).copy(uncertain = true)
        val result = fixture.execute(ServerAction.ReturnToLobby(fixture.backend.hostContext(), room.context))
        assertEquals(OperationState.UNKNOWN, result.state)
        assertEquals(OperationFailure.OUTCOME_UNKNOWN, result.failure)
    }

    @Test
    fun `published snapshot is served without sampling the room again`() {
        val fixture = Fixture()
        fixture.backend.markReady()
        val operations = ApplicationOperations(
            backend = fixture.backend,
            retention = Duration.ofMinutes(10),
            executionTimeout = Duration.ofSeconds(30),
            clock = Clock.systemUTC(),
            nanoTime = System::nanoTime,
        )
        val owner = operations.owner("tserver-admin", setOf("server.read", "room.manage"))
        try {
            val published = operations.publish()
            assertNull(published.room)
            val request = owner.request(
                principal(),
                tserver.api.web.WebAccess.Permission("room.manage"),
                { true },
            )
            val submission = request.submit("key-1", ServerAction.OpenRoom(published.context))
            assertTrue(submission is OperationSubmission.Accepted)
            assertEquals(1, operations.drain())
            val after = operations.publish()
            // 创建实例与进入 OPEN 各推进一次 revision。
            assertEquals(2, after.context.revision)
            assertEquals(ApplicationState.READY, after.state)
            val lookup = request.operation((submission as OperationSubmission.Accepted).id)
            assertEquals(OperationState.COMPLETED,
                (lookup as tserver.api.application.OperationLookup.Found).operation.state)
        } finally {
            owner.close()
            operations.close()
        }
    }

    @Test
    fun `roster from another generation is not relabelled to the report context`() {
        val sample = sampleSnapshot(session = "session-1", generation = 1)

        // 同一会话/代次：名册与报告上下文一致，正常保留。
        val same = sample.toRoomSnapshot(RoomContext("session-1", 1), EnginePhase.LOBBY)
        assertEquals(RoomContext("session-1", 1), same.context)
        assertEquals(listOf("p1"), same.players.map { it.playerId })

        // 生命周期报告已推进到新一代：旧名册不能标到新代次上，等下一次采样。
        val advanced = sample.toRoomSnapshot(RoomContext("session-1", 2), EnginePhase.IN_MATCH)
        assertEquals(RoomContext("session-1", 2), advanced.context)
        assertEquals(RoomState.IN_MATCH, advanced.state)
        assertTrue(advanced.players.isEmpty())

        // 会话不同同样丢弃名册。
        assertTrue(sample.toRoomSnapshot(RoomContext("session-2", 1), EnginePhase.LOBBY).players.isEmpty())
    }

    @Test
    fun `sampling fallback keeps players only for the same generation`() {
        val previous = RoomSnapshot(
            RoomContext("session-1", 1),
            RoomState.LOBBY,
            listOf(RoomPlayer("p1", 1, "玩家一", controller = true, spectator = false)),
        )

        // 同一上下文：采样失败时保留上一次名册。
        val same = fallbackRoomSnapshot(RoomContext("session-1", 1), EnginePhase.LOBBY, previous)
        assertEquals(listOf("p1"), same.players.map { it.playerId })

        // 代次推进：清空名册，但上下文与阶段仍以生命周期报告为准。
        val advanced = fallbackRoomSnapshot(RoomContext("session-1", 2), EnginePhase.IN_MATCH, previous)
        assertEquals(RoomContext("session-1", 2), advanced.context)
        assertEquals(RoomState.IN_MATCH, advanced.state)
        assertTrue(advanced.players.isEmpty())

        // 没有上一次快照时同样为空。
        assertTrue(fallbackRoomSnapshot(RoomContext("session-1", 1), EnginePhase.LOBBY, null).players.isEmpty())
    }

    private fun sampleSnapshot(session: String, generation: Long): MatchSnapshot = MatchSnapshot(
        sessionId = SessionId(session),
        generation = MatchGeneration(generation),
        tick = 10,
        players = listOf(PlayerView(
            id = PlayerId("p1"),
            generation = MatchGeneration(generation),
            slot = 0,
            connected = true,
            remoteHuman = true,
            joinSequence = 1,
            name = "玩家一",
        )),
        controller = PlayerId("p1"),
    )

    private fun principal(): tserver.api.web.WebPrincipal = object : tserver.api.web.WebPrincipal {
        override val subject = "admin"
        override val permissions = setOf("server.read", "room.manage")
    }

    private fun endOperation(id: Long, state: SessionEndState): SessionEndOperation = SessionEndOperation(
        id = id,
        request = SessionEndRequest(
            sessionId = SessionId("session-1"),
            generation = MatchGeneration(1),
            target = SessionEndTarget.RETURN_TO_LOBBY,
            reason = SessionEndReason.ADMINISTRATIVE,
            returnDelaySeconds = 0,
        ),
        state = state,
        failure = if (state == SessionEndState.FAILED) SessionEndFailure.TIMED_OUT else null,
    )

    private class Fixture {
        val applicationId = "app-1"
        val room = FakeRoom()
        val host = RoomHost<FakeRoom> { room }
        val backend = RoomHostApplicationBackend(applicationId, host)

        fun execute(action: ServerAction): BackendResult {
            val execution = backend.execute(action)
            return when (execution) {
                is BackendExecution.Finished -> execution.result
                is BackendExecution.Pending -> error("操作仍在执行中，请使用 poll")
            }
        }

        /** 需要检查 Pending 的用例直接取原始执行结果。 */
        fun executeRaw(action: ServerAction): BackendExecution = backend.execute(action)
    }

    private class FakeRoom : ApplicationHostedRoom {
        var openResult: OperationResult = Accepted
        var closeResult: OperationResult = Accepted
        var closeConfirmed = true
        var returnResult: OperationResult = Accepted
        var openCount = 0
        var closeCount = 0
        val returnDelays = mutableListOf<Int>()
        var endOperation: SessionEndOperation? = null
        var pollResult: SessionEndOperation? = null
        var cached: RoomSnapshot? = RoomSnapshot(
            RoomContext("session-1", 1),
            RoomState.LOBBY,
            listOf(RoomPlayer("p1", 1, "玩家一", controller = true, spectator = false)),
        )

        override fun open(): OperationResult {
            openCount += 1
            return openResult
        }

        override fun close(): OperationResult {
            closeCount += 1
            return closeResult
        }

        override fun isCloseConfirmed(): Boolean = closeConfirmed

        override fun roomSnapshot(): RoomSnapshot? = cached

        override fun returnToLobby(delaySeconds: Int): OperationResult {
            returnDelays += delaySeconds
            return returnResult
        }

        override fun lifecycleOperation(): SessionEndOperation? = endOperation

        override fun pollLifecycle(): SessionEndOperation? = pollResult
    }
}
