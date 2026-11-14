package tserver.runtime.notification

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.PluginMessageFailure
import tserver.api.PluginMessageSubmission
import tserver.api.RoomEvent
import tserver.api.RoomEventOrigin
import tserver.api.RoomMessage
import tserver.api.RoomPhase
import tserver.api.RoomResultSource
import tserver.api.room.RoomViewResult
import tserver.api.room.RosterState
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.MatchEvent
import tserver.runtime.MatchEventContext
import tserver.runtime.MatchParticipant
import tserver.runtime.MatchResult
import tserver.runtime.MatchResultSource
import tserver.runtime.SessionEndState
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import java.util.concurrent.TimeUnit

class SessionNotificationsTest {
    @Test
    fun `match start tolerates a missing recipient sample only for previously verified connections`() {
        val harness = Harness()
        val seen = mutableListOf<RoomEvent>()
        harness.notifications.pluginServices("probe", MessageGrants()) { true }.events.subscribe { seen += it }
        harness.notifications.use {
            harness.game.players = listOf(player("known", 0))
            harness.observe()
            harness.game.phase = EnginePhase.IN_MATCH
            harness.game.players = listOf(player("known", 0), player("unknown", 1))
            harness.game.messageRecipientsOverride = emptyList()
            harness.observe()
            val members = seen.filterIsInstance<RoomEvent.MatchStarted>().single().players
            assertEquals(listOf("known"), members.map { it.name })
            assertEquals("known", members.single().target.playerId)
        }
    }

    @Test fun `room members retain verified account through join match start and disconnect`() {
        val harness = Harness()
        val account = AuthenticatedPlayerAccount("account", "host", "subject")
        val expected = tserver.api.AuthenticatedAccount("account", "host", "subject")
        val events = mutableListOf<RoomEvent>()
        harness.notifications.pluginServices("account-probe", MessageGrants()) { true }.events.subscribe { events += it }
        harness.notifications.use {
            harness.observe()
            harness.game.players = listOf(player("alice").copy(authenticatedAccount = account, clientFingerprint = "claim"))
            harness.observe()
            assertEquals(expected, events.filterIsInstance<RoomEvent.PlayerJoined>().single().player.authenticatedAccount)
            harness.game.phase = EnginePhase.IN_MATCH
            harness.observe()
            assertEquals(expected, events.filterIsInstance<RoomEvent.MatchStarted>().single().players.single().authenticatedAccount)
            harness.game.players = emptyList()
            // A single missing roster sample is not a disconnect; deliver the real close fact.
            harness.game.pendingConnectionEvents += ConnectionEvent(harness.game.report().sessionId,
                harness.game.messageInstanceId, PlayerId("alice"), ConnectionEvent.Kind.CLOSED, harness.game.generation)
            harness.observe()
            val left = events.filterIsInstance<RoomEvent.PlayerLeft>().single()
            assertEquals(RoomEventOrigin.OFFICIAL_CALLBACK, left.origin)
            assertEquals(expected, left.player.authenticatedAccount)
            harness.game.players = listOf(player("replacement").copy(name = "alice", clientFingerprint = "claim"))
            harness.observe()
            assertNull(events.filterIsInstance<RoomEvent.PlayerJoined>().last().player.authenticatedAccount)
        }
    }

    private class Harness(phase: EnginePhase = EnginePhase.LOBBY) {
        val game = FakeGame().apply { this.phase = phase }
        val session = GameSession(game.ports())
        val messages = SessionMessages(SessionMessageTransport(session))
        val notifications = SessionNotifications(session, messages)
        val events = mutableListOf<RoomEvent>()

        fun observe(
            delivered: List<MatchEvent> = emptyList(),
        ) {
            notifications.observe(session.snapshot(), delivered)
        }
    }

    /** 只在本测试注入消息/阶段读取故障，其余能力全部委托给 FakeGame。 */
    private class FaultyGame(private val inner: FakeGame) :
        HostLifecycle by inner,
        MatchObservation by inner,
        LockstepSubmitter by inner,
        UnitGameplay by inner,
        RoomControl by inner {

        var reportFailure: Exception? = null
        var messageFailure: Exception? = null
        var messageOverride: MessageRoomSnapshot? = null

        override fun report(): EngineReport = reportFailure?.let { throw it } ?: inner.report()

        override fun messageSnapshot(): MessageRoomSnapshot? =
            messageFailure?.let { throw it } ?: messageOverride ?: inner.messageSnapshot()

        fun ports(): GamePorts = GamePorts(this, this, this, this, this)
    }

    private class FaultyHarness(phase: EnginePhase = EnginePhase.LOBBY) {
        val game = FakeGame().apply { this.phase = phase }
        val faulty = FaultyGame(game)
        val session = GameSession(faulty.ports())
        val messages = SessionMessages(SessionMessageTransport(session))
        val notifications = SessionNotifications(session, messages)

        fun observe(delivered: List<MatchEvent> = emptyList()) {
            notifications.observe(session.snapshot(), delivered)
        }
    }

    private fun player(
        id: String,
        slot: Int = 0,
        generation: MatchGeneration = MatchGeneration(1),
        connected: Boolean = true,
        human: Boolean = true,
        spectator: Boolean = false,
        team: Int? = null,
        name: String = id,
        participantId: String? = null,
    ) = PlayerView(
        id = PlayerId(id),
        generation = generation,
        slot = slot,
        connected = connected,
        remoteHuman = human,
        joinSequence = slot.toLong(),
        name = name,
        team = team?.let { LobbyTeam.Fixed(it) },
        ai = !human,
        spectator = spectator,
        participantId = participantId?.let(::MatchParticipantId),
    )

    private fun finished(
        sessionId: SessionId,
        generation: MatchGeneration,
        source: MatchResultSource = MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT,
    ) = MatchEvent.Finished(
        MatchResult(
            MatchEventContext(sessionId, generation, 10),
            source,
            winners = listOf(MatchParticipant(MatchParticipantId("winner"), "Winner", 0, LobbyTeam.Fixed(0))),
            losers = listOf(MatchParticipant(MatchParticipantId("loser"), "Loser", 1, LobbyTeam.Fixed(1))),
        ),
    )

    @Test
    fun `wipe observation reaches plugin once per participant and excludes stale context`() {
        val h = Harness(EnginePhase.IN_MATCH)
        val seen = mutableListOf<RoomEvent>()
        h.notifications.pluginServices("wipe-probe", MessageGrants()) { true }.events.subscribe { seen += it }
        h.notifications.use {
            val id = h.game.report().sessionId
            val gen = h.game.generation
            val participant = MatchParticipant(MatchParticipantId("offline-ai"), "AI", 2, LobbyTeam.Fixed(2))
            val event = MatchEvent.PlayerState(MatchEventContext(id, gen, 42), participant, tserver.runtime.PlayerMatchEventKind.WIPED_OUT)
            h.observe(listOf(event.copy(context = event.context.copy(sessionId = SessionId("stale")))))
            h.observe(listOf(event.copy(kind = tserver.runtime.PlayerMatchEventKind.TECH_DEFEATED)))
            assertTrue(seen.filterIsInstance<RoomEvent.PlayerWipedOut>().isEmpty())
            h.observe(listOf(event))
            h.observe(listOf(event))
            val delivered = seen.filterIsInstance<RoomEvent.PlayerWipedOut>().single()
            assertEquals("offline-ai", delivered.participant.participantId)
            assertEquals(2, delivered.participant.slot)
            assertEquals(42L, delivered.sampledTick)
            assertEquals(gen.value, delivered.scope.generation)
        }
    }

    @Test
    fun `players join once spectators included and reconnect becomes a new connection`() {
        val harness = Harness()
        val seen = mutableListOf<RoomEvent>()
        val registration = harness.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { seen += it }
        harness.notifications.use {
            try {
                harness.game.players = listOf(player("host", 0), player("bot", 1, human = false))
                harness.observe()
                assertEquals(listOf("host"), seen.filterIsInstance<RoomEvent.PlayerJoined>().map { it.player.name })
                assertEquals(RoomPhase.LOBBY, seen.last().scope.phase)

                // 同一连接跨开局、返厅都不重新欢迎。
                harness.game.phase = EnginePhase.IN_MATCH
                harness.observe()
                val joinsAfterStart = seen.filterIsInstance<RoomEvent.PlayerJoined>().size
                assertEquals(1, joinsAfterStart)
                harness.game.deferReturn = true
                harness.session.returnToLobby(0)
                harness.game.completeDeferredReturn()
                harness.session.pollLifecycle()
                harness.game.players = listOf(player("host", 0, generation = harness.game.generation))
                harness.observe()
                assertEquals(joinsAfterStart, seen.filterIsInstance<RoomEvent.PlayerJoined>().size)

                // 观战真人也是被认证的在线连接；重连使用新实例，是新的连接事实。
                harness.game.phase = EnginePhase.IN_MATCH
                harness.game.players = listOf(player("host", 0, generation = harness.game.generation),
                    player("watcher", 2, generation = harness.game.generation, spectator = true))
                harness.observe()
                assertEquals(listOf("watcher"),
                    seen.filterIsInstance<RoomEvent.PlayerJoined>().drop(joinsAfterStart).map { it.player.name })
                harness.game.messageInstanceId = "instance-2"
                harness.observe()
                val reconnect = seen.filterIsInstance<RoomEvent.PlayerJoined>().last()
                assertEquals("instance-2", reconnect.player.target.instanceId)
                assertEquals(RoomPhase.IN_MATCH, reconnect.scope.phase)
            } finally {
                registration.close()
            }
        }
    }

    @Test
    fun `official registration and close survive missing roster samples without duplicate events`() {
        val harness = Harness()
        val seen = mutableListOf<RoomEvent>()
        val registration = harness.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { seen += it }
        harness.notifications.use {
            try {
                val id = PlayerId("official-connection-1")
                harness.game.pendingConnectionEvents += ConnectionEvent(
                    SessionId("fake"), "fake-instance", id, ConnectionEvent.Kind.REGISTERED,
                    harness.game.generation,
                )
                assertTrue(seen.isEmpty()) // 回调先于名册时等待完整成员资料，不发空名字欢迎。
                harness.game.players = listOf(player("official-connection-1", name = "Alice"))
                harness.observe()
                val joined = seen.filterIsInstance<RoomEvent.PlayerJoined>().single()
                assertEquals(RoomEventOrigin.OFFICIAL_CALLBACK, joined.origin)
                assertEquals(id.value, joined.player.target.playerId)

                // 名册短暂缺失不能制造离开；回调先于名册到达也不能重复欢迎。
                repeat(3) { harness.observe() }
                assertEquals(1, seen.filterIsInstance<RoomEvent.PlayerJoined>().size)
                assertTrue(seen.filterIsInstance<RoomEvent.PlayerLeft>().isEmpty())
                harness.game.players = listOf(player("official-connection-1", name = "Alice"))
                harness.observe()
                assertEquals(1, seen.filterIsInstance<RoomEvent.PlayerJoined>().size)

                // 官方关闭后适配器不再把该连接列为在线；FakeGame 显式模拟这一事实。
                harness.game.players = emptyList()
                repeat(2) {
                    harness.game.pendingConnectionEvents += ConnectionEvent(
                        SessionId("fake"), "fake-instance", id, ConnectionEvent.Kind.CLOSED,
                        harness.game.generation,
                    )
                    harness.observe()
                }
                val left = seen.filterIsInstance<RoomEvent.PlayerLeft>().single()
                assertEquals(RoomEventOrigin.OFFICIAL_CALLBACK, left.origin)
                harness.observe()
                assertEquals(1, seen.filterIsInstance<RoomEvent.PlayerLeft>().size)
            } finally {
                registration.close()
            }
        }
    }

    @Test
    fun `reconnect is a new connection and snapshot absence reconciles only after repeated success`() {
        val harness = Harness()
        val seen = mutableListOf<RoomEvent>()
        val registration = harness.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { seen += it }
        harness.notifications.use {
            try {
                harness.game.players = listOf(player("old"))
                harness.observe()
                harness.game.players = emptyList()
                harness.observe()
                assertTrue(seen.filterIsInstance<RoomEvent.PlayerLeft>().isEmpty())
                harness.game.players = listOf(player("old"))
                harness.observe()
                assertEquals(1, seen.filterIsInstance<RoomEvent.PlayerJoined>().size)
                harness.game.players = emptyList()
                repeat(3) { harness.observe() }
                assertEquals(RoomEventOrigin.RECONCILED_SNAPSHOT,
                    seen.filterIsInstance<RoomEvent.PlayerLeft>().single().origin)

                harness.game.pendingConnectionEvents += ConnectionEvent(
                    SessionId("fake"), "fake-instance", PlayerId("new"), ConnectionEvent.Kind.REGISTERED,
                    harness.game.generation, previousName = "old",
                )
                harness.game.players = listOf(player("new", name = "same-name"))
                harness.observe()
                val reconnect = seen.filterIsInstance<RoomEvent.PlayerJoined>().last()
                assertTrue(reconnect.reconnected)
                assertEquals("new", reconnect.player.target.playerId)
            } finally {
                registration.close()
            }
        }
    }

    @Test
    fun `leave event uses latest member details after controller and assignment changes`() {
        val harness = Harness()
        val seen = mutableListOf<RoomEvent>()
        harness.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { seen += it }
        harness.notifications.use {
            harness.game.players = listOf(player("member", slot = 1, team = 0, name = "Before"))
            harness.observe()

            harness.game.controller = PlayerId("member")
            harness.game.players = listOf(player("member", slot = 3, team = 2, name = "After"))
            harness.observe()
            assertEquals(1, seen.filterIsInstance<RoomEvent.PlayerJoined>().size)

            harness.game.players = emptyList()
            harness.game.pendingConnectionEvents += ConnectionEvent(
                SessionId("fake"), "fake-instance", PlayerId("member"), ConnectionEvent.Kind.CLOSED,
                harness.game.generation,
            )
            harness.observe()
            val left = seen.filterIsInstance<RoomEvent.PlayerLeft>().single().player
            assertEquals("After", left.name)
            assertEquals(3, left.slot)
            assertEquals(2, left.team)
            assertTrue(left.controller)
        }
    }

    @Test
    fun `registration closed before roster does not announce a phantom join or leave`() {
        val harness = Harness()
        val seen = mutableListOf<RoomEvent>()
        val registration = harness.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { seen += it }
        harness.notifications.use {
            try {
                val id = PlayerId("short-lived")
                harness.game.pendingConnectionEvents += ConnectionEvent(
                    SessionId("fake"), "fake-instance", id, ConnectionEvent.Kind.REGISTERED,
                    harness.game.generation,
                )
                harness.game.pendingConnectionEvents += ConnectionEvent(
                    SessionId("fake"), "fake-instance", id, ConnectionEvent.Kind.CLOSED,
                    harness.game.generation,
                )
                harness.observe()
                assertTrue(seen.isEmpty())
                harness.game.players = listOf(player("short-lived"))
                harness.observe()
                assertTrue(seen.isEmpty())
            } finally { registration.close() }
        }
    }

    @Test
    fun `match numbers increment and finished facts never replay across rounds`() {
        val harness = Harness(EnginePhase.IN_MATCH)
        val seen = mutableListOf<RoomEvent>()
        val registration = harness.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { seen += it }
        harness.notifications.use {
            try {
                harness.game.players = listOf(player("host", 0))
                val sessionId = harness.game.report().sessionId
                repeat(3) {
                    harness.game.phase = EnginePhase.IN_MATCH
                    val generation = harness.game.generation
                    harness.game.players = listOf(player("host", 0, generation = generation))
                    val finishedEvent = finished(sessionId, generation)
                    harness.observe(listOf(finishedEvent))
                    // 同一事实重复投递不得重播。
                    harness.observe(listOf(finishedEvent))
                    harness.game.deferReturn = true
                    harness.session.returnToLobby(0)
                    harness.game.completeDeferredReturn()
                    harness.session.pollLifecycle()
                    harness.observe(listOf(finishedEvent))
                }
                assertEquals(listOf(1L, 2L, 3L),
                    seen.filterIsInstance<RoomEvent.MatchStarted>().map { it.number })
                assertEquals(listOf(1L, 2L, 3L),
                    seen.filterIsInstance<RoomEvent.MatchFinished>().map { it.number })
                assertEquals(3, seen.filterIsInstance<RoomEvent.MatchFinished>().size)
                assertEquals(RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT,
                    seen.filterIsInstance<RoomEvent.MatchFinished>().first().source)
                assertThrows(UnsupportedOperationException::class.java) {
                    (seen.filterIsInstance<RoomEvent.MatchFinished>().first().winners as MutableList).clear()
                }
            } finally {
                registration.close()
            }
        }
    }

    @Test
    fun `deferred return announces countdown then lobby once without inventing results`() {
        val harness = Harness(EnginePhase.IN_MATCH)
        val seen = mutableListOf<RoomEvent>()
        val registration = harness.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { seen += it }
        harness.notifications.use {
            try {
                harness.game.players = listOf(player("host", 0))
                harness.game.deferReturn = true
                harness.session.returnToLobby(7)
                assertEquals(SessionEndState.PENDING, harness.session.lifecycleStatus()!!.state)
                harness.observe()
                harness.observe()
                val started = seen.filterIsInstance<RoomEvent.ReturnStarted>()
                assertEquals(1, started.size)
                assertEquals(7, started.single().delaySeconds)
                assertTrue(seen.filterIsInstance<RoomEvent.ReturnedToLobby>().isEmpty())

                harness.game.completeDeferredReturn()
                harness.session.pollLifecycle()
                harness.observe()
                harness.observe()
                assertEquals(1, seen.filterIsInstance<RoomEvent.ReturnedToLobby>().size)
                assertEquals(RoomPhase.LOBBY, seen.filterIsInstance<RoomEvent.ReturnedToLobby>().single().scope.phase)
                assertEquals(1, seen.filterIsInstance<RoomEvent.ReturnStarted>().size)
                // 管理性返厅不伪造胜负。
                assertTrue(seen.filterIsInstance<RoomEvent.MatchFinished>().isEmpty())
            } finally {
                registration.close()
            }
        }
    }

    @Test
    fun `immediate return only reports completion and failed return reports once`() {
        val immediate = Harness(EnginePhase.IN_MATCH)
        val immediateEvents = mutableListOf<RoomEvent>()
        val immediateRegistration = immediate.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { immediateEvents += it }
        immediate.notifications.use {
            try {
                immediate.game.players = listOf(player("host", 0))
                immediate.session.returnToLobby(0)
                assertEquals(SessionEndState.COMPLETED, immediate.session.lifecycleStatus()!!.state)
                immediate.observe()
                assertTrue(immediateEvents.filterIsInstance<RoomEvent.ReturnStarted>().isEmpty())
                assertEquals(1, immediateEvents.filterIsInstance<RoomEvent.ReturnedToLobby>().size)
            } finally {
                immediateRegistration.close()
            }
        }

        val failed = Harness(EnginePhase.IN_MATCH)
        val failedEvents = mutableListOf<RoomEvent>()
        val failedRegistration = failed.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { failedEvents += it }
        failed.notifications.use {
            try {
                failed.game.players = listOf(player("host", 0))
                failed.game.rejectReturn = true
                assertTrue(failed.session.returnToLobby(0) is OperationResult.Rejected)
                assertEquals(SessionEndState.FAILED, failed.session.lifecycleStatus()!!.state)
                failed.observe()
                failed.observe()
                val failures = failedEvents.filterIsInstance<RoomEvent.ReturnFailed>()
                assertEquals(1, failures.size)
                assertTrue(failedEvents.filterIsInstance<RoomEvent.ReturnedToLobby>().isEmpty())
            } finally {
                failedRegistration.close()
            }
        }
    }

    @Test
    fun `listener exception does not block others and unsubscribing stops delivery`() {
        val harness = Harness()
        val services = harness.notifications.pluginServices("probe", MessageGrants()) { true }
        val second = mutableListOf<RoomEvent>()
        val broken = services.events.subscribe { throw IllegalStateException("监听器内部错误") }
        val healthy = services.events.subscribe { second += it }
        harness.notifications.use {
            try {
                harness.game.players = listOf(player("host", 0))
                harness.observe()
                assertEquals(1, second.filterIsInstance<RoomEvent.PlayerJoined>().size)
                broken.close()
                harness.game.messageInstanceId = "instance-2"
                harness.observe()
                assertEquals(2, second.filterIsInstance<RoomEvent.PlayerJoined>().size)
            } finally {
                healthy.close()
            }
        }
    }

    @Test
    fun `listener assertion error is isolated from healthy listeners`() {
        val harness = Harness()
        val services = harness.notifications.pluginServices("assertion-probe", MessageGrants()) { true }
        val received = mutableListOf<RoomEvent>()
        services.events.subscribe { throw AssertionError("插件内部断言失败") }
        services.events.subscribe { received += it }
        harness.notifications.use {
            harness.game.players = listOf(player("host", 0))
            assertDoesNotThrow { harness.observe() }
            assertEquals(1, received.filterIsInstance<RoomEvent.PlayerJoined>().size)
        }
    }

    @Test
    fun `subscriptions are bounded and host thread only while plugin services close revokes them`() {
        val harness = Harness()
        val limited = SessionNotifications(harness.session, harness.messages, maxSubscriptions = 1)
        limited.use {
            val services = limited.pluginServices("probe", MessageGrants()) { true }
            services.events.subscribe { }
            assertThrows(IllegalStateException::class.java) {
                limited.pluginServices("other", MessageGrants()) { true }.events.subscribe { }
            }
            var fromOtherThread: Throwable? = null
            val thread = Thread {
                fromOtherThread = try {
                    limited.pluginServices("threaded", MessageGrants()) { true }.events.subscribe { }
                    null
                } catch (error: Throwable) {
                    error
                }
            }
            thread.start()
            thread.join()
            assertTrue(fromOtherThread is IllegalStateException)
        }

        var active = true
        val services = harness.notifications.pluginServices("probe", MessageGrants(broadcast = true)) { active }
        var delivered = 0
        services.events.subscribe { delivered++ }
        harness.notifications.use {
            harness.game.players = listOf(player("host", 0))
            harness.observe()
            assertEquals(1, delivered)
            active = false
            services.close()
            harness.game.messageInstanceId = "instance-2"
            harness.observe()
            assertEquals(1, delivered)
            assertEquals(PluginMessageFailure.OWNER_CLOSED,
                (services.messages.toRoom(RoomMessage("x", null)) as PluginMessageSubmission.Rejected).reason)
        }
    }

    @Test
    fun `plugin messages without metadata access are denied instead of throwing`() {
        val harness = Harness()
        val services = harness.notifications.pluginServices("readonly", MessageGrants()) { true }
        harness.notifications.use {
            harness.game.players = listOf(player("host", 0))
            harness.observe()
            val scope = MessageScope(harness.game.report().sessionId.value,
                harness.game.messageInstanceId, harness.game.generation.value, RoomPhase.LOBBY)
            assertEquals(PluginMessageFailure.DENIED,
                (services.messages.toRoom(RoomMessage("hello", scope)) as PluginMessageSubmission.Rejected).reason)
            assertEquals(PluginMessageFailure.DENIED,
                (services.messages.toPlayer(tserver.api.MessageTarget(scope.sessionId, scope.instanceId, "host"),
                    RoomMessage("hello", scope)) as PluginMessageSubmission.Rejected).reason)
        }
    }

    @Test
    fun `granted plugin message is queued with the host bound stage scope`() {
        val harness = Harness()
        val services = harness.notifications.pluginServices("writer", MessageGrants(broadcast = true)) { true }
        harness.notifications.use {
            harness.game.players = listOf(player("host", 0))
            harness.observe()
            val scope = MessageScope(harness.game.report().sessionId.value,
                harness.game.messageInstanceId, harness.game.generation.value, RoomPhase.LOBBY)
            val accepted = services.messages.toRoom(RoomMessage("公告", scope))
                as PluginMessageSubmission.Accepted
            assertEquals(1, harness.messages.drain())
            val report = accepted.completion.toCompletableFuture().get(3, TimeUnit.SECONDS)
            assertEquals(tserver.api.PluginMessageStatus.SUBMITTED, report.status)
            assertEquals(1, harness.game.messageFrames.size)
        }
    }

    @Test
    fun `close operations never publish return countdown or return failure`() {
        val pending = Harness(EnginePhase.IN_MATCH)
        val pendingEvents = mutableListOf<RoomEvent>()
        val pendingRegistration = pending.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { pendingEvents += it }
        pending.notifications.use {
            try {
                pending.game.players = listOf(player("host", 0))
                pending.game.deferDestroy = true
                pending.session.destroy()
                assertEquals(SessionEndState.PENDING, pending.session.lifecycleStatus()!!.state)
                pending.observe()
                assertTrue(pendingEvents.filterIsInstance<RoomEvent.ReturnStarted>().isEmpty())
            } finally {
                pendingRegistration.close()
            }
        }

        val failed = Harness(EnginePhase.IN_MATCH)
        val failedEvents = mutableListOf<RoomEvent>()
        val failedRegistration = failed.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { failedEvents += it }
        failed.notifications.use {
            try {
                failed.game.players = listOf(player("host", 0))
                failed.game.rejectDestroy = true
                assertTrue(failed.session.destroy() is OperationResult.Rejected)
                assertEquals(SessionEndState.FAILED, failed.session.lifecycleStatus()!!.state)
                failed.observe()
                assertTrue(failedEvents.filterIsInstance<RoomEvent.ReturnFailed>().isEmpty())
                assertTrue(failedEvents.filterIsInstance<RoomEvent.ReturnStarted>().isEmpty())
                assertTrue(failedEvents.filterIsInstance<RoomEvent.ReturnedToLobby>().isEmpty())
            } finally {
                failedRegistration.close()
            }
        }
    }

    @Test
    fun `instance change resets connections without restarting match numbering`() {
        val harness = Harness(EnginePhase.IN_MATCH)
        val seen = mutableListOf<RoomEvent>()
        val registration = harness.notifications.pluginServices("probe", MessageGrants()) { true }
            .events.subscribe { seen += it }
        harness.notifications.use {
            try {
                harness.game.players = listOf(player("host", 0))
                harness.observe()
                harness.game.messageInstanceId = "instance-2"
                harness.observe()
                assertEquals(2, seen.filterIsInstance<RoomEvent.PlayerJoined>().size)
                assertEquals(1, seen.filterIsInstance<RoomEvent.MatchStarted>().size)
                assertEquals("instance-2", seen.filterIsInstance<RoomEvent.PlayerJoined>().last().player.target.instanceId)
            } finally {
                registration.close()
            }
        }
    }

    @Test
    fun `observe must run on the host thread`() {
        val harness = Harness()
        var failure: Throwable? = null
        val thread = Thread {
            failure = try {
                harness.notifications.observe(harness.session.snapshot(), emptyList())
                null
            } catch (error: Throwable) {
                error
            }
        }
        thread.start()
        thread.join()
        assertTrue(failure is IllegalStateException)
        harness.notifications.close()
    }

    @Test
    fun `message snapshot outage keeps the engine roster and never invents leaves`() {
        val harness = FaultyHarness(EnginePhase.IN_MATCH)
        val seen = mutableListOf<RoomEvent>()
        val services = harness.notifications.pluginServices("probe", MessageGrants(broadcast = true)) { true }
        services.events.subscribe { seen += it }
        harness.notifications.use {
            harness.game.players = listOf(player("alice", 0, participantId = "p-alice"))
            harness.observe()
            val before = (services.roomView.snapshot() as RoomViewResult.Available).snapshot
            assertEquals(listOf("p-alice"), before.roster!!.entries.map { it.participantId })
            assertEquals(RosterState.COLLECTING, before.roster!!.state)
            assertEquals("alice", before.connections.single().playerId)
            assertNotNull(before.connections.single().target)

            // 消息通道读不到收件人时，只失去 target，不能把名册整体下架或记成离开。
            harness.faulty.messageFailure = IllegalStateException("transport offline")
            repeat(4) { harness.observe() }
            assertTrue(seen.filterIsInstance<RoomEvent.PlayerLeft>().isEmpty())
            val during = (services.roomView.snapshot() as RoomViewResult.Available).snapshot
            assertEquals(listOf("p-alice"), during.roster!!.entries.map { it.participantId })
            // 没有 startParticipants 证据时仍停留在收集态，不能因为消息中断就宣称完整。
            assertEquals(RosterState.COLLECTING, during.roster!!.state)
            assertNull(during.connections.single().target)

            // 名册继续跟随引擎快照；新参赛者不因没有消息收件人而被漏掉。
            harness.game.players = listOf(
                player("alice", 0, participantId = "p-alice"),
                player("bob", 1, participantId = "p-bob"),
            )
            harness.observe()
            val after = (services.roomView.snapshot() as RoomViewResult.Available).snapshot
            assertEquals(listOf("p-alice", "p-bob"), after.roster!!.entries.map { it.participantId })
        }
    }

    @Test
    fun `start event waits for trusted message snapshot after transition`() {
        val harness = FaultyHarness(EnginePhase.LOBBY)
        val seen = mutableListOf<RoomEvent>()
        harness.notifications.pluginServices("probe", MessageGrants()) { true }.events.subscribe { seen += it }
        harness.notifications.use {
            harness.game.players = listOf(player("alice", 0, participantId = "p-alice"))
            harness.observe()
            harness.game.phase = EnginePhase.IN_MATCH
            harness.faulty.messageFailure = IllegalStateException("offline")
            harness.observe()
            assertTrue(seen.filterIsInstance<RoomEvent.MatchStarted>().isEmpty())
            harness.faulty.messageFailure = null
            harness.observe()
            assertEquals(listOf("alice"), seen.filterIsInstance<RoomEvent.MatchStarted>().single().players.map { it.name })
        }
    }

    @Test
    fun `stale message snapshot drops the stage scope but keeps engine-only facts`() {
        val harness = FaultyHarness(EnginePhase.IN_MATCH)
        val seen = mutableListOf<RoomEvent>()
        val services = harness.notifications.pluginServices("probe", MessageGrants(broadcast = true)) { true }
        services.events.subscribe { seen += it }
        harness.notifications.use {
            val sessionId = harness.game.report().sessionId
            val generation = harness.game.generation
            harness.game.players = listOf(player("host", 0, generation = generation, participantId = "p-host"))
            harness.observe()
            assertTrue(services.messages.toRoom(RoomMessage("before", null)) is PluginMessageSubmission.Accepted)

            // 消息快照仍停在旧代次：不能再承认旧阶段作用域，但结束事实只依赖引擎快照。
            harness.faulty.messageOverride = harness.game.messageSnapshot()!!
                .copy(generation = MatchGeneration(generation.value - 1))
            harness.observe(listOf(finished(sessionId, generation)))
            assertEquals(PluginMessageFailure.NOT_READY,
                (services.messages.toRoom(RoomMessage("during", null)) as PluginMessageSubmission.Rejected).reason)
            assertEquals(1, seen.filterIsInstance<RoomEvent.MatchFinished>().size)
            assertTrue((services.roomView.snapshot() as RoomViewResult.Available).snapshot.roster != null)

            // 快照恢复一致后阶段作用域重新可用。
            harness.faulty.messageOverride = null
            harness.observe()
            assertTrue(services.messages.toRoom(RoomMessage("after", null)) is PluginMessageSubmission.Accepted)
        }
    }

    @Test
    fun `message snapshot outage does not swallow return lifecycle facts`() {
        val harness = FaultyHarness(EnginePhase.IN_MATCH)
        val seen = mutableListOf<RoomEvent>()
        val services = harness.notifications.pluginServices("probe", MessageGrants()) { true }
        services.events.subscribe { seen += it }
        harness.notifications.use {
            harness.game.players = listOf(player("host", 0))
            harness.observe()
            harness.faulty.messageFailure = IllegalStateException("transport offline")
            harness.game.deferReturn = true
            harness.session.returnToLobby(7)
            harness.observe()
            assertEquals(1, seen.filterIsInstance<RoomEvent.ReturnStarted>().size)

            harness.game.completeDeferredReturn()
            harness.session.pollLifecycle()
            harness.observe()
            assertEquals(1, seen.filterIsInstance<RoomEvent.ReturnedToLobby>().size)
            assertTrue(seen.filterIsInstance<RoomEvent.ReturnFailed>().isEmpty())
        }
    }

    @Test
    fun `report read failure keeps the last published room view without inventing facts`() {
        val harness = FaultyHarness(EnginePhase.IN_MATCH)
        val services = harness.notifications.pluginServices("probe", MessageGrants(broadcast = true)) { true }
        harness.notifications.use {
            harness.game.players = listOf(player("alice", 0, participantId = "p-alice"))
            harness.observe()
            val before = (services.roomView.snapshot() as RoomViewResult.Available).snapshot

            harness.faulty.reportFailure = IllegalStateException("engine offline")
            assertDoesNotThrow { harness.observe() }
            assertEquals(PluginMessageFailure.NOT_READY,
                (services.messages.toRoom(RoomMessage("during", null)) as PluginMessageSubmission.Rejected).reason)
            val after = (services.roomView.snapshot() as RoomViewResult.Available).snapshot
            assertEquals(before.revision, after.revision)
            assertEquals(before.roster!!.entries.map { it.participantId },
                after.roster!!.entries.map { it.participantId })
        }
    }
}
