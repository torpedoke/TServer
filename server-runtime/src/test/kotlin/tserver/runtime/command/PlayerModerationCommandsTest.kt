package tserver.runtime.command

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.game.EnginePhase
import tserver.game.GamePorts
import tserver.game.LobbyAction
import tserver.game.MatchGeneration
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.PlayerKickRequest
import tserver.game.PlayerView
import tserver.game.RoomActor
import tserver.game.RoomControl
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

class PlayerModerationCommandsTest {
    @Test
    fun `redirect is console only and reports submission without claiming arrival`() {
        val host = PlayerId("host")
        val harness = harness {
            controller = host
            players = listOf(player(host, slot = 0, joinSequence = 1))
        }
        val denied = harness.execute("redirect 1 example.com 5123", CommandSource.Player(host))
        assertTrue(denied.status != CommandStatus.ACCEPTED)
        assertTrue(harness.room.redirects.isEmpty())
        val submitted = harness.execute("redirect 1 example.com 5123")
        assertEquals(CommandStatus.ACCEPTED, submitted.status)
        assertTrue(submitted.text.contains("尚未确认"))
        assertEquals(host, harness.room.redirects.single().target.player)
        assertEquals("example.com:5123", harness.room.redirects.single().endpoint.wireAddress())
        assertEquals(CommandStatus.INVALID_ARGUMENT, harness.execute("redirect 1 invalid/path 5123").status)
        harness.game.phase = EnginePhase.IN_MATCH
        assertTrue(harness.execute("redirect 1 example.com 5123").status != CommandStatus.ACCEPTED)
        assertEquals(1, harness.room.redirects.size)
    }
    @Test
    fun `players lists online humans and ai with stable numbers flags and slots`() {
        val host = PlayerId("host")
        val guest = PlayerId("guest")
        val watcher = PlayerId("watcher")
        val harness = harness {
            controller = host
            players = listOf(
                player(guest, slot = 4, joinSequence = 20, name = "路人"),
                player(host, slot = 0, joinSequence = 3, name = "房主"),
                player(watcher, slot = -1, joinSequence = 9, name = "观战者", spectator = true),
                player(PlayerId("offline"), slot = 1, joinSequence = 1, name = "已离线", connected = false),
                player(PlayerId("ai"), slot = 2, joinSequence = 2, name = "电脑", remoteHuman = false, ai = true),
                player(PlayerId("host-internal"), slot = 3, joinSequence = 4, name = "内部宿主",
                    remoteHuman = false, ai = null),
            )
        }

        val result = harness.execute("players")

        assertEquals(CommandStatus.SUCCESS, result.status)
        val lines = result.text.lines()
        assertEquals(listOf(
            "#2 电脑 [AI] 槽位：3",
            "#3 房主 [管理员] 槽位：1",
            "#9 观战者 [观战] 槽位：未知",
            "#20 路人 槽位：5",
        ), lines.drop(1))
        assertFalse(result.text.contains("已离线"))
        assertFalse(result.text.contains("内部宿主"))
    }

    @Test
    fun `removeai submits a lobby removal for the numbered online ai`() {
        val host = PlayerId("host")
        val guest = PlayerId("guest")
        val ai = PlayerId("ai")
        val harness = harness {
            controller = host
            players = listOf(
                player(host, slot = 0, joinSequence = 1, name = "房主"),
                player(ai, slot = 1, joinSequence = 2, name = "电脑", remoteHuman = false, ai = true),
                player(guest, slot = 2, joinSequence = 3, name = "访客"),
            )
        }

        val console = harness.execute("removeai 2")

        assertEquals(CommandStatus.ACCEPTED, console.status)
        assertEquals("已提交移除 AI 请求。", console.text)
        val consoleRequest = harness.game.lobbyActions.single()
        assertEquals(RoomActor.Server, consoleRequest.actor)
        assertEquals(MatchGeneration(1), consoleRequest.generation)
        assertEquals(LobbyAction.RemovePlayer(ai), consoleRequest.action)

        val controller = harness.execute("removeai #2", CommandSource.Player(host))

        assertEquals(CommandStatus.ACCEPTED, controller.status)
        val controllerRequest = harness.game.lobbyActions.last()
        assertEquals(RoomActor.Player(host), controllerRequest.actor)
        assertEquals(LobbyAction.RemovePlayer(ai), controllerRequest.action)
        assertEquals(2, harness.game.lobbyActions.size)
    }

    @Test
    fun `removeai refuses human numbers while kick keeps refusing ai`() {
        val host = PlayerId("host")
        val target = PlayerId("target")
        val ai = PlayerId("ai")
        val harness = harness {
            controller = host
            players = listOf(
                player(host, slot = 0, joinSequence = 1, name = "房主"),
                player(target, slot = 1, joinSequence = 2, name = "真人"),
                player(ai, slot = 2, joinSequence = 3, name = "电脑", remoteHuman = false, ai = true),
                player(PlayerId("fake-ai"), slot = 3, joinSequence = 4, name = "伪装", remoteHuman = true, ai = true),
            )
        }

        val human = harness.execute("removeai 2")
        assertEquals(CommandStatus.INVALID_ARGUMENT, human.status)
        assertTrue(human.text.contains("在线 AI"), human.text)

        // 标了 ai 但仍带远程连接的对象不是可移除的 AI，不能被编号命中。
        val disguised = harness.execute("removeai 4")
        assertEquals(CommandStatus.INVALID_ARGUMENT, disguised.status)
        assertTrue(disguised.text.contains("在线 AI"), disguised.text)
        assertTrue(harness.game.lobbyActions.isEmpty())
        assertTrue(harness.room.kicks.isEmpty())

        val kickAi = harness.execute("kick 3")
        assertEquals(CommandStatus.INVALID_ARGUMENT, kickAi.status)
        assertTrue(kickAi.text.contains("在线真人玩家"), kickAi.text)
        assertTrue(harness.room.kicks.isEmpty())
    }

    @Test
    fun `removeai requires controller authority and room lobby phase`() {
        val host = PlayerId("host")
        val guest = PlayerId("guest")
        val ai = PlayerId("ai")
        val harness = harness {
            controller = host
            players = listOf(
                player(host, slot = 0, joinSequence = 1, name = "房主"),
                player(guest, slot = 1, joinSequence = 2, name = "访客"),
                player(ai, slot = 2, joinSequence = 3, name = "电脑", remoteHuman = false, ai = true),
            )
        }

        val denied = harness.execute("removeai 3", CommandSource.Player(guest))
        assertEquals(CommandStatus.DENIED, denied.status)
        assertTrue(denied.text.contains("没有执行此命令的权限"))
        assertTrue(harness.game.lobbyActions.isEmpty())

        harness.game.phase = EnginePhase.IN_MATCH
        val inMatch = harness.execute("removeai 3")
        assertEquals(CommandStatus.DENIED, inMatch.status)
        assertTrue(inMatch.text.contains("removeai不可用"), inMatch.text)
        assertTrue(harness.game.lobbyActions.isEmpty())

        harness.game.phase = EnginePhase.LOBBY
        assertEquals(CommandStatus.ACCEPTED, harness.execute("removeai 3").status)
        assertEquals(1, harness.game.lobbyActions.size)
    }

    @Test
    fun `queued removeai becomes stale on a new generation and rejects a replaced target`() {
        val ai = PlayerId("ai")
        val harness = harness {
            players = listOf(player(ai, slot = 1, joinSequence = 2, name = "电脑", remoteHuman = false, ai = true))
        }
        val invocation = harness.invocation(CommandSource.Console)
        assertEquals(CommandStatus.ACCEPTED, harness.dispatcher.submit("removeai 2", invocation).status)

        harness.game.generation = MatchGeneration(2)
        harness.dispatcher.drain()

        assertEquals(CommandStatus.STALE, harness.replies.single().status)
        assertTrue(harness.replies.single().text.contains("代次已过期"))
        assertTrue(harness.game.lobbyActions.isEmpty())

        val replacement = PlayerId("replacement")
        harness.replies.clear()
        harness.game.players = listOf(player(ai, slot = 1, joinSequence = 2, name = "电脑",
            remoteHuman = false, ai = true).copy(generation = MatchGeneration(2)))
        val requeued = harness.invocation(CommandSource.Console)
        assertEquals(CommandStatus.ACCEPTED, harness.dispatcher.submit("removeai 2", requeued).status)
        harness.game.players = listOf(player(replacement, slot = 1, joinSequence = 2, name = "新真人")
            .copy(generation = MatchGeneration(2)))
        harness.dispatcher.drain()

        assertEquals(CommandStatus.INVALID_ARGUMENT, harness.replies.single().status)
        assertTrue(harness.replies.single().text.contains("不再是可移除的在线 AI"))
        assertTrue(harness.game.lobbyActions.isEmpty())
    }

    @Test
    fun `removeai diagnoses a missing number like other numbered commands`() {
        val ai = PlayerId("ai")
        val harness = harness {
            players = listOf(player(ai, slot = 1, joinSequence = 2, name = "电脑", remoteHuman = false, ai = true))
        }

        val missing = harness.execute("removeai")
        assertEquals(CommandStatus.INVALID_ARGUMENT, missing.status)
        assertTrue(missing.text.contains("缺少参数：第 1 个参数「编号」"))

        for (invalid in listOf("abc", "0", "-1", "99")) {
            val result = harness.execute("removeai $invalid")
            assertEquals(CommandStatus.INVALID_ARGUMENT, result.status, invalid)
        }
        assertTrue(harness.game.lobbyActions.isEmpty())
    }

    @Test
    fun `ordinary player can inspect the roster but cannot kick`() {
        val host = PlayerId("host")
        val guest = PlayerId("guest")
        val target = PlayerId("target")
        val harness = harness {
            controller = host
            players = listOf(
                player(host, slot = 0, joinSequence = 1, name = "房主"),
                player(guest, slot = 1, joinSequence = 2, name = "访客"),
                player(target, slot = 2, joinSequence = 3, name = "目标"),
            )
        }

        assertEquals(CommandStatus.SUCCESS, harness.execute("players", CommandSource.Player(guest)).status)
        val denied = harness.execute("kick 3", CommandSource.Player(guest))
        assertEquals(CommandStatus.DENIED, denied.status)
        assertTrue(denied.text.contains("没有执行此命令的权限"))
        assertTrue(harness.room.kicks.isEmpty())
    }

    @Test
    fun `console and controller can submit a kick with bound target and reasons`() {
        val host = PlayerId("host")
        val target = PlayerId("target")
        val guest = PlayerId("guest")
        val harness = harness {
            controller = host
            players = listOf(
                player(host, slot = 0, joinSequence = 1),
                player(target, slot = 1, joinSequence = 2),
                player(guest, slot = 2, joinSequence = 3),
            )
        }

        val console = harness.execute("kick 2")
        assertEquals(CommandStatus.ACCEPTED, console.status)
        assertEquals("已提交踢出请求。", console.text)
        assertFalse(console.text.contains("断开"))
        assertFalse(console.text.contains("菜单"))
        assertEquals(RoomActor.Server, harness.room.kicks[0].actor)
        assertEquals(target, harness.room.kicks[0].target)
        assertEquals("管理员将你移出了房间。", harness.room.kicks[0].reason)

        val controller = harness.execute("kick #3 恶意 刷屏", CommandSource.Player(host))
        assertEquals(CommandStatus.ACCEPTED, controller.status)
        assertEquals(RoomActor.Player(host), harness.room.kicks[1].actor)
        assertEquals(guest, harness.room.kicks[1].target)
        assertEquals("恶意 刷屏", harness.room.kicks[1].reason)
    }

    @Test
    fun `queued kick is denied when the player loses controller authority`() {
        val host = PlayerId("host")
        val guest = PlayerId("guest")
        val target = PlayerId("target")
        val harness = harness {
            controller = host
            players = listOf(
                player(host, slot = 0, joinSequence = 1),
                player(target, slot = 1, joinSequence = 2),
                player(guest, slot = 2, joinSequence = 3),
            )
        }

        val invocation = harness.invocation(CommandSource.Player(host))
        assertEquals(CommandStatus.ACCEPTED, harness.dispatcher.submit("kick 2 排队后换房主", invocation).status)
        harness.game.controller = guest
        harness.dispatcher.drain()

        assertEquals(CommandStatus.DENIED, harness.replies.single().status)
        assertTrue(harness.replies.single().text.contains("执行权限已失效"))
        assertTrue(harness.room.kicks.isEmpty())
    }

    @Test
    fun `queued kick retains the original player id after same number reconnect`() {
        val original = PlayerId("original")
        val replacement = PlayerId("replacement")
        val harness = harness {
            players = listOf(
                player(original, slot = 2, joinSequence = 8, name = "原连接"),
            )
        }
        val invocation = harness.invocation(CommandSource.Console)
        assertEquals(CommandStatus.ACCEPTED, harness.dispatcher.submit("kick 8 排队期间重连", invocation).status)

        harness.game.players = listOf(
            player(replacement, slot = 2, joinSequence = 8, name = "新连接"),
        )
        harness.dispatcher.drain()

        assertEquals(CommandStatus.INVALID_ARGUMENT, harness.replies.single().status)
        assertTrue(harness.replies.single().text.contains("目标已离线"))
        assertTrue(harness.room.kicks.isEmpty())
    }

    @Test
    fun `kick diagnoses missing invalid out of range and overlong reasons`() {
        val target = PlayerId("target")
        val harness = harness {
            players = listOf(player(target, slot = 9, joinSequence = 2))
        }

        val missing = harness.execute("kick")
        assertEquals(CommandStatus.INVALID_ARGUMENT, missing.status)
        assertTrue(missing.text.contains("缺少参数：第 1 个参数「编号」"))

        for (invalid in listOf("abc", "0", "-1", "9", "999")) {
            val result = harness.execute("kick $invalid")
            assertEquals(CommandStatus.INVALID_ARGUMENT, result.status, invalid)
            assertTrue(result.text.contains("加入编号"), result.text)
        }
        val tooLong = harness.execute("kick 2 " + "原".repeat(257))
        assertEquals(CommandStatus.INVALID_ARGUMENT, tooLong.status)
        assertTrue(tooLong.text.contains("256"))

        val boundary = harness.execute("kick 2 " + "原".repeat(256))
        assertEquals(CommandStatus.ACCEPTED, boundary.status)
        assertEquals(256, harness.room.kicks.single().reason.length)
        assertTrue(harness.room.kicks.single().reason.none { it.isISOControl() })
    }

    @Test
    fun `queued command from an old generation is reported as stale`() {
        val target = PlayerId("target")
        val harness = harness {
            players = listOf(player(target, slot = 0, joinSequence = 1))
        }
        val invocation = harness.invocation(CommandSource.Console)
        assertEquals(CommandStatus.ACCEPTED, harness.dispatcher.submit("players", invocation).status)

        harness.game.generation = MatchGeneration(2)
        harness.dispatcher.drain()

        assertEquals(CommandStatus.STALE, harness.replies.single().status)
        assertTrue(harness.replies.single().text.contains("代次已过期"))
    }

    @Test
    fun `players and kick work in both lobby and match while ready rejects them`() {
        val target = PlayerId("target")
        val harness = harness {
            players = listOf(player(target, slot = 0, joinSequence = 1, name = "目标"))
        }

        assertEquals(CommandStatus.SUCCESS, harness.execute("players").status)
        assertEquals(CommandStatus.ACCEPTED, harness.execute("kick 1 第一局").status)

        harness.game.phase = EnginePhase.IN_MATCH
        assertEquals(CommandStatus.SUCCESS, harness.execute("players").status)
        assertEquals(CommandStatus.ACCEPTED, harness.execute("kick 1 对局中").status)

        harness.game.phase = EnginePhase.READY
        val denied = harness.execute("players")
        assertEquals(CommandStatus.DENIED, denied.status)
        assertTrue(denied.text.contains("不可用"))
        assertEquals(2, harness.room.kicks.size)
    }

    @Test
    fun `player pages contain five entries and reject a page past the end`() {
        val harness = harness {
            players = (1L..7L).map { number ->
                player(PlayerId("p$number"), slot = number.toInt(), joinSequence = number,
                    name = "玩家$number")
            }
        }

        val first = harness.execute("players 1")
        val second = harness.execute("players 2")
        assertEquals(CommandStatus.SUCCESS, first.status)
        assertEquals(6, first.text.lines().size)
        assertEquals(listOf("#1", "#2", "#3", "#4", "#5"),
            first.text.lines().drop(1).map { it.substringBefore(' ') })
        assertEquals(3, second.text.lines().size)
        assertEquals(listOf("#6", "#7"), second.text.lines().drop(1).map { it.substringBefore(' ') })

        val pastEnd = harness.execute("players 3")
        assertEquals(CommandStatus.INVALID_ARGUMENT, pastEnd.status)
        assertTrue(pastEnd.text.contains("页码超出范围：1 到 2"))
    }

    private fun harness(configure: FakeGame.() -> Unit = {}): Harness =
        Harness(FakeGame().apply {
            phase = EnginePhase.LOBBY
            configure()
        })

    private fun player(
        id: PlayerId,
        slot: Int,
        joinSequence: Long,
        name: String? = id.value,
        connected: Boolean = true,
        remoteHuman: Boolean = true,
        ai: Boolean? = false,
        spectator: Boolean = false,
    ) = PlayerView(
        id = id,
        generation = MatchGeneration(1),
        slot = slot,
        connected = connected,
        remoteHuman = remoteHuman,
        joinSequence = joinSequence,
        name = name,
        ai = ai,
        spectator = spectator,
    )

    private class Harness(val game: FakeGame) {
        val room = RecordingRoom(game)
        private val session = GameSession(GamePorts(game, game, game, room))
        private val registry = CommandRegistry()
        val replies = mutableListOf<CommandMessage>()
        private val permissions = CommandPermissionPolicy { invocation, permission ->
            when (val source = invocation.source) {
                CommandSource.Console -> true
                is CommandSource.Player -> {
                    val snapshot = game.snapshot()
                    val online = snapshot.players.any {
                        it.id == source.id && it.connected && it.remoteHuman
                    }
                    online && when (permission) {
                        "tserver.room.players.view" -> true
                        "tserver.room.kick", "tserver.room.removeai" -> snapshot.controller == source.id
                        else -> false
                    }
                }
            }
        }
        private val guard = object : CommandExecutionGuard {
            override fun rejection(invocation: CommandInvocation): CommandMessage? {
                val report = session.report()
                return when {
                    report.phase == EnginePhase.DESTROYED ->
                        CommandMessage(CommandStatus.STALE, "服务端已关闭")
                    invocation.scope == null ||
                        invocation.scope != CommandScope(report.sessionId, report.generation) ->
                        CommandMessage(CommandStatus.STALE, "会话或对局代次已过期，请重新输入")
                    else -> null
                }
            }

            override fun rejection(
                invocation: CommandInvocation,
                definition: CommandDefinition,
            ): CommandMessage? {
                rejection(invocation)?.let { return it }
                if (definition.phases.isEmpty() || session.phase() in definition.phases) return null
                return CommandMessage(CommandStatus.DENIED, "${definition.name}不可用：当前阶段不允许。")
            }
        }
        val dispatcher = CommandDispatcher(registry, permissions, guard, CommandAdmissionPolicy { true })

        init {
            registerPlayerModerationCommands(registry, session)
        }

        fun invocation(source: CommandSource) =
            CommandInvocation(source, CommandScope(game.report().sessionId, game.generation),
                CommandReply { replies += it })

        fun execute(text: String, source: CommandSource = CommandSource.Console): CommandMessage {
            replies.clear()
            dispatcher.submit(text, invocation(source))
            dispatcher.drain()
            return replies.single()
        }
    }

    private class RecordingRoom(game: FakeGame) : RoomControl by game {
        val kicks = mutableListOf<PlayerKickRequest>()
        val redirects = mutableListOf<tserver.game.ConnectionRedirectRequest>()

        override fun redirectConnection(request: tserver.game.ConnectionRedirectRequest): tserver.room.RedirectSubmission {
            redirects += request
            return tserver.room.RedirectSubmission.Submitted
        }

        override fun kickPlayer(request: PlayerKickRequest): OperationResult {
            kicks += request
            return OperationResult.Accepted
        }
    }
}
