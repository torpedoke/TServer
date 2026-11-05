package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.*
import tserver.runtime.GameSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class Official115RoomRequestReceiptsTest {
    @Test
    fun `four callback queues share receipts bind connection and accept typed acknowledgements`(@TempDir dir: Path) {
        fixture(dir).use { f ->
            f.chat("-start")
            f.chat("-addai")
            f.chat("-kick 2")
            f.chat(".help")
            val queued = f.adapter.roomRequestReceipts()
            assertEquals(listOf(RoomRequestKind.START, RoomRequestKind.LOBBY, RoomRequestKind.KICK, RoomRequestKind.TEXT), queued.map { it.kind })
            assertEquals(4, queued.map { it.id }.distinct().size)
            queued.forEach {
                assertEquals(RoomRequestState.QUEUED, it.state)
                assertEquals(f.generation, it.generation)
                assertEquals(RoomActor.Player(f.hostId), it.actor)
                assertEquals(f.hostRef, it.connection)
            }
            val start = f.adapter.drainStartRequests().single()
            val lobby = f.adapter.drainLobbyRequests().single()
            val kick = f.adapter.drainKickRequests().single()
            val text = f.adapter.drainTextCommands().single()
            assertTrue(f.adapter.roomRequestReceipts().all { it.state == RoomRequestState.DISPATCHED })
            f.adapter.completeStartRequest(start, RoomRequestResult.Accepted)
            f.adapter.completeLobbyRequest(lobby, RoomRequestResult.Rejected(RejectReason.NOT_AUTHORIZED))
            f.adapter.completeKickRequest(kick, RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN))
            f.adapter.completeTextCommand(text, RoomRequestResult.Accepted)
            assertEquals(listOf(RoomRequestState.ACCEPTED, RoomRequestState.REJECTED,
                RoomRequestState.UNKNOWN, RoomRequestState.ACCEPTED), f.adapter.roomRequestReceipts().map { it.state })
            assertTrue(f.adapter.drainStartRequests().isEmpty())
            assertTrue(f.adapter.drainLobbyRequests().isEmpty())
            assertTrue(f.adapter.drainKickRequests().isEmpty())
            assertTrue(f.adapter.drainTextCommands().isEmpty())
            assertEquals(0, f.engine.starts)
        }
    }

    @Test
    fun `start generation change preserves queued stale and dispatched unknown with late same id ack`(@TempDir dir: Path) {
        fixture(dir).use { f ->
            f.chat("-start")
            val request = f.adapter.drainStartRequests().single()
            val submitted = f.adapter.roomRequestReceipts().single()
            f.chat("-addai")
            f.chat("-kick 2")
            f.chat(".help")
            assertEquals(OperationResult.Accepted, f.adapter.startMatchAsController(request))
            assertEquals(1, f.engine.starts)
            assertEquals(RoomRequestState.UNKNOWN, f.adapter.roomRequestReceipt(submitted.id)!!.state)
            assertTrue(f.adapter.roomRequestReceipts().drop(1).all { it.state == RoomRequestState.STALE })
            assertTrue(f.adapter.drainLobbyRequests().isEmpty())
            assertTrue(f.adapter.drainKickRequests().isEmpty())
            assertTrue(f.adapter.drainTextCommands().isEmpty())
            val accepted = f.adapter.completeStartRequest(request, RoomRequestResult.Accepted)!!
            assertEquals(submitted.id, accepted.id)
            assertEquals(submitted.submittedAt, accepted.submittedAt)
            assertEquals(listOf(RoomRequestState.QUEUED, RoomRequestState.DISPATCHED,
                RoomRequestState.UNKNOWN, RoomRequestState.ACCEPTED), accepted.history.map { it.state })
        }
    }

    @Test
    fun `destroy keeps cancelled and unknown receipts queryable`(@TempDir dir: Path) {
        fixture(dir).use { f ->
            f.chat("-addai")
            val drained = f.adapter.drainLobbyRequests().single()
            val id = f.adapter.roomRequestReceipts().single().id
            f.chat("-start")
            f.chat(".help")
            assertEquals(OperationResult.Accepted, f.adapter.destroy())
            assertEquals(RoomRequestState.UNKNOWN, f.adapter.roomRequestReceipt(id)!!.state)
            assertTrue(f.adapter.roomRequestReceipts().drop(1).all { it.state == RoomRequestState.CANCELLED })
            assertTrue(f.adapter.drainStartRequests().isEmpty())
            assertTrue(f.adapter.drainTextCommands().isEmpty())
            assertEquals(RoomRequestState.REJECTED,
                f.adapter.completeLobbyRequest(drained, RoomRequestResult.Rejected(RejectReason.NOT_AUTHORIZED))!!.state)
        }
    }

    @Test
    fun `text per actor overflow has a rejected receipt and notice is deferred to exact connection`(@TempDir dir: Path) {
        fixture(dir).use { f ->
            repeat(9) { f.chat(".help") }
            assertEquals(8, f.adapter.roomRequestReceipts().count { it.state == RoomRequestState.QUEUED })
            assertEquals(RoomRequestRejection.QUEUE_FULL, f.adapter.roomRequestReceipts().last().rejection)
            assertTrue(f.engine.notices.isEmpty()) // callback cannot wait for engine
            assertEquals(8, f.adapter.drainTextCommands().size)
            assertTrue(f.engine.notices.isEmpty()) // drain remains non-blocking
            val session = GameSession(f.adapter.ports())
            assertNull(session.lifecycleStatus())
            session.processPendingRoomRequests(pollEndLifecycle = false)
            assertEquals(1, f.engine.notices.size)
            session.processPendingRoomRequests()
            assertEquals(1, f.engine.notices.size)
            assertNull(session.lifecycleStatus())
            assertSame(f.engine.host, f.engine.notices.single())
            assertEquals(1L, f.adapter.roomRequestReceiptStats().rejectedOffers)
        }
    }

    @Test
    fun `rejection reserve and notice backlog are bounded with explicit gaps`(@TempDir dir: Path) {
        fixture(dir).use { f ->
            repeat(108) { f.chat(".help") }
            assertEquals(72, f.adapter.roomRequestReceipts().size) // 8 admitted + first 64 rejections
            val stats = f.adapter.roomRequestReceiptStats()
            assertEquals(100L, stats.rejectedOffers)
            assertEquals(36L, stats.receiptGaps)
            assertEquals(36L, stats.rejectionNoticeGaps)
            assertEquals(8, f.adapter.drainTextCommands().size)
            val session = GameSession(f.adapter.ports())
            session.processPendingRoomRequests(pollEndLifecycle = false)
            assertEquals(16, f.engine.notices.size)
            session.processPendingRoomRequests(pollEndLifecycle = false)
            assertEquals(32, f.engine.notices.size)
        }
    }

    @Test
    fun `closed connection stales own requests and rejection notices never target reconnect`(@TempDir dir: Path) {
        fixture(dir).use { f ->
            repeat(9) { f.chat(".help") }
            f.engine.sink.connectionClosed(f.engine.host, "host")
            f.adapter.drainConnectionEvents()
            val oldHost = f.engine.host
            f.engine.host = Any()
            val now = f.adapter.messageSnapshot()!!
            assertFalse(now.recipients.any { it.player == f.hostId })
            assertTrue(f.adapter.roomRequestReceipts().take(8).all { it.state == RoomRequestState.STALE })
            assertTrue(f.adapter.drainTextCommands().isEmpty())
            GameSession(f.adapter.ports()).processPendingRoomRequests(pollEndLifecycle = false)
            assertTrue(f.engine.notices.isEmpty())
            assertEquals(1L, f.adapter.roomRequestReceiptStats().rejectionNoticeGaps)
            assertNotSame(oldHost, f.engine.host)
        }
    }

    private fun fixture(dir: Path): Fixture {
        Files.createDirectories(dir.resolve("assets"))
        Files.createDirectories(dir.resolve("libs"))
        JarOutputStream(Files.newOutputStream(dir.resolve("game-lib.jar"))).use { jar ->
            listOf("android/content/Context.class", "com/corrodinggames/rts/gameFramework/l.class",
                "com/corrodinggames/rts/game/i.class", "com/corrodinggames/rts/gameFramework/n.class").forEach { entry ->
                jar.putNextEntry(JarEntry(entry))
                requireNotNull(javaClass.classLoader.getResourceAsStream(entry)).use { it.copyTo(jar) }
                jar.closeEntry()
            }
        }
        val engine = Engine()
        val adapter = Official115Adapter(dir) { _, _ -> engine }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        val snapshot = adapter.snapshot()
        val hostId = snapshot.players.single { it.slot == 0 }.id
        assertEquals(OperationResult.Accepted, adapter.assignController(RoomControllerAssignment(hostId, snapshot.generation)))
        val hostRef = adapter.messageSnapshot()!!.recipients.single { it.player == hostId }
        return Fixture(engine, adapter, hostId, hostRef, snapshot.generation)
    }

    private class Fixture(val engine: Engine, val adapter: Official115Adapter, val hostId: PlayerId,
        val hostRef: MessageConnectionRef, val generation: MatchGeneration) : AutoCloseable {
        fun chat(text: String) { assertFalse(engine.sink.chat(engine.host, "host", text)) }
        override fun close() { adapter.destroy() }
    }

    private class Engine : Official115Engine {
        var host = Any()
        private val guest = Any()
        lateinit var sink: Official115CallbackSink
        private var hosting = false
        private var matching = false
        var starts = 0
        val notices = mutableListOf<Any>()
        override val lobbyOpen get() = hosting && !matching
        override val inMatch get() = matching
        override fun start() {}
        override fun openLobby(): Boolean { hosting = true; return true }
        override fun installCallbacks(sink: Official115CallbackSink) { this.sink = sink }
        override fun connections() = listOf(
            Official115Connection(host, null, 0, true, true), Official115Connection(guest, null, 1, true, true))
        override fun assignController(connection: Any?): Boolean = connection === host
        override fun startMatchAsController(connection: Any?): Boolean {
            if (connection !== host) return false
            starts++
            matching = true
            return true
        }
        override fun sendTargetedChat(connection: Any, text: String, sender: String?, colorIndex: Int): Boolean {
            assertTrue(connection === host || connection === guest)
            notices += connection
            return true
        }
        override fun sendChat(text: String): Boolean = error("must not broadcast request rejection")
        override fun close() { hosting = false; matching = false }
    }
}
