package tserver.plugins.autostart

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger

class AutoStartPluginTest {
    @Test
    fun `default is off and generated config is readable UTF8`(@TempDir dir: Path) {
        val run = Running(dir, null)
        run.observe()
        run.now = 30_000_000_000L
        run.observe()
        assertEquals(0, run.context.starts)
        assertTrue(Files.readString(dir.resolve("auto-start.properties")).contains("真人参战"))
    }

    @Test
    fun `full roster starts once at deadline without sleep`(@TempDir dir: Path) {
        val run = Running(dir)
        run.observe()
        run.now = 9_999_999_999L
        run.observe()
        assertEquals(0, run.context.starts)
        run.now++
        repeat(5) { run.observe() }
        assertEquals(1, run.context.starts)
        assertEquals(1, run.context.messagesSent.count { it.text.contains("人数已达标") })
    }

    @Test
    fun `full roster waits for every sync reservation before beginning countdown`(@TempDir dir: Path) {
        val run = Running(dir)
        run.observe(syncPending = 2)
        run.now = 30_000_000_000L
        run.observe(syncPending = 1)
        assertEquals(0, run.context.starts)
        assertTrue(run.context.messagesSent.isEmpty(), "同步占位不能启动或填充真人倒计时")
        assertTrue(run.command("status").text.contains("等待模组同步占位释放或完成注册（1 条）"))
        run.observe(syncPending = 0)
        run.now = 39_999_999_999L
        run.observe()
        assertEquals(0, run.context.starts)
        run.now++
        run.observe()
        assertEquals(1, run.context.starts)
    }

    @Test
    fun `new sync cancels active countdown and same roster gets a complete new countdown`(@TempDir dir: Path) {
        val run = Running(dir)
        run.observe()
        run.now = 9_000_000_000L
        repeat(3) { run.observe(syncPending = 1) }
        run.now = 100_000_000_000L
        run.observe(syncPending = 1)
        assertEquals(0, run.context.starts)
        assertEquals(1, run.context.messagesSent.count { it.text.contains("1 条模组同步占位") })
        run.observe()
        run.now = 109_999_999_999L
        run.observe()
        assertEquals(0, run.context.starts)
        run.now++
        run.observe()
        assertEquals(1, run.context.starts)
        assertEquals(2, run.context.messagesSent.count { it.text.contains("人数已达标") })
    }

    @Test
    fun `sync change clears rejected start suppression for unchanged roster`(@TempDir dir: Path) {
        val run = Running(dir)
        run.context.startResult = RoomStartResult.STALE
        run.observe()
        run.now = 10_000_000_000L
        run.observe()
        assertEquals(1, run.context.starts)
        run.context.startResult = RoomStartResult.ACCEPTED
        run.observe(syncPending = 1)
        run.now = 20_000_000_000L
        run.observe()
        run.now = 29_999_999_999L
        run.observe()
        assertEquals(1, run.context.starts)
        run.now++
        run.observe()
        assertEquals(2, run.context.starts, "同步结束后不应要求房主手动 autostart on")
    }

    @Test
    fun `AI spectators disconnected and unknown players do not fill a room`(@TempDir dir: Path) {
        val run = Running(dir)
        val human = player("one")
        val excluded = listOf(player("AI").copy(remoteHuman = false, ai = true),
            player("spectator").copy(spectator = true), player("offline").copy(connected = false),
            player("unknownAI").copy(ai = null), player("unknownSpectator").copy(spectator = null))
        run.observe(listOf(human) + excluded)
        run.now = 20_000_000_000L
        run.observe(listOf(human) + excluded)
        assertEquals(0, run.context.starts)
        assertTrue(run.context.messagesSent.isEmpty())
    }

    @Test
    fun `leaving cancels and refill gets a fresh countdown`(@TempDir dir: Path) {
        val run = Running(dir)
        run.observe()
        run.now = 9_000_000_000L
        run.observe(listOf(player("one")))
        run.observe()
        run.now = 10_000_000_000L
        run.observe()
        assertEquals(0, run.context.starts)
        run.now = 19_000_000_000L
        run.observe()
        assertEquals(1, run.context.starts)
        assertTrue(run.context.messagesSent.any { it.text.contains("人数不足") })
    }

    @Test
    fun `replacement while full resets countdown`(@TempDir dir: Path) {
        val run = Running(dir)
        run.observe()
        run.now = 9_000_000_000L
        val replacement = listOf(player("one"), player("three"))
        run.observe(replacement)
        run.now = 10_000_000_000L
        run.observe(replacement)
        assertEquals(0, run.context.starts)
        run.now = 19_000_000_000L
        run.observe(replacement)
        assertEquals(1, run.context.starts)
    }

    @Test
    fun `manual start and return clear previous countdown`(@TempDir dir: Path) {
        val run = Running(dir)
        run.observe()
        run.now = 9_000_000_000L
        run.observe(phase = RoomPhase.IN_MATCH)
        run.now = 30_000_000_000L
        run.observe(generation = 2)
        run.now = 39_000_000_000L
        run.observe(generation = 2)
        assertEquals(0, run.context.starts)
        run.now = 40_000_000_000L
        run.observe(generation = 2)
        assertEquals(1, run.context.starts)
        assertEquals(2, run.context.requested!!.scope.generation)
    }

    @Test
    fun `cancel holds full roster until explicitly resumed`(@TempDir dir: Path) {
        val run = Running(dir)
        run.observe()
        run.command("cancel")
        run.now = 30_000_000_000L
        run.observe()
        assertEquals(0, run.context.starts)
        run.command("on")
        run.observe()
        run.now = 40_000_000_000L
        run.observe()
        assertEquals(1, run.context.starts)
    }

    @Test
    fun `off cancels and disable revokes observer and command`(@TempDir dir: Path) {
        val run = Running(dir)
        run.observe()
        run.command("off")
        run.now = 30_000_000_000L
        run.observe()
        assertEquals(0, run.context.starts)
        run.plugin.onDisable()
        assertNull(run.context.listener)
        assertNull(run.context.handler)
    }

    @Test
    fun `rejected start is not retried until host resumes`(@TempDir dir: Path) {
        val run = Running(dir)
        run.context.startResult = RoomStartResult.FAILED
        run.observe()
        run.now = 10_000_000_000L
        repeat(10) { run.observe() }
        assertEquals(1, run.context.starts)
        assertTrue(run.context.messagesSent.any { it.text.contains("未成功提交") })
    }

    @Test
    fun `explicit resume after each start result gives unchanged roster a fresh countdown`(@TempDir dir: Path) {
        for (result in RoomStartResult.entries) {
            val run = Running(dir)
            run.context.startResult = result
            run.observe()
            run.now = 10_000_000_000L
            run.observe()
            assertEquals(1, run.context.starts)
            run.command("on")
            assertDoesNotThrow { run.observe() }
            run.now = 19_999_999_999L
            run.observe()
            assertEquals(1, run.context.starts, "恢复后必须给出完整倒计时：$result")
            run.now++
            run.observe()
            assertEquals(2, run.context.starts, "同一名单应能显式重试：$result")
            run.plugin.onDisable()
        }
    }

    @Test
    fun `zero countdown starts immediately and invalid config fails before registering`(@TempDir dir: Path) {
        val run = Running(dir, "enabled=true\nplayers=2\ncountdownSeconds=0\n")
        run.observe()
        assertEquals(1, run.context.starts)
        for (config in listOf("players=1", "enabled=yes", "countdownSeconds=-1", "players=oops")) {
            Files.writeString(dir.resolve("auto-start.properties"), config)
            val context = TestContext(dir)
            assertThrows(IllegalStateException::class.java) { AutoStartPlugin().onEnable(context) }
            assertNull(context.handler)
        }
    }

    @Test
    fun `observer registration failure rolls back command`(@TempDir dir: Path) {
        val context = TestContext(dir)
        context.failSubscribe = true
        assertThrows(IllegalStateException::class.java) { AutoStartPlugin().onEnable(context) }
        assertNull(context.handler)
    }

    private class Running(dir: Path, config: String? = "enabled=true\nplayers=2\ncountdownSeconds=10\n") {
        var now = 0L
        val context = TestContext(dir)
        val plugin = AutoStartPlugin { now }
        init {
            if (config != null) Files.writeString(dir.resolve("auto-start.properties"), config)
            plugin.onEnable(context)
        }
        fun observe(players: List<AutomationPlayer> = listOf(player("one"), player("two")),
                    phase: RoomPhase = RoomPhase.LOBBY, generation: Long = 1, syncPending: Int = 0) {
            context.listener!!.observe(AutomationSnapshot(MessageScope("session", "instance", generation, phase),
                players, controller = null, syncPending = syncPending))
        }
        fun command(action: String) = context.handler!!.execute(object : CommandCall {
            override fun argument(name: String) = action
            override val room: RoomActions get() = error("not used")
        })
    }

    private class TestContext(override val dataDirectory: Path) : PluginContext {
        override val logger = Logger.getAnonymousLogger()
        var handler: PluginCommandHandler? = null
        var listener: RoomAutomationListener? = null
        var starts = 0
        var requested: AutomationSnapshot? = null
        var startResult = RoomStartResult.ACCEPTED
        var failSubscribe = false
        val messagesSent = mutableListOf<RoomMessage>()
        override val commands = object : PluginCommands {
            override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration {
                assertEquals(CommandAccess.ROOM_CONTROLLER, command.access)
                this@TestContext.handler = handler
                return Registration { this@TestContext.handler = null }
            }
        }
        override val roomAutomation = object : PluginRoomAutomation {
            override fun subscribe(listener: RoomAutomationListener): Registration {
                if (failSubscribe) error("test subscription failure")
                this@TestContext.listener = listener
                return Registration { this@TestContext.listener = null }
            }
            override fun requestStart(snapshot: AutomationSnapshot): RoomStartResult {
                requested = snapshot
                starts++
                return startResult
            }
        }
        override val messages = object : PluginMessages {
            override fun toPlayer(target: MessageTarget, message: RoomMessage): PluginMessageSubmission = error("not used")
            override fun toRoom(message: RoomMessage): PluginMessageSubmission {
                messagesSent += message
                return PluginMessageSubmission.Accepted(1, CompletableFuture.completedFuture(
                    PluginMessageReport(1, PluginMessageStatus.SUBMITTED, emptyList())))
            }
        }
    }

    companion object {
        private fun player(id: String) = AutomationPlayer(id, 0, true, true, false, false)
    }
}
