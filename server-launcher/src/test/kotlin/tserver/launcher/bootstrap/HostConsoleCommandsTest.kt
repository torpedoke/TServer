package tserver.launcher.bootstrap

import tserver.runtime.application.HostedRoom
import tserver.runtime.application.HostState
import tserver.runtime.application.RoomHost

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.command.*

class HostConsoleCommandsTest {
    @Test
    fun diagnosticsAreConsoleOnlyAndReadTheInjectedPublication() {
        val host = RoomHost { Room() }
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        var reads = 0
        val replies = mutableListOf<CommandMessage>()
        HostConsoleCommands(host, roomDiagnostics = { reads++; tserver.api.application.RoomDiagnosticsReport.Unsupported }) { scope }.use { controls ->
            assertEquals(CommandStatus.DENIED, controls.dispatcher.submit("room diagnostics",
                CommandInvocation(CommandSource.Player(PlayerId("guest")), scope, CommandReply { replies += it })).status)
            controls.dispatcher.drain()
            assertEquals(0, reads)
            controls.dispatcher.submit("tserver:room diagnostics",
                CommandInvocation(CommandSource.Console, scope, CommandReply { replies += it }))
            controls.dispatcher.drain()
            assertEquals(1, reads)
            assertEquals(CommandStatus.SUCCESS, replies.last().status)
            assertTrue(replies.last().text.contains("LOCAL_ONLY"))
            assertTrue(replies.last().text.contains("UNSUPPORTED"))
            assertEquals(HostState.CLOSED, host.state)
        }
    }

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
            controls.dispatcher.submit("room restart", invocation(CommandSource.Console))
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
        var restarts = 0
        val console = CommandInvocation(CommandSource.Console, scope, CommandReply { replies += it })
        HostConsoleCommands(host) { scope }.use { controls ->
            assertEquals(CommandStatus.DENIED, controls.dispatcher.submit("server restart", console).status)
            controls.dispatcher.drain()
            assertTrue(replies.all { it.status == CommandStatus.DENIED })
            assertEquals(HostState.OPEN, host.state)
        }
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
            for (raw in listOf(".room", ".room help", "/room help", "room help",
                "room help close", " /ROOM HELP CLOSE")) {
                val replies = mutableListOf<CommandMessage>()
                val text = consoleCommandText(raw)
                HostConsoleCommands(host) { scope }.use { controls ->
                    val normalized = controls.normalize(text)
                    assertTrue(controls.handles(normalized))
                    controls.dispatcher.submit(normalized, CommandInvocation(CommandSource.Console, scope,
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
    fun `malformed room commands are diagnosed without changing the room`() {
        val host = RoomHost { Room() }.apply { open() }
        val revision = host.revision
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        val cases = listOf(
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
            assertEquals(CommandStatus.DENIED, controls.dispatcher.submit("room open", invocation).status)
            controls.dispatcher.drain()
            assertTrue(replies.all { it.status == CommandStatus.DENIED })
            host.close()
            controls.dispatcher.submit("room close", invocation)
            controls.dispatcher.drain()
            assertEquals(CommandStatus.SUCCESS, replies.last().status)
            assertTrue("无需重复关闭" in replies.last().text)
        }
    }

    @Test
    fun `room configuration reports applied state and stays console only`() {
        val host = RoomHost { Room() }.apply { open() }
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        val replies = mutableListOf<CommandMessage>()
        HostConsoleCommands(host, roomConfiguration = { "desired=2 applied=1 state=AWAITING_HOST_VALIDATION" }) { scope }.use { controls ->
            assertEquals(CommandStatus.DENIED, controls.dispatcher.submit("room config",
                CommandInvocation(CommandSource.Player(PlayerId("guest")), scope, CommandReply { replies += it })).status)
            controls.dispatcher.submit("room config", CommandInvocation(CommandSource.Console, scope, CommandReply { replies += it }))
            controls.dispatcher.drain()
            assertEquals("desired=2 applied=1 state=AWAITING_HOST_VALIDATION", replies.last().text)
        }
        host.close()
    }

    @Test
    fun `host definitions declare host domain and console source`() {
        val host = RoomHost { Room() }.apply { open() }
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        HostConsoleCommands(host) { scope }.use { controls ->
            assertEquals(setOf(
                "room open", "room close", "room restart", "room help", "room config", "room recommendations", "room diagnostics", "shutdown",
                "server restart", "host status", "help", "status", "plugins",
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
            for (text in listOf("help", "status", "TSERVER:HELP", "tserver:status", "map list", "players", "kick 2")) {
                assertFalse(controls.handles(text), text)
            }
        }
    }

    @Test
    fun `availability hides and guards room open and unsupported server restart`() {
        var openCalls = 0
        val room = object : HostedRoom {
            private var opened = false
            override fun open(): OperationResult {
                openCalls++
                if (opened) return OperationResult.Rejected(RejectReason.INVALID_STATE)
                opened = true
                return OperationResult.Accepted
            }
            override fun close(): OperationResult { opened = false; return OperationResult.Accepted }
            override fun isCloseConfirmed() = !opened
        }
        val host = RoomHost { room }.apply { open() }
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        val replies = mutableListOf<CommandMessage>()
        HostConsoleCommands(host) { scope }.use { controls ->
            val invocation = CommandInvocation(CommandSource.Console, scope, CommandReply { replies += it })
            assertEquals(CommandStatus.ACCEPTED, controls.dispatcher.submit("help", invocation).status)
            controls.dispatcher.drain()
            assertEquals(CommandStatus.SUCCESS, replies.last().status)
            assertFalse("room open" in replies.last().text)
            assertFalse("server restart" in replies.last().text)
            controls.dispatcher.submit("room open", invocation)
            controls.dispatcher.drain()
            assertEquals(CommandStatus.DENIED, replies.last().status)
            assertEquals(1, openCalls)
            controls.dispatcher.submit("server restart", invocation)
            controls.dispatcher.drain()
            assertEquals(CommandStatus.DENIED, replies.last().status)
            assertEquals(1, openCalls)
            assertTrue(replies.none { "重启服务端" in it.text })
        }
    }

    @Test
    fun `standalone room input normalizes only the complete group`() {
        val host = RoomHost { Room() }.apply { open() }
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        HostConsoleCommands(host) { scope }.use { controls ->
            assertEquals("room help", controls.normalize("ROOM"))
            assertEquals("room help", controls.normalize(consoleCommandText(".room")))
            assertEquals("room help", controls.normalize(consoleCommandText(".ROOM")))
            assertEquals("room unknown", controls.normalize("room unknown"))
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
