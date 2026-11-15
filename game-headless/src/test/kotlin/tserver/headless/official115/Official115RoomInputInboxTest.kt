package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*

class Official115RoomInputInboxTest {
    private val session = SessionId("session")
    private val player = PlayerId("one")
    private val generation = MatchGeneration(1)
    private val target = MessageConnectionRef(session, "instance", player)
    @Test fun fourLanesShareReceiptIdentityButDrainAndAcknowledgeOnlyTheirOwnDto() {
        val inbox = Official115RoomInputInbox()
        val start = ControllerStartRequest(player, generation)
        val lobby = LobbyRequest(RoomActor.Player(player), generation, LobbyAction.AddAi)
        val kick = PlayerKickRequest(RoomActor.Player(player), session, generation, PlayerId("two"))
        val text = PlayerTextCommand(player, session, generation, "status")
        val ids = listOf(inbox.offer(start, target), inbox.offer(lobby, target), inbox.offer(kick, target), inbox.offer(text, target)).map { it.receipt!!.id }
        assertEquals(4, ids.distinct().size)
        assertSame(start, inbox.drainStarts().single())
        assertSame(lobby, inbox.drainLobby().single())
        assertSame(kick, inbox.drainKicks().single())
        assertSame(text, inbox.drainText().single())
        assertTrue(inbox.drainStarts().isEmpty())
        assertNull(inbox.complete(start.copy(), RoomRequestResult.Accepted))
        inbox.invalidateScope()
        assertTrue(ids.all { inbox.receipt(it)!!.state == RoomRequestState.UNKNOWN })
        val accepted = inbox.complete(start, RoomRequestResult.Accepted)!!
        assertEquals(ids.first(), accepted.id)
        assertEquals(RoomRequestState.ACCEPTED, accepted.state)
        inbox.close()
        assertEquals(4, inbox.receipts().size)
    }
    @Test fun textActorBudgetAndNoticeBudgetRemainBoundedAndConnectionTargeted() {
        val inbox = Official115RoomInputInbox()
        repeat(8) { assertTrue(inbox.offer(PlayerTextCommand(player, session, generation, "status-$it"), target).accepted) }
        assertFalse(inbox.offer(PlayerTextCommand(player, session, generation, "overflow"), target).accepted)
        val sent = mutableListOf<MessageConnectionRef>()
        inbox.dispatchNotifications { connection, _ -> sent += connection; ChatSendResult.Submitted }
        assertEquals(listOf(target), sent)
        repeat(65) { inbox.reject(target, "TEST_REJECTION") }
        val before = inbox.stats().rejectionNoticeGaps
        assertEquals(1L, before)
        inbox.dispatchNotifications { connection, _ -> assertEquals(target, connection); sent += connection; ChatSendResult.Submitted }
        assertEquals(17, sent.size, "A host boundary sends at most 16 notices")
        assertEquals(before, inbox.stats().rejectionNoticeGaps)
    }
    @Test fun scopeAndConnectionInvalidationDoNotCancelDispatchedWorkOrInvalidateOtherPlayers() {
        val inbox = Official115RoomInputInbox()
        val one = ControllerStartRequest(player, generation)
        val two = ControllerStartRequest(PlayerId("two"), generation)
        val oneId = inbox.offer(one, target).receipt!!.id
        val twoTarget = MessageConnectionRef(session, "instance", two.actor)
        val twoId = inbox.offer(two, twoTarget).receipt!!.id
        inbox.invalidateConnection(target)
        assertEquals(RoomRequestState.STALE, inbox.receipt(oneId)!!.state)
        assertEquals(RoomRequestState.QUEUED, inbox.receipt(twoId)!!.state)
        assertSame(two, inbox.drainStarts().single())
        inbox.close()
        assertEquals(RoomRequestState.UNKNOWN, inbox.receipt(twoId)!!.state)
        assertFalse(inbox.offer(ControllerStartRequest(player, generation), target).accepted)
    }
}
