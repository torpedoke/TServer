package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tserver.game.*
import tserver.runtime.message.*

class AdminMessageCommandsTest {
    @ParameterizedTest
    @ValueSource(strings = ["say 测试公告", "tell #2 测试私聊"])
    fun consoleAndControllerCanQueueButRegularPlayersCannotForgeServer(text: String) {
        for (kind in listOf("console", "controller", "guest")) AdminCommandFixture().use { f ->
            val source = when (kind) {
                "console" -> CommandSource.Console
                "controller" -> CommandSource.Player(f.host)
                else -> CommandSource.Player(f.guest)
            }
            val response = f.execute(text, source)
            assertEquals(if (kind == "guest") CommandStatus.DENIED else CommandStatus.ACCEPTED, response.status)
            assertTrue(f.game.messageFrames.isEmpty(), "Command acceptance only queues messages")
            if (kind != "guest") {
                assertTrue(response.text.contains("已入队"), response.text)
                assertTrue(response.text.contains("不证明客户端收到"), response.text)
            }
            f.messages.drain()
            if (kind == "guest") assertTrue(f.game.messageFrames.isEmpty()) else assertFalse(f.game.messageFrames.isEmpty())
            assertTrue(f.game.chats.isEmpty(), "Must use SessionMessages, never raw sendChat")
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun tellIsExactDirectConnectionAndDispatchReceiptOnlyClaimsTransportSubmission() {
        AdminCommandFixture().use { f ->
            val response = f.execute("tell #2 这是一条中文 私聊")
            assertEquals(CommandStatus.ACCEPTED, response.status)
            assertTrue(f.game.messageFrames.isEmpty())
            f.messages.drain()
            assertEquals(setOf(f.guest), f.game.messageFrames.map { it.first.player }.toSet())
            assertTrue(f.game.messageFrames.single().second.text.contains("中文 私聊"))
            assertEquals(2, f.replies.size)
            val completed = f.replies.last()
            assertEquals(CommandStatus.ACCEPTED, completed.status)
            assertTrue(completed.text.contains("SUBMITTED"), completed.text)
            assertTrue(completed.text.contains("传输已提交"), completed.text)
            assertTrue(completed.text.contains("不证明客户端收到"), completed.text)
        }
    }

    @Test
    fun queuedTellDoesNotFollowAReplacementOrAnAdapterInstanceChange() {
        for (mode in listOf("id", "join", "slot", "instance", "generation")) AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.commands.dispatcher.submit("tell #2 私聊", f.invocation()).status)
            when (mode) {
                "id" -> f.replace(f.guest) { it.copy(id = PlayerId("replacement")) }
                "join" -> f.replace(f.guest) { it.copy(joinSequence = 90) }
                "slot" -> f.replace(f.guest) { it.copy(slot = 5) }
                "instance" -> f.game.messageInstanceId = "new-instance"
                else -> f.game.generation = MatchGeneration(2)
            }
            f.commands.dispatcher.drain()
            assertEquals(CommandStatus.STALE, f.replies.single().status, mode)
            f.messages.drain()
            assertTrue(f.game.messageFrames.isEmpty(), mode)
        }
    }

    @Test
    fun acceptedDirectMessageDropsIfTargetDisconnectsBeforeDispatchAndNeverBroadcasts() {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.execute("tell #2 私聊").status)
            f.game.players = f.game.players.filterNot { it.id == f.guest }
            f.messages.drain()
            assertTrue(f.game.messageFrames.isEmpty())
            val report = f.replies.last()
            assertEquals(CommandStatus.FAILED, report.status)
            assertTrue(report.text.contains("STALE_TARGET"), report.text)
            assertTrue(f.game.chats.isEmpty())
        }
    }

    @Test
    fun stageBoundMessageCannotLeakIntoNextMatchOrReplacementInstance() {
        for (mode in listOf("phase", "generation", "instance")) AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.execute("say 战役室公告").status)
            when (mode) {
                "phase" -> f.game.phase = EnginePhase.IN_MATCH
                "generation" -> f.game.generation = MatchGeneration(2)
                else -> f.game.messageInstanceId = "replacement-instance"
            }
            f.messages.drain()
            assertTrue(f.game.messageFrames.isEmpty(), mode)
            assertEquals(CommandStatus.FAILED, f.replies.last().status, mode)
        }
    }

    @Test
    fun offlineRoomHasAnEmptyReceiptInsteadOfFakeDeliveredSuccess() {
        AdminCommandFixture().use { f ->
            f.game.players = emptyList()
            assertEquals(CommandStatus.ACCEPTED, f.execute("say 空房间公告").status)
            f.messages.drain()
            val report = f.replies.last()
            assertEquals(CommandStatus.FAILED, report.status)
            assertTrue(report.text.contains("EMPTY"), report.text)
            assertTrue(report.text.contains("无在线接收目标"), report.text)
            assertTrue(f.game.messageFrames.isEmpty())
        }
    }

    @Test
    fun transportFailureAndQueueOrSenderLimitsAreReportedWithoutFallbackBroadcast() {
        AdminCommandFixture().use { f ->
            f.game.rejectMessageTargets = true
            assertEquals(CommandStatus.ACCEPTED, f.execute("tell #2 私聊").status)
            f.messages.drain()
            assertEquals(CommandStatus.FAILED, f.replies.last().status)
            assertTrue(f.replies.last().text.contains("STALE_TARGET"), f.replies.last().text)
            assertTrue(f.game.messageFrames.isEmpty())
        }
        AdminCommandFixture(MessageLimits(capacity = 2, reservedCoreCapacity = 1, pendingPerOwner = 1)).use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.execute("say 第一条").status)
            val full = f.execute("say 第二条")
            assertEquals(CommandStatus.BUSY, full.status)
            assertTrue(full.text.contains("QUEUE_FULL"), full.text)
        }
        AdminCommandFixture(MessageLimits(maxOwners = 1)).use { f ->
            val busy = f.execute("say 没有额外发送者容量")
            assertEquals(CommandStatus.BUSY, busy.status)
            assertTrue(f.game.messageFrames.isEmpty())
            assertEquals(CommandStatus.SUCCESS, f.execute("status").status, "Core command replies remain available")
        }
    }

    @Test
    fun senderQuotaAndClosedServiceNeverClaimSuccessfulQueueing() {
        AdminCommandFixture(MessageLimits(requestsPerSecond = 1)).use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.execute("say 第一条").status)
            val limited = f.execute("tell #2 第二条")
            assertEquals(CommandStatus.BUSY, limited.status)
            assertTrue(limited.text.contains("RATE_LIMITED"))
        }
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.execute("say 第一条").status)
            f.messages.close()
            val closed = f.execute("say 关闭后的公告")
            assertEquals(CommandStatus.STALE, closed.status)
            assertTrue(closed.text.contains("SERVICE_CLOSED"), closed.text)
        }
    }

    @Test
    fun senderIsRevokedWhenCommandsCloseAndNoBusinessPollingIsIntroduced() {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.execute("say 待发送").status)
            f.commands.close()
            f.messages.drain()
            assertTrue(f.game.messageFrames.isEmpty())
            assertEquals(CommandStatus.FAILED, f.replies.last().status)
            assertTrue(f.replies.last().text.contains("OWNER_CLOSED"), f.replies.last().text)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["say", "say \"\"", "tell", "tell #2", "tell #3 不发给AI", "tell #99 无目标", "tell #0 错编号"])
    fun invalidInputAndNonHumanTargetsNeverQueue(text: String) {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute(text).status, text)
            f.messages.drain()
            assertTrue(f.game.messageFrames.isEmpty())
        }
    }

    @Test
    fun excessiveTextAndControlCharactersAreRejected() {
        for (text in listOf("say " + "x".repeat(901), "say " + "x".repeat(2049), "say \"abc\tdef\"", "say abc\ndef")) AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute(text).status)
            f.messages.drain()
            assertTrue(f.game.messageFrames.isEmpty())
        }
    }

    @Test
    fun unquotedTabIsACommandSeparatorAndNormalizesToOneSpace() {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.execute("tell #2 abc\tdef").status)
            f.messages.drain()
            assertEquals("abc def", f.game.messageFrames.single().second.text)
        }
    }
}
