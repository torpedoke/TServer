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
}
