package tserver.runtime.notification

import example.plugin.RoomLifecycleProbePlugin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.HostCapability
import tserver.api.PluginContext
import tserver.api.PluginEvents
import tserver.api.RoomEvent
import tserver.api.RoomPhase
import tserver.api.match.MatchHistoryPage
import tserver.api.match.MatchHistoryQuality
import tserver.api.match.MatchHistoryResult
import tserver.api.room.RoomViewResult
import tserver.game.*
import tserver.room.ClusterId
import tserver.room.RoomResult
import tserver.room.ServerId
import tserver.room.ServerRef
import tserver.room.StandardRoomTypes
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.MatchEvent
import tserver.runtime.MatchEventContext
import tserver.runtime.MatchParticipant
import tserver.runtime.MatchResult
import tserver.runtime.MatchResultSource
import tserver.runtime.PluginTestJars
import tserver.runtime.command.SessionCommands
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginHost
import tserver.runtime.plugin.PluginLifecycle
import tserver.runtime.plugin.RoomCompositionPluginHost
import tserver.runtime.room.RoomCompositionBuilder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Real catalog -> isolated plugin JAR -> RoomCompositionPluginHost scoped PluginContext.
 * Every history query below goes through that exported context, never pluginServices/the raw adapter.
 * Reuses the existing context-publishing plugin fixture; SDK-only API compilation is covered separately.
 */
class SessionMatchHistoryHostIntegrationTest {
    @TempDir lateinit var root: Path

    @Test
    fun `production scoped events expose late history without replay and survive plugin reload in same session`() {
        val catalog = fixture()
        try {
            Harness().use { harness ->
                val alreadyFinished = harness.finish(1) // accepted before any plugin instance or listener exists
                val seen = mutableListOf<RoomEvent>()
                val secondListener = mutableListOf<RoomEvent>()
                val pagesDuringCallback = mutableListOf<MatchHistoryResult>()
                lateinit var retained: PluginContext
                lateinit var first: MatchHistoryPage
                composedHost(harness, catalog).use { host ->
                    assertTrue(host.open() is RoomResult.Value, host.lastFailure.toString())
                    assertEquals(setOf("probe"), host.enabledPluginIds())
                    retained = context()
                    assertTrue(retained.supports(HostCapability.EVENTS))
                    assertNotSame(PluginEvents.Unsupported, retained.events)
                    assertEquals("1", Files.readString(root.resolve("probe/enabled.txt")))
                    retained.events.subscribe {
                        seen += it
                        if (it is RoomEvent.MatchFinished) pagesDuringCallback += retained.events.matchHistory()
                    }
                    retained.events.subscribe { secondListener += it }
                    first = page(retained.events.matchHistory())
                    val recorded = first.entries.single()
                    assertEquals(1L, recorded.sequence)
                    assertEquals("real-match-1", recorded.match!!.matchId.value)
                    assertEquals(MatchHistoryQuality.CORRELATED, recorded.quality)
                    val view = (retained.roomView.snapshot() as RoomViewResult.Available).snapshot
                    assertEquals(view.currentMatch, recorded.match, "Use the same trusted RoomView MatchRef")
                    assertTrue(seen.isEmpty())
                    assertTrue(secondListener.isEmpty())

                    repeat(2) {
                        harness.observe(listOf(alreadyFinished))
                        assertEquals(1L, page(retained.events.matchHistory()).newestSequence)
                    }
                    assertTrue(seen.isEmpty(), "A late subscription or query must never replay a finished event")
                    assertTrue(secondListener.isEmpty())

                    harness.finish(2)
                    assertEquals(1, seen.filterIsInstance<RoomEvent.MatchFinished>().size)
                    assertEquals(1, secondListener.filterIsInstance<RoomEvent.MatchFinished>().size)
                    assertEquals(2L, page(pagesDuringCallback.single()).newestSequence,
                        "The result is queryable through the scoped wrapper before listeners receive it")
                    val next = page(retained.events.matchHistory(first.nextAfterSequence, 32, first.session))
                    assertEquals(listOf(2L), next.entries.map { it.sequence })
                    assertFalse(next.cursorGap)
                    assertFalse(next.hasMore)
                }
                // The production wrapper deliberately uses checkActive; closed-context queries throw before delegation.
                assertThrows(IllegalStateException::class.java) { retained.events.matchHistory() }
                val deliveredBeforeClose = seen.size
                val secondBeforeClose = secondListener.size
                harness.finish(3) // no plugin is loaded; the session-owned history must still record
                assertEquals(deliveredBeforeClose, seen.size, "Host close must revoke the original subscriptions")
                assertEquals(secondBeforeClose, secondListener.size)
                harness.returnToLobby(4)

                composedHost(harness, catalog).use { replacement ->
                    assertTrue(replacement.open() is RoomResult.Value, replacement.lastFailure.toString())
                    assertEquals(setOf("probe"), replacement.enabledPluginIds())
                    val reloaded = context()
                    assertNotSame(retained, reloaded)
                    val afterReload = page(reloaded.events.matchHistory(0, 64, first.session))
                    assertEquals(first.session, afterReload.session)
                    assertEquals(listOf(1L, 2L, 3L), afterReload.entries.map { it.sequence })
                    assertTrue(afterReload.entries.all { it.scope.phase == RoomPhase.IN_MATCH })
                    val lobby = (reloaded.roomView.snapshot() as RoomViewResult.Available).snapshot
                    assertEquals(RoomPhase.LOBBY, lobby.scope.phase)
                    assertNull(lobby.currentMatch)
                    val replacementEvents = mutableListOf<RoomEvent>()
                    reloaded.events.subscribe { replacementEvents += it }
                    assertEquals(listOf(2L, 3L), page(reloaded.events.matchHistory(1, 64, first.session)).entries.map { it.sequence })
                    assertTrue(replacementEvents.isEmpty(), "Reloading must not restore or replay any old listener")
                    assertEquals(1, first.entries.size, "Previously returned pages remain immutable snapshots")
                }
            }
            assertTrue(Files.deleteIfExists(root.resolve("plugin.jar")), "Both real plugin loaders must be closed")
        } finally { forgetContext() }
    }

    @Test
    fun `legacy PluginHost uses the same scoped history forwarding rather than the Unsupported default`() {
        val catalog = fixture()
        try {
            Harness().use { harness ->
                harness.finish(1)
                val seen = mutableListOf<RoomEvent>()
                lateinit var retained: PluginContext
                PluginHost(root, harness.commands, notifications = harness.notifications, catalog = catalog,
                    requiredPlugins = setOf("probe")).use { legacy ->
                    legacy.start()
                    assertEquals(setOf("probe"), legacy.enabledPluginIds())
                    retained = context()
                    val first = page(retained.events.matchHistory())
                    assertEquals("real-match-1", first.entries.single().match!!.matchId.value)
                    retained.events.subscribe { seen += it }
                    assertTrue(seen.isEmpty())
                    assertTrue(page(retained.events.matchHistory(first.nextAfterSequence, 32, first.session)).entries.isEmpty())
                    harness.finish(2)
                    assertEquals(1, seen.filterIsInstance<RoomEvent.MatchFinished>().size)
                    assertEquals(listOf(2L), page(retained.events.matchHistory(1, 32, first.session)).entries.map { it.sequence })
                }
                assertThrows(IllegalStateException::class.java) { retained.events.matchHistory() }
                val delivered = seen.size
                harness.finish(3)
                assertEquals(delivered, seen.size)
            }
            assertTrue(Files.deleteIfExists(root.resolve("plugin.jar")))
        } finally { forgetContext() }
    }

    private fun fixture(): PluginCatalog {
        PluginTestJars.write(root, id = "probe", main = RoomLifecycleProbePlugin::class.java,
            hostCapabilities = listOf(HostCapability.EVENTS, HostCapability.ROOM_VIEW).joinToString(",") { it.id })
        return PluginCatalog.scan(root).also {
            assertEquals(listOf("probe"), it.forLifecycle(PluginLifecycle.ROOM).map { descriptor -> descriptor.id },
                it.diagnostics.snapshot().toString())
        }
    }

    private fun composedHost(harness: Harness, catalog: PluginCatalog) = RoomCompositionPluginHost(
        root, catalog, RoomCompositionBuilder(), ServerRef(ClusterId("test"), ServerId("match-history")),
        StandardRoomTypes.ROOM, requiredPlugins = setOf("probe"), commands = harness.commands,
        notifications = harness.notifications,
    )

    private fun contextKey() = root.resolve("probe").toAbsolutePath().toString() + ".context"
    private fun context(): PluginContext = requireNotNull(System.getProperties()[contextKey()] as? PluginContext) {
        "The isolated fixture did not publish its production host context"
    }
    private fun forgetContext() { System.getProperties().remove(contextKey()) }
    private fun page(result: MatchHistoryResult): MatchHistoryPage {
        assertTrue(result is MatchHistoryResult.Available, "Scoped PluginEvents did not forward history: $result")
        return (result as MatchHistoryResult.Available).page
    }

    private class Harness : AutoCloseable {
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        val session = GameSession(game.ports())
        private val messages = SessionMessages(SessionMessageTransport(session))
        val commands = SessionCommands(session, messages)
        val notifications = SessionNotifications(session, messages)

        fun finish(generation: Long): MatchEvent.Finished {
            game.phase = EnginePhase.IN_MATCH
            game.generation = MatchGeneration(generation)
            game.players = listOf(player("winner", 0), player("loser", 1))
            val finished = MatchEvent.Finished(MatchResult(
                MatchEventContext(game.report().sessionId, game.generation, 10),
                MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT,
                listOf(MatchParticipant(MatchParticipantId("winner"), "Winner", 0, LobbyTeam.Fixed(0))),
                listOf(MatchParticipant(MatchParticipantId("loser"), "Loser", 1, LobbyTeam.Fixed(1))),
            ))
            observe(listOf(finished))
            return finished
        }

        fun returnToLobby(generation: Long) {
            game.phase = EnginePhase.LOBBY
            game.generation = MatchGeneration(generation)
            game.players = listOf(player("winner", 0), player("loser", 1))
            observe()
        }

        fun observe(events: List<MatchEvent> = emptyList()) {
            val raw = session.snapshot()
            val snapshot = if (game.phase != EnginePhase.IN_MATCH) raw else raw.copy(
                startParticipants = raw.players.toList(),
                startFacts = MatchStartFacts(MatchTimeOrigin("real-match-" + raw.generation.value,
                    Instant.ofEpochSecond(raw.generation.value), raw.generation.value * 100), raw.generation, 1),
            )
            notifications.observe(snapshot, events, null)
        }

        private fun player(id: String, slot: Int) = PlayerView(PlayerId(id), game.generation, slot, true, true,
            slot.toLong(), name = id, team = LobbyTeam.Fixed(slot), ai = false, spectator = false,
            participantId = MatchParticipantId(id))

        override fun close() {
            try { notifications.close() } finally { try { commands.close() } finally { messages.close() } }
        }
    }
}
