package tserver.runtime.notification

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.api.presentation.*
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.message.*

class RoomPresentationDispatcherTest {
    private class Harness(count: Int = 1, limits: MessageLimits = MessageLimits()) : AutoCloseable {
        var now = 0L
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = (1..count).map { PlayerView(PlayerId("p" + it), generation, it - 1, true, true, it.toLong()) }
        }
        val session = GameSession(game.ports())
        val messages = SessionMessages(SessionMessageTransport(session), limits, { now })
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("custom", "welcome")))
        val dispatcher = RoomPresentationDispatcher(session, messages, runtime, { now })
        val api = runtime.forOwner("custom", setOf(PresentationSlot.WELCOME)) { true }
        val scope get() = MessageScope("fake", game.messageSnapshot()!!.instanceId, game.generation.value, RoomPhase.LOBBY)
        fun welcome(n: Int = 1) = PresentationNotice.Welcome(scope,
            RoomMember(MessageTarget("fake", scope.instanceId, "p" + n), "player" + n, n - 1, null, false), false)
        fun flush() { runtime.beginBoundary(); dispatcher.drain(); messages.drain() }
        override fun close() { dispatcher.close(); messages.close() }
    }

    @Test fun invalidUnicodeAndTooManyFramesFallBackOnceWithoutReinvokingProvider() {
        for (text in listOf("x\n".repeat(13), 0xD800.toChar().toString())) Harness().use { h ->
            var calls = 0
            h.api.register(PresentationSlot.WELCOME, "welcome") { calls++; PresentationOutput(text) }
            h.dispatcher.enqueue(h.welcome()); h.flush()
            assertEquals(1, calls)
            assertEquals(listOf("欢迎加入战役室。"), h.game.messageFrames.map { it.second.text })
            assertEquals("INVALID_OUTPUT", h.runtime.diagnostics().single { it.provider != null }.lastOutcome)
            h.dispatcher.enqueue(h.welcome()); h.flush()
            assertEquals(1, calls)
        }
    }

    @Test fun rejectedHostDefaultDoesNotDisableDecliningProvider() {
        Harness().use { h ->
            var calls = 0
            h.api.register(PresentationSlot.WELCOME, "welcome") { calls++; null }
            val original = h.welcome()
            h.dispatcher.enqueue(original.copy(player = original.player.copy(name = 0xD800.toChar().toString())))
            h.flush()
            assertEquals(listOf("欢迎加入战役室。"), h.game.messageFrames.map { it.second.text })
            assertTrue(h.runtime.diagnostics().single { it.provider != null }.active)
            assertEquals("DECLINED", h.runtime.diagnostics().single { it.provider != null }.lastOutcome)
            h.dispatcher.enqueue(original); h.flush()
            assertEquals(2, calls)
        }
    }

    @Test fun welcomeBurstDoesNotConsumeLifecycleQuotaAndBackpressureRetriesWithoutDuplicateCallbacks() {
        Harness(9).use { h ->
            var calls = 0
            h.api.register(PresentationSlot.WELCOME, "welcome") { calls++; PresentationOutput("welcome") }
            (1..9).forEach { h.dispatcher.enqueue(h.welcome(it)) }
            h.flush()
            assertEquals(8, h.game.messageFrames.count { it.second.text == "welcome" })
            val returned = PresentationNotice.ReturnToLobby(h.scope, 1, ReturnPresentationState.COMPLETED)
            h.dispatcher.enqueue(returned); h.flush()
            assertEquals(9, h.game.messageFrames.count { it.second.text == "已返回战役室。" })
            assertEquals(9, calls)
            h.now = 1_000_000_000L
            h.dispatcher.enqueue(returned); h.flush(); h.flush()
            assertEquals(9, h.game.messageFrames.count { it.second.text == "welcome" })
            assertEquals(9, h.game.messageFrames.count { it.second.text == "已返回战役室。" })
            assertEquals(9, calls)
        }
    }

    @Test fun queueFullRetainsLifecycleNoticeUntilAccepted() {
        Harness(limits = MessageLimits(capacity = 2, reservedCoreCapacity = 1, pendingPerOwner = 2)).use { h ->
            val blocker = h.messages.sender("test-blocker", MessageGrants(broadcast = true), MessageLane.CORE)
            assertTrue(blocker.broadcast("fill-one") is MessageSubmission.Accepted)
            assertTrue(blocker.broadcast("fill-two") is MessageSubmission.Accepted)
            val returned = PresentationNotice.ReturnToLobby(h.scope, 5, ReturnPresentationState.COMPLETED)
            h.dispatcher.enqueue(returned); h.dispatcher.drain()
            h.dispatcher.enqueue(returned)
            h.messages.drain(); h.flush(); h.flush()
            assertEquals(1, h.game.messageFrames.count { it.second.text == "已返回战役室。" })
            blocker.close()
        }
    }

    @Test fun staleQueuedWelcomeCannotReviveAndReplacementPublicationDiscardsOldText() {
        Harness(9).use { h ->
            val old = h.api.register(PresentationSlot.WELCOME, "welcome") { PresentationOutput("old") }
            (1..9).forEach { h.dispatcher.enqueue(h.welcome(it)) }
            h.flush(); old.close()
            h.api.register(PresentationSlot.WELCOME, "welcome") { PresentationOutput("new") }
            h.now = 1_000_000_000L; h.flush()
            assertEquals(8, h.game.messageFrames.count { it.second.text == "old" })
            assertEquals(1, h.game.messageFrames.count { it.second.text == "new" })
            h.dispatcher.enqueue(h.welcome())
            h.game.generation = MatchGeneration(2)
            h.flush()
            assertEquals(9, h.game.messageFrames.size)
        }
    }

    @Test fun omittedWelcomeDoesNotAddOutputBesideLegacyEventSubscribers() {
        Harness().use { h ->
            h.dispatcher.runtime = RoomPresentationRuntime()
            h.dispatcher.enqueue(h.welcome()); h.flush()
            assertTrue(h.game.messageFrames.isEmpty())
        }
    }
}
