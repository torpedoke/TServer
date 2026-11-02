package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.command.*

/** Runtime/port integration only: the production bounded queue is tested in game-headless. */
class RoomRequestAcknowledgementTest {
    @Test
    fun `start lobby and kick acknowledge original drained DTO exactly once`() {
        val f = Fixture()
        val start = f.enqueueStart()
        val lobby = f.enqueueLobby()
        val kick = f.enqueueKick()
        val result = f.session.processPendingRoomRequests()
        assertEquals(OperationResult.Accepted, result.startRequests.single().result)
        assertEquals(OperationResult.Accepted, result.lobbyActions.single().result)
        assertEquals(OperationResult.Accepted, result.kicks.single().result)
        assertSame(start, f.startAcks.single().first)
        assertSame(lobby, f.lobbyAcks.single().first)
        assertSame(kick, f.kickAcks.single().first)
        assertEquals(List(3) { RoomRequestResult.Accepted }, f.results())
        f.session.processPendingRoomRequests()
        assertEquals(listOf(1, 1, 1), f.executions.toList())
        assertEquals(3, f.results().size)
    }

    @Test
    fun `stale requests receive definite rejection without executing backend`() {
        val f = Fixture()
        f.enqueueStart(MatchGeneration(0))
        f.enqueueLobby(MatchGeneration(0))
        f.enqueueKick(MatchGeneration(0))
        f.session.processPendingRoomRequests()
        assertEquals(List(3) { RoomRequestResult.Rejected(RejectReason.STALE_GENERATION) }, f.results())
        assertEquals(listOf(0, 0, 0), f.executions.toList())
    }

    @Test
    fun `ambiguous backend rejections stay unknown and retain their shared slots`() {
        for (reason in listOf(RejectReason.INVALID_STATE, RejectReason.OPEN_FAILED, RejectReason.RELEASE_FAILED)) {
            val f = Fixture()
            f.backendResult = OperationResult.Rejected(reason)
            f.enqueueStart()
            f.enqueueLobby()
            f.enqueueKick()
            f.session.processPendingRoomRequests()
            assertEquals(List(3) { RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN) }, f.results())
            assertEquals(listOf(1, 1, 1), f.executions.toList())
            assertEquals(3, f.unresolvedCount)
        }
    }

    @Test
    fun `first handler exception is unknown and second drained request is still executed and acknowledged`() {
        repeat(3) { kind ->
            val f = Fixture()
            f.backendFailure = IllegalStateException("execution may already have happened")
            f.failOnce = true
            val first = f.enqueue(kind)
            val second = f.enqueue(kind)
            f.session.processPendingRoomRequests()
            val acknowledgements = f.acknowledgements(kind)
            assertSame(first, acknowledgements[0].first)
            assertSame(second, acknowledgements[1].first)
            assertEquals(listOf(RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN),
                RoomRequestResult.Accepted), f.results())
            assertEquals(2, f.executions.sum())
            assertEquals(1, f.unresolvedCount)
            f.session.processPendingRoomRequests()
            assertEquals(2, f.executions.sum())
            assertEquals(2, f.results().size)
        }
    }

    @Test
    fun `fatal handler failure propagates after current and unexecuted tail acknowledgements`() {
        repeat(3) { kind ->
            val f = Fixture()
            val failure = LinkageError("fatal backend failure")
            f.backendFailure = failure
            f.failOnce = true
            val first = f.enqueue(kind)
            val second = f.enqueue(kind)
            assertSame(failure, assertThrows(LinkageError::class.java) { f.session.processPendingRoomRequests() })
            val acknowledgements = f.acknowledgements(kind)
            assertSame(first, acknowledgements[0].first)
            assertSame(second, acknowledgements[1].first)
            assertEquals(listOf(RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN),
                RoomRequestResult.Rejected(RejectReason.INVALID_STATE)), f.results())
            assertEquals(1, f.executions.sum())
            assertEquals(1, f.unresolvedCount)
            f.session.processPendingRoomRequests()
            assertEquals(1, f.executions.sum())
            assertEquals(2, f.results().size)
        }
    }

    @Test
    fun `fatal preflight failure definitively rejects current and tail without backend submission`() {
        val f = Fixture()
        val failure = object : VirtualMachineError("fatal guard failure") {}
        f.guardedStart = { throw failure }
        f.enqueueStart()
        f.enqueueStart()
        assertSame(failure, assertThrows(VirtualMachineError::class.java) { f.session.processPendingRoomRequests() })
        assertEquals(List(2) { RoomRequestResult.Rejected(RejectReason.INVALID_STATE) }, f.results())
        assertEquals(0, f.executions.sum())
        assertEquals(0, f.unresolvedCount)
    }

    @Test
    fun `interrupted backend propagates with interrupt restored and drained tail settled`() {
        val f = Fixture()
        val failure = InterruptedException("stop processing")
        f.backendFailure = failure
        f.enqueueLobby()
        f.enqueueLobby()
        try {
            assertSame(failure, assertThrows(InterruptedException::class.java) { f.session.processPendingRoomRequests() })
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(listOf(RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN),
                RoomRequestResult.Rejected(RejectReason.INVALID_STATE)), f.results())
            assertEquals(1, f.executions.sum())
        } finally { Thread.interrupted() }
    }

    @Test
    fun `many batches from valid identities in illegal phases do not exhaust 256 shared receipt slots`() {
        val f = Fixture()
        assertTrue(f.game.players.any { it.id == f.host && it.connected && it.remoteHuman })
        f.game.phase = EnginePhase.IN_MATCH
        repeat(20) {
            repeat(8) { f.enqueueStart(); f.enqueueLobby() }
            f.session.processPendingRoomRequests()
            assertEquals(0, f.unresolvedCount)
        }
        f.game.phase = EnginePhase.READY
        repeat(20) {
            repeat(8) { f.enqueueKick() }
            f.session.processPendingRoomRequests()
            assertEquals(0, f.unresolvedCount)
        }
        assertEquals(480, f.admitted)
        assertEquals(List(480) { RoomRequestResult.Rejected(RejectReason.INVALID_STATE) }, f.results())
        assertEquals(0, f.executions.sum())
        // All four kinds can still be admitted and acknowledged after more than 256 refusals.
        f.game.phase = EnginePhase.LOBBY
        f.enqueueStart()
        f.enqueueLobby()
        f.enqueueKick()
        val text = f.enqueueText()
        f.session.processPendingRoomRequests()
        val commands = SessionCommands(f.session)
        try {
            val drained = f.session.drainTextCommands().single()
            assertSame(text, drained)
            assertEquals(CommandStatus.ACCEPTED, commands.submitPlayer(drained).status)
            assertEquals(1, commands.dispatcher.drain())
            assertEquals(RoomRequestResult.Accepted, f.textAcks.single().second)
        } finally { commands.close() }
        assertEquals(484, f.admitted)
        assertEquals(listOf(1, 1, 1), f.executions.toList())
        assertEquals(0, f.unresolvedCount)
    }

    @Test
    fun `start guard refusal is definite only if its backend callback was never entered`() {
        for (submit in listOf(false, true)) {
            val f = Fixture()
            f.guardedStart = { start ->
                if (submit) start()
                OperationResult.Rejected(RejectReason.INVALID_STATE)
            }
            f.enqueueStart()
            f.session.processPendingRoomRequests()
            val expected = if (submit) RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN)
                else RoomRequestResult.Rejected(RejectReason.INVALID_STATE)
            assertEquals(expected, f.results().single())
            assertEquals(if (submit) 1 else 0, f.executions.sum())
            assertEquals(if (submit) 1 else 0, f.unresolvedCount)
        }
    }

    @Test
    fun `request notifications run once per boundary without any end operation or lifecycle polling`() {
        val f = Fixture()
        assertNull(f.session.lifecycleStatus())
        f.session.processPendingRoomRequests()
        assertEquals(1, f.notificationDispatches)
        f.session.processPendingRoomRequests(pollEndLifecycle = false)
        assertEquals(2, f.notificationDispatches)
        assertNull(f.session.lifecycleStatus())
        f.enqueueStart()
        f.enqueueLobby()
        f.enqueueKick()
        f.session.processPendingRoomRequests(pollEndLifecycle = false)
        assertEquals(3, f.notificationDispatches)
    }

    @Test
    fun `text dispatcher admission is not an acknowledgement until command execution replies`() {
        val f = Fixture()
        val input = PlayerTextCommand(f.host, SessionId("fake"), f.game.generation, "help")
        f.texts += input
        val commands = SessionCommands(f.session)
        try {
            val drained = f.session.drainTextCommands().single()
            assertSame(input, drained)
            assertEquals(CommandStatus.ACCEPTED, commands.submitPlayer(drained).status)
            assertTrue(f.textAcks.isEmpty())
            assertEquals(1, commands.dispatcher.drain())
            assertSame(input, f.textAcks.single().first)
            assertEquals(RoomRequestResult.Accepted, f.textAcks.single().second)
            assertTrue(f.session.drainTextCommands().isEmpty())
            assertEquals(0, commands.dispatcher.drain())
            assertEquals(1, f.textAcks.size)
        } finally { commands.close() }
    }

    @Test
    fun `text parse rejection acknowledges immediately without executing a command`() {
        val f = Fixture()
        val input = PlayerTextCommand(f.host, SessionId("fake"), f.game.generation, "no-such-d2-command")
        val commands = SessionCommands(f.session)
        try {
            assertNotEquals(CommandStatus.ACCEPTED, commands.submitPlayer(input).status)
            assertSame(input, f.textAcks.single().first)
            assertTrue(f.textAcks.single().second is RoomRequestResult.Rejected)
            assertEquals(0, commands.dispatcher.drain())
        } finally { commands.close() }
    }

    @Test
    fun `text handler failure is unknown and cannot become successful admission ack`() {
        val f = Fixture()
        val input = PlayerTextCommand(f.host, SessionId("fake"), f.game.generation, "d2-failing-command")
        val commands = SessionCommands(f.session)
        try {
            commands.registry.register("d2-test", command("d2-failing-command") {
                permission = "tserver.command.help"
                execute { throw IllegalStateException("possibly applied") }
            })
            assertEquals(CommandStatus.ACCEPTED, commands.submitPlayer(input).status)
            assertTrue(f.textAcks.isEmpty())
            commands.dispatcher.drain()
            assertSame(input, f.textAcks.single().first)
            assertEquals(RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN), f.textAcks.single().second)
        } finally { commands.close() }
    }

    private class Fixture {
        val host = PlayerId("host")
        val guest = PlayerId("guest")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            controller = host
            players = listOf(host, guest).mapIndexed { slot, id ->
                PlayerView(id, generation, slot, true, true, slot.toLong())
            }
        }
        private val starts = mutableListOf<ControllerStartRequest>()
        private val lobbies = mutableListOf<LobbyRequest>()
        private val kicks = mutableListOf<PlayerKickRequest>()
        val texts = mutableListOf<PlayerTextCommand>()
        val startAcks = mutableListOf<Pair<ControllerStartRequest, RoomRequestResult>>()
        val lobbyAcks = mutableListOf<Pair<LobbyRequest, RoomRequestResult>>()
        val kickAcks = mutableListOf<Pair<PlayerKickRequest, RoomRequestResult>>()
        val textAcks = mutableListOf<Pair<PlayerTextCommand, RoomRequestResult>>()
        var backendResult: OperationResult = OperationResult.Accepted
        var backendFailure: Throwable? = null
        var failOnce = false
        var guardedStart: ((() -> OperationResult) -> OperationResult) = { it() }
        var notificationDispatches = 0
        // Port contract fixture: all four queues share 256 unresolved slots. Production retention
        // and eviction are exercised in game-headless; definitive acks make slots reclaimable here.
        private val unresolved = java.util.IdentityHashMap<Any, Boolean>()
        val unresolvedCount get() = unresolved.size
        var admitted = 0
            private set
        private fun <T : Any> admit(request: T): T {
            check(unresolved.size < 256) { "shared receipt capacity exhausted" }
            unresolved[request] = true
            admitted++
            return request
        }
        private fun acknowledged(request: Any, result: RoomRequestResult) {
            if (result !is RoomRequestResult.Unknown) unresolved.remove(request)
        }
        val executions = IntArray(3)
        private fun execute(kind: Int): OperationResult {
            executions[kind]++
            backendFailure?.let {
                if (failOnce) backendFailure = null
                throw it
            }
            return backendResult
        }
        private val room = object : RoomControl by game {
            override fun dispatchRequestNotifications() { notificationDispatches++ }
            override fun drainStartRequests() = starts.toList().also { starts.clear() }
            override fun drainLobbyRequests() = lobbies.toList().also { lobbies.clear() }
            override fun drainKickRequests() = kicks.toList().also { kicks.clear() }
            override fun drainTextCommands() = texts.toList().also { texts.clear() }
            override fun startMatchAsController(request: ControllerStartRequest) = execute(0)
            override fun applyLobbyAction(request: LobbyRequest) = execute(1)
            override fun kickPlayer(request: PlayerKickRequest) = execute(2)
            override fun completeStartRequest(request: ControllerStartRequest, result: RoomRequestResult): RoomRequestReceipt? {
                startAcks += request to result
                acknowledged(request, result)
                return null
            }
            override fun completeLobbyRequest(request: LobbyRequest, result: RoomRequestResult): RoomRequestReceipt? {
                lobbyAcks += request to result
                acknowledged(request, result)
                return null
            }
            override fun completeKickRequest(request: PlayerKickRequest, result: RoomRequestResult): RoomRequestReceipt? {
                kickAcks += request to result
                acknowledged(request, result)
                return null
            }
            override fun completeTextCommand(request: PlayerTextCommand, result: RoomRequestResult): RoomRequestReceipt? {
                textAcks += request to result
                acknowledged(request, result)
                return null
            }
        }
        val session = GameSession(game.ports().copy(room = room), startGuard = { guardedStart(it) })
        fun enqueueStart(generation: MatchGeneration = game.generation) =
            ControllerStartRequest(host, generation).also { starts += admit(it) }
        fun enqueueLobby(generation: MatchGeneration = game.generation) =
            LobbyRequest(RoomActor.Player(host), generation, LobbyAction.AddAi).also { lobbies += admit(it) }
        fun enqueueKick(generation: MatchGeneration = game.generation) =
            PlayerKickRequest(RoomActor.Player(host), SessionId("fake"), generation, guest).also { kicks += admit(it) }
        fun enqueueText() = PlayerTextCommand(host, SessionId("fake"), game.generation, "help")
            .also { texts += admit(it) }
        fun enqueue(kind: Int): Any = when (kind) {
            0 -> enqueueStart()
            1 -> enqueueLobby()
            else -> enqueueKick()
        }
        fun acknowledgements(kind: Int): List<Pair<Any, RoomRequestResult>> = when (kind) {
            0 -> startAcks
            1 -> lobbyAcks
            else -> kickAcks
        }
        fun results(): List<RoomRequestResult> =
            startAcks.map { it.second } + lobbyAcks.map { it.second } + kickAcks.map { it.second }
    }
}
