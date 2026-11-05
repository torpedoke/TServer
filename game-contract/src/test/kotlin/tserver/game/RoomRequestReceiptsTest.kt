package tserver.game

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RoomRequestReceiptsTest {
    @Test
    fun `legacy RoomControl implementations need no new overrides`() {
        val control = object : RoomControl {
            override fun assignController(assignment: RoomControllerAssignment) = OperationResult.Accepted
            override fun startMatchAsController(request: ControllerStartRequest) = OperationResult.Accepted
            override fun sendChat(text: String) = OperationResult.Accepted
            override fun disconnect(player: PlayerId, generation: MatchGeneration) = OperationResult.Accepted
            override fun assignLobbyTeam(assignment: LobbyAssignment) = OperationResult.Accepted
        }
        val player = PlayerId("player")
        val generation = MatchGeneration(1)
        val session = SessionId("room")
        assertNull(control.completeStartRequest(ControllerStartRequest(player, generation), RoomRequestResult.Accepted))
        assertNull(control.completeLobbyRequest(LobbyRequest(RoomActor.Player(player), generation, LobbyAction.AddAi),
            RoomRequestResult.Rejected(RejectReason.NOT_AUTHORIZED)))
        assertNull(control.completeKickRequest(PlayerKickRequest(RoomActor.Player(player), session, generation, PlayerId("target")),
            RoomRequestResult.Accepted))
        assertNull(control.completeTextCommand(PlayerTextCommand(player, session, generation, "help"), RoomRequestResult.Accepted))
        assertNull(control.roomRequestReceipt(RoomRequestId("unknown")))
        assertTrue(control.roomRequestReceipts().isEmpty())
        assertNull(control.roomRequestReceiptStats())
    }

    @Test
    fun `operation mapping preserves rejection and represents only host acceptance`() {
        assertEquals(RoomRequestResult.Accepted, OperationResult.Accepted.toRoomRequestResult())
        listOf(RejectReason.INVALID_STATE, RejectReason.OPEN_FAILED, RejectReason.RELEASE_FAILED).forEach { reason ->
            assertEquals(RoomRequestResult.Unknown(RoomRequestUnknownReason.EXECUTION_UNCERTAIN),
                OperationResult.Rejected(reason).toRoomRequestResult())
        }
        RejectReason.entries.filter { it !in setOf(RejectReason.INVALID_STATE, RejectReason.OPEN_FAILED, RejectReason.RELEASE_FAILED) }.forEach { reason ->
            assertEquals(RoomRequestResult.Rejected(reason), OperationResult.Rejected(reason).toRoomRequestResult())
        }
    }
}
