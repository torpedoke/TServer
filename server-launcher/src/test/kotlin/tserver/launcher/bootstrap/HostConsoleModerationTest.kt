package tserver.launcher.bootstrap

import tserver.runtime.application.HostedRoom
import tserver.runtime.application.RoomHost

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.game.ChatFrame
import tserver.game.ChatSendResult
import tserver.game.ControllerStartRequest
import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.GamePorts
import tserver.game.HostLifecycle
import tserver.game.LobbyRequest
import tserver.game.LockstepCommand
import tserver.game.LockstepSubmitter
import tserver.game.MatchGeneration
import tserver.game.MatchObservation
import tserver.game.MatchSnapshot
import tserver.game.MessageConnectionRef
import tserver.game.MessageRoomSnapshot
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.PlayerKickRequest
import tserver.game.PlayerView
import tserver.game.RoomActor
import tserver.game.RoomControl
import tserver.game.RoomControllerAssignment
import tserver.game.SessionId
import tserver.game.Submission
import tserver.runtime.GameSession
import tserver.runtime.command.CommandInvocation
import tserver.runtime.command.CommandMessage
import tserver.runtime.command.CommandReply
import tserver.runtime.command.CommandScope
import tserver.runtime.command.CommandSource
import tserver.runtime.command.CommandStatus
import tserver.runtime.command.SessionCommands

class HostConsoleModerationTest {
    @Test
    fun `room console keeps moderation in session and room group in host`() {
        val host = PlayerId("host")
        val target = PlayerId("target")
        val game = LocalGame(host, target)
        SessionCommands(GameSession(game.ports())).use { commands ->
            val hosts = RoomHost { TestRoom() }.apply { require(open() == OperationResult.Accepted) }
            val hostScope = CommandScope(SessionId("host"), game.generation)
            val replies = mutableListOf<CommandMessage>()
            HostConsoleCommands(hosts) { hostScope }.use { controls ->
                fun execute(text: String): CommandMessage {
                    val normalized = controls.normalize(consoleCommandText(text))
                    val invocation = CommandInvocation(CommandSource.Console, hostScope,
                        CommandReply { replies += it })
                    if (controls.handles(normalized)) {
                        controls.dispatcher.submit(normalized, invocation)
                        controls.dispatcher.drain()
                    } else {
                        val report = game.report()
                        commands.dispatcher.submit(normalized, CommandInvocation(CommandSource.Console,
                            CommandScope(report.sessionId, report.generation), CommandReply { replies += it }))
                        commands.dispatcher.drain()
                    }
                    return replies.last()
                }

                for (text in listOf("players", "kick 2", "map list", "help", "status")) {
                    assertFalse(controls.handles(text), text)
                }
                for (text in listOf("room", "room help", "shutdown", "host status")) {
                    assertTrue(controls.handles(controls.normalize(text)), text)
                }
                assertTrue(execute("players").text.contains("#2 目标"))
                assertEquals(CommandStatus.ACCEPTED, execute("kick #2 控制台踢出").status)
                assertEquals(RoomActor.Server, game.kicks.single().actor)
                assertEquals(target, game.kicks.single().target)
                assertTrue(execute("help").text.contains("map list"))
                assertFalse(execute("help").text.contains("room help"))
                val roomHelp = execute(".room")
                assertEquals(CommandStatus.SUCCESS, roomHelp.status)
                assertTrue(roomHelp.text.contains("房间命令帮助"))
                assertFalse(roomHelp.text.contains("map list"))
            }
        }
    }

    private class LocalGame(private val host: PlayerId, private val target: PlayerId) :
        HostLifecycle, MatchObservation, LockstepSubmitter, RoomControl {
        var phase: EnginePhase = EnginePhase.LOBBY

        /** MatchObservation 没有 generation 成员，代次只是本假引擎自己的状态，由 report()/snapshot() 读取。 */
        var generation: MatchGeneration = MatchGeneration(1)
        var players: List<PlayerView> = listOf(
            PlayerView(host, generation, 0, true, true, 1, name = "房主"),
            PlayerView(target, generation, 1, true, true, 2, name = "目标"),
        )
        var controller: PlayerId? = host
        val kicks = mutableListOf<PlayerKickRequest>()

        fun ports() = GamePorts(this, this, this, this)

        override fun report() = EngineReport(phase, SessionId("fake"), generation, null)
        override fun load() = OperationResult.Accepted
        override fun openLobby(): OperationResult { phase = EnginePhase.LOBBY; return OperationResult.Accepted }
        override fun startMatch(): OperationResult { phase = EnginePhase.IN_MATCH; return OperationResult.Accepted }
        override fun returnToLobby(delaySeconds: Int) = OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
        override fun destroy(): OperationResult { phase = EnginePhase.DESTROYED; return OperationResult.Accepted }
        override fun snapshot() = MatchSnapshot(report().sessionId, generation, null, players, controller = controller)
        override fun submit(command: LockstepCommand) = Submission.Queued(generation, 1)
        override fun kickPlayer(request: PlayerKickRequest): OperationResult {
            kicks += request
            return OperationResult.Accepted
        }
        override fun applyLobbyAction(request: LobbyRequest) = OperationResult.Accepted
        override fun assignController(assignment: RoomControllerAssignment): OperationResult {
            controller = assignment.player
            return OperationResult.Accepted
        }
        override fun startMatchAsController(request: ControllerStartRequest) = startMatch()
        override fun sendChat(text: String) = OperationResult.Accepted
        override fun disconnect(player: PlayerId, generation: MatchGeneration) = OperationResult.Accepted
        override fun assignLobbyTeam(assignment: tserver.game.LobbyAssignment) = OperationResult.Accepted
        override fun messageSnapshot(): MessageRoomSnapshot? = null
        override fun sendMessage(target: MessageConnectionRef, frame: ChatFrame): ChatSendResult =
            ChatSendResult.Submitted
        override fun drainTextCommands(): List<tserver.game.PlayerTextCommand> = emptyList()
        override fun drainKickRequests(): List<PlayerKickRequest> = emptyList()
        override fun drainStartRequests(): List<ControllerStartRequest> = emptyList()
        override fun drainLobbyRequests(): List<LobbyRequest> = emptyList()
        override fun drainConnectionEvents(): List<tserver.game.ConnectionEvent> = emptyList()
    }

    private class TestRoom : HostedRoom {
        override fun open() = OperationResult.Accepted
        override fun close() = OperationResult.Accepted
        override fun isCloseConfirmed() = true
    }
}
