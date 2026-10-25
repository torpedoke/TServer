package tserver.launcher

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.command.*

class HostConsoleCommandsTest {
    private class Room : HostedRoom {
        var closed = false
        override fun open() = OperationResult.Accepted
        override fun close(): OperationResult { closed = true; return OperationResult.Accepted }
        override fun isCloseConfirmed() = closed
    }

    @Test
    fun `player cannot submit host controls and queued commands expire when room changes`() {
        val host = RoomHost { Room() }
        host.open()
        var scope = CommandScope(SessionId("host-1"), MatchGeneration(0))
        val replies = mutableListOf<CommandMessage>()
        HostConsoleCommands(host) { scope }.use { controls ->
            fun invocation(source: CommandSource) = CommandInvocation(source, scope, CommandReply { replies += it })
            assertEquals(CommandStatus.DENIED, controls.dispatcher.submit("room close",
                invocation(CommandSource.Player(PlayerId("someone")))).status)
            assertEquals(HostState.OPEN, host.state)
            controls.dispatcher.submit("room close", invocation(CommandSource.Console))
            controls.dispatcher.submit("room open", invocation(CommandSource.Console))
            controls.dispatcher.drain(1)
            assertEquals(HostState.CLOSED, host.state)
            scope = CommandScope(SessionId("host-2"), MatchGeneration(0))
            controls.dispatcher.drain(1)
            assertEquals(CommandStatus.STALE, replies.last().status)
            assertEquals(HostState.CLOSED, host.state)
            controls.dispatcher.submit("room open", invocation(CommandSource.Console))
            controls.dispatcher.drain(1)
            assertEquals(HostState.OPEN, host.state)
        }
    }

    @Test
    fun `controls reject extra arguments without destroying room`() {
        val host = RoomHost { Room() }
        host.open()
        val scope = CommandScope(SessionId("host-1"), MatchGeneration(0))
        HostConsoleCommands(host) { scope }.use { controls ->
            val result = controls.dispatcher.submit("room restart unexpected",
                CommandInvocation(CommandSource.Console, scope, CommandReply {}))
            assertEquals(CommandStatus.INVALID_ARGUMENT, result.status)
            controls.dispatcher.drain()
            assertEquals(HostState.OPEN, host.state)
            assertTrue(controls.handles("TSERVER:ROOM close"))
            assertFalse(controls.handles("map list"))
        }
    }

    @Test
    fun `server restart requires launcher support and console permission`() {
        val host = RoomHost { Room() }.apply { open() }
        val scope = CommandScope(SessionId("host-1"), MatchGeneration(0))
        val replies = mutableListOf<CommandMessage>()
        val console = CommandInvocation(CommandSource.Console, scope, CommandReply { replies += it })
        HostConsoleCommands(host) { scope }.use { controls ->
            controls.dispatcher.submit("server restart", console)
            controls.dispatcher.drain()
            assertEquals(CommandStatus.FAILED, replies.last().status)
            assertTrue("没有 launcher" in replies.last().text)
            assertEquals(HostState.OPEN, host.state)
        }
        var restarts = 0
        HostConsoleCommands(host, { host.shutdown().also { if (it == OperationResult.Accepted) restarts++ } }) { scope }.use { controls ->
            controls.dispatcher.submit("server restart", console.copy(source = CommandSource.Player(PlayerId("guest"))))
            controls.dispatcher.drain()
            assertEquals(CommandStatus.DENIED, replies.last().status)
            assertEquals(0, restarts)
            controls.dispatcher.submit("server restart extra", console)
            controls.dispatcher.drain()
            assertEquals(0, restarts)
            controls.dispatcher.submit("server restart", console)
            controls.dispatcher.drain()
            assertEquals(CommandStatus.ACCEPTED, replies.last().status)
            assertEquals(1, restarts)
            assertEquals(HostState.STOPPED, host.state)
            assertTrue(controls.handles("server restart"))
        }
    }

    @Test
    fun `failed cleanup never accepts server restart`() {
        val room = object : HostedRoom {
            override fun open() = OperationResult.Accepted
            override fun close() = OperationResult.Rejected(RejectReason.RELEASE_FAILED)
            override fun isCloseConfirmed() = false
        }
        val host = RoomHost { room }.apply { open() }
        val scope = CommandScope(SessionId("host-1"), MatchGeneration(0))
        val replies = mutableListOf<CommandMessage>()
        HostConsoleCommands(host, host::shutdown) { scope }.use { controls ->
            controls.dispatcher.submit("server restart", CommandInvocation(CommandSource.Console, scope,
                CommandReply { replies += it }))
            controls.dispatcher.drain()
            assertEquals(CommandStatus.FAILED, replies.last().status)
            assertEquals(HostState.CLEANUP_FAILED, host.state)
        }
    }

    @Test
    fun `room help works with optional prefixes with and without an open room`() {
        for (opened in listOf(false, true)) {
            var created = 0
            val host = RoomHost { created++; Room() }.apply { if (opened) open() }
            val scope = CommandScope(SessionId("host"), MatchGeneration(0))
            for (raw in listOf(".room help", "/room help", "room help", "room help close", " /ROOM HELP CLOSE")) {
                val replies = mutableListOf<CommandMessage>()
                HostConsoleCommands(host) { scope }.use { controls ->
                    val text = consoleCommandText(raw)
                    assertTrue(controls.handles(text))
                    controls.dispatcher.submit(text, CommandInvocation(CommandSource.Console, scope,
                        CommandReply { replies += it }))
                    controls.dispatcher.drain()
                    assertEquals(CommandStatus.SUCCESS, replies.last().status, raw)
                    assertTrue("room close" in replies.last().text)
                    assertTrue("宿主状态" in replies.last().text)
                    assertEquals(if (opened) HostState.OPEN else HostState.CLOSED, host.state)
                    assertEquals(if (opened) 1 else 0, created)
                }
            }
        }
    }

    @Test
    fun `empty room group and malformed help are diagnosed without changing the room`() {
        val host = RoomHost { Room() }.apply { open() }
        val revision = host.revision
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        val cases = listOf(
            Triple("room", CommandStatus.INVALID_ARGUMENT, "缺少子命令：room"),
            Triple(".room", CommandStatus.INVALID_ARGUMENT, "缺少子命令：room"),
            Triple(".room ?", CommandStatus.UNKNOWN_COMMAND, "未知子命令"),
            Triple(".room help unknown", CommandStatus.INVALID_ARGUMENT, "可选值"),
            Triple(".room help close extra", CommandStatus.INVALID_ARGUMENT, "参数过多"),
            Triple(".room close extra", CommandStatus.INVALID_ARGUMENT, "参数过多"),
            Triple(".room help \"unfinished", CommandStatus.INVALID_ARGUMENT, "引号未闭合"),
        )
        for ((raw, status, detail) in cases) {
            val replies = mutableListOf<CommandMessage>()
            HostConsoleCommands(host) { scope }.use { controls ->
                controls.dispatcher.submit(consoleCommandText(raw), CommandInvocation(CommandSource.Console, scope,
                    CommandReply { replies += it }))
                controls.dispatcher.drain()
                assertEquals(status, replies.last().status, raw)
                assertTrue(detail in replies.last().text, replies.last().text)
                assertTrue("↑" in replies.last().text)
                assertEquals(revision, host.revision)
                assertEquals(HostState.OPEN, host.state)
            }
        }
    }

    @Test
    fun `existing and already closed rooms have actionable state messages`() {
        val host = RoomHost { Room() }.apply { open() }
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        val replies = mutableListOf<CommandMessage>()
        HostConsoleCommands(host) { scope }.use { controls ->
            val invocation = CommandInvocation(CommandSource.Console, scope, CommandReply { replies += it })
            controls.dispatcher.submit("room open", invocation)
            controls.dispatcher.drain()
            assertEquals(CommandStatus.FAILED, replies.last().status)
            assertTrue("当前已有房间" in replies.last().text)
            assertTrue("room restart" in replies.last().text)
            host.close()
            controls.dispatcher.submit("room close", invocation)
            controls.dispatcher.drain()
            assertEquals(CommandStatus.SUCCESS, replies.last().status)
            assertTrue("无需重复关闭" in replies.last().text)
        }
    }

    @Test
    fun `host definitions declare host domain and console source`() {
        val host = RoomHost { Room() }.apply { open() }
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        HostConsoleCommands(host) { scope }.use { controls ->
            assertEquals(setOf(
                "room open", "room close", "room restart", "room help", "shutdown",
                "server restart", "host status", "help", "status",
            ), controls.declaredDefinitions.map { it.name }.toSet())
            controls.declaredDefinitions.forEach { definition ->
                assertEquals(CommandDomain.HOST, definition.domain, definition.name)
                assertEquals(setOf(CommandSourceKind.CONSOLE), definition.sources, definition.name)
                assertEquals("tserver.host.control", definition.permission, definition.name)
            }
        }
    }

    @Test
    fun `host routing derives roots from declarations while top level help and status stay separate`() {
        val host = RoomHost { Room() }.apply { open() }
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        HostConsoleCommands(host) { scope }.use { controls ->
            for (text in listOf(
                "room", "room help", "TSERVER:ROOM close", "shutdown", "server shutdown",
                "server restart", "TSERVER:SHUTDOWN", "host status", "TSERVER:HOST",
            )) {
                assertTrue(controls.handles(text), text)
            }
            for (text in listOf("help", "status", "TSERVER:HELP", "tserver:status", "map list")) {
                assertFalse(controls.handles(text), text)
            }
        }
    }

    @Test
    fun `player source cannot invoke any declared host command`() {
        val host = RoomHost { Room() }.apply { open() }
        val revision = host.revision
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        HostConsoleCommands(host) { scope }.use { controls ->
            controls.routedDefinitions.forEachIndexed { index, definition ->
                val invocation = CommandInvocation(CommandSource.Player(PlayerId("guest-$index")), scope,
                    CommandReply {})
                assertEquals(CommandStatus.DENIED, controls.dispatcher.submit(definition.name, invocation).status,
                    definition.name)
            }
            val invocation = CommandInvocation(CommandSource.Player(PlayerId("namespaced-guest")), scope,
                CommandReply {})
            assertEquals(CommandStatus.DENIED, controls.dispatcher.submit("tserver:room close", invocation).status)
            assertEquals(CommandStatus.DENIED, controls.dispatcher.submit("tserver:shutdown", invocation).status)
            controls.dispatcher.drain()
            assertEquals(revision, host.revision)
            assertEquals(HostState.OPEN, host.state)
        }
    }
}
