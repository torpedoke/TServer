package tserver.game

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LobbyCapabilitiesContractTest {
    private fun unsupported(): RoomControl = object : RoomControl {
        override fun assignController(assignment: RoomControllerAssignment) = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        override fun startMatchAsController(request: ControllerStartRequest) = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        override fun sendChat(text: String) = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        override fun disconnect(player: PlayerId, generation: MatchGeneration) = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        override fun assignLobbyTeam(assignment: LobbyAssignment) = OperationResult.Rejected(RejectReason.UNSUPPORTED)
    }

    @Test fun addingTypesDoesNotAdvertiseSupportOrCreateAnUnguardedFallback() {
        val room = unsupported()
        val expected = LobbyWritePrecondition(SessionId("s"), "i", MatchGeneration(1), null, emptyList(), null, null, null)
        assertTrue(room.lobbyOperationSupport().isEmpty()); assertFalse(room.supportsNativeLobbyGate())
        assertEquals(RejectReason.UNSUPPORTED, (room.applyGuardedLobbyAction(
            LobbyRequest(RoomActor.Server, MatchGeneration(1), LobbyAction.AddAi), expected) as OperationResult.Rejected).reason)
        assertEquals(RejectReason.UNSUPPORTED, (room.kickGuardedPlayer(
            PlayerKickRequest(RoomActor.Server, SessionId("s"), MatchGeneration(1), PlayerId("p")), expected) as OperationResult.Rejected).reason)
    }

    @Test fun finalGuardIsStructurallyComparableAndDetached() {
        val member = LobbyMemberPrecondition(PlayerId("p"), MatchGeneration(1), 7, 2, true, true, false, false, LobbyTeam.Fixed(1))
        val source = mutableListOf(member)
        val expected = LobbyWritePrecondition(SessionId("s"), "i", MatchGeneration(1), null, source, null, false,
            LobbyRulesObservation(false, true, 8))
        source.clear()
        val same = LobbyWritePrecondition(SessionId("s"), "i", MatchGeneration(1), null, listOf(member), null, false,
            LobbyRulesObservation(false, true, 8))
        assertEquals(expected, same); assertEquals(expected.hashCode(), same.hashCode())
        assertThrows(UnsupportedOperationException::class.java) { (expected.members as MutableList<*>).clear() }
    }

    @Test fun legacyActionDefaultsPreservePositionSemanticsWhileNarrowNewActionsCarryBothRefs() {
        val set = LobbyAction.SetTeam(PlayerId("p"), LobbyTeam.Fixed(1))
        val move = LobbyAction.MovePlayer(PlayerId("p"), LobbyPosition.Slot(2))
        assertNull(set.expectedJoinSequence); assertFalse(set.selfService)
        assertNull(move.expectedJoinSequence); assertFalse(move.selfService); assertTrue(move.allowSwap)
        val first = LobbyMemberReference(PlayerId("p"), 1, 0); val second = LobbyMemberReference(PlayerId("ai"), 2, 1)
        assertEquals(second, LobbyAction.RemoveAi(second).target)
        assertEquals(first, LobbyAction.SwapPlayers(first, second).first)
        assertNull(LobbySettingsPatch().fixedTeams); assertNull(LobbySettingsPatch().allowSpectators)
        assertNull(LobbySettingsPatch().revealedMap); assertNull(LobbySettingsPatch().roomLocked); assertNull(LobbySettingsPatch().unitCap)
        assertNull(LobbyRulesObservation().revealedMap); assertNull(LobbyRulesObservation().roomLocked); assertNull(LobbyRulesObservation().unitCap)
        assertNotEquals(LobbySettingsPatch(), LobbySettingsPatch(revealedMap = false))
        assertNotEquals(LobbySettingsPatch(), LobbySettingsPatch(roomLocked = false))
        assertNotEquals(LobbySettingsPatch(), LobbySettingsPatch(unitCap = 1))
        assertFalse(LobbyCatalog(MatchGeneration(1), emptyList(), emptyList()).startingUnitsAvailable)
    }
}
