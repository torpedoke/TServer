package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.LobbyChange
import tserver.api.LobbyMemberRef
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.game.*
import tserver.runtime.room.LobbyPlanModel.Execution

class LobbyPlanModelTest {
    private fun snapshot(): MatchSnapshot {
        val generation = MatchGeneration(1)
        val one = PlayerView(PlayerId("one"), generation, 0, true, true, 1,
            team = LobbyTeam.Fixed(0), ai = false, spectator = false)
        val ai = PlayerView(PlayerId("ai"), generation, 1, true, false, 2,
            team = LobbyTeam.Fixed(1), ai = true, spectator = false)
        return MatchSnapshot(SessionId("session"), generation, null, listOf(one, ai),
            lobbySettings = LobbySettings(LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("map")),
                AiDifficulty.NORMAL, StartingUnitsId("1"), FogMode.BASIC, StartingCredits.Default, 1f, false, false),
            teamsLocked = false, lobbyRules = LobbyRulesObservation(false, true, 8, false, false, 1000))
    }

    private fun scope(raw: MatchSnapshot) = MessageScope(raw.sessionId.value, "instance", raw.generation.value, RoomPhase.LOBBY)
    private fun ref(player: PlayerView) = LobbyMemberRef(player.id.value, player.joinSequence, player.slot)

    @Test fun predictionsDoNotMutateTheirInputOrInventAnAddedAi() {
        val raw = snapshot()
        val original = snapshot()
        assertSame(raw, LobbyPlanModel.simulate(raw, LobbyChange.AddAi))
        val moved = LobbyPlanModel.simulate(raw, LobbyChange.Move(ref(raw.players.first()), 3, 2))
        assertEquals(original, raw)
        assertEquals(3, moved.players.first().slot)
        assertEquals(LobbyTeam.Fixed(2), moved.players.first().team)
        assertSame(raw.players.last(), moved.players.last())
        val spectator = LobbyPlanModel.simulate(raw, LobbyChange.Move(ref(raw.players.first())))
        assertEquals(raw.players.first().slot, spectator.players.first().slot, "A prediction does not choose an engine-owned spectator slot")
        assertTrue(spectator.players.first().spectator == true)
        assertNull(spectator.players.first().team)
    }

    @Test fun movePredictionsApplyFixedTeamAndSpectatorReturnRulesWithoutInventingATeam() {
        val raw = snapshot()
        val one = ref(raw.players.first())
        val ordinary = LobbyPlanModel.simulate(raw, LobbyChange.Move(one, 3))
        assertEquals(LobbyTeam.Fixed(0), ordinary.players.first().team)
        val fixed = raw.copy(lobbyRules = raw.lobbyRules!!.copy(fixedTeams = true))
        assertEquals(LobbyTeam.Fixed(1), LobbyPlanModel.simulate(fixed, LobbyChange.Move(one, 3)).players.first().team)
        val spectator = raw.copy(players = raw.players.map { if (it.id.value == "one") it.copy(slot = 20, spectator = true, team = null) else it })
        val returned = LobbyPlanModel.simulate(spectator, LobbyChange.Move(ref(spectator.players.first()), 3))
        assertEquals(LobbyTeam.Fixed(1), returned.players.first().team)
        assertFalse(returned.players.first().spectator == true)
    }

    @Test fun resolutionUsesCurrentIncarnationButNeverTurnsMissingMembersIntoGenericRemoval() {
        val raw = snapshot()
        val one = ref(raw.players.first())
        val moved = raw.copy(players = raw.players.map { if (it.id.value == "one") it.copy(slot = 3) else it })
        val execution = requireNotNull(LobbyPlanModel.resolve(LobbyChange.Move(one, 4), moved, scope(raw)))
        assertEquals(Execution(LobbyAction.MovePlayer(PlayerId("one"), LobbyPosition.Slot(4),
            expectedSlot = 3, allowSwap = false, expectedJoinSequence = 1), null), execution)
        assertEquals(Execution(LobbyAction.RemoveAi(LobbyMemberReference(PlayerId("ai"), 2, 1)), null),
            LobbyPlanModel.resolve(LobbyChange.RemoveAi(ref(raw.players.last())), raw, scope(raw)))
        assertEquals(Execution(null, PlayerKickRequest(RoomActor.Server, raw.sessionId, raw.generation,
            PlayerId("one"), "bounded reason")), LobbyPlanModel.resolve(LobbyChange.KickPlayer(one, "bounded reason"), raw, scope(raw)))
        assertNull(LobbyPlanModel.resolve(LobbyChange.KickPlayer(one), raw, null))
        for (change in listOf(LobbyChange.SetTeam(one.copy(joinSequence = 99), 1),
            LobbyChange.RemoveAi(ref(raw.players.last()).copy(id = "missing")),
            LobbyChange.SwapPlayers(one, ref(raw.players.last()).copy(id = "missing"))))
            assertNull(LobbyPlanModel.resolve(change, raw, scope(raw)), change.toString())
        assertNull(LobbyPlanModel.member(raw.copy(players = raw.players.map { it.copy(generation = MatchGeneration(99)) }), one))
    }

    @Test fun preconditionsRejectChangedOccupancyIncarnationFixedTeamsAndHumanAiReplacement() {
        val raw = snapshot()
        val move = Execution(LobbyAction.MovePlayer(PlayerId("one"), LobbyPosition.Slot(3),
            LobbyTeam.Fixed(1), expectedSlot = 0, allowSwap = false, expectedJoinSequence = 1), null)
        assertTrue(LobbyPlanModel.preconditionsHold(raw, move))
        assertFalse(LobbyPlanModel.preconditionsHold(raw.copy(players = raw.players.map { if (it.id.value == "ai") it.copy(slot = 3) else it }), move))
        assertFalse(LobbyPlanModel.preconditionsHold(raw.copy(players = raw.players.map { if (it.id.value == "one") it.copy(joinSequence = 99) else it }), move))
        val fixed = raw.copy(lobbyRules = raw.lobbyRules!!.copy(fixedTeams = true))
        assertTrue(LobbyPlanModel.preconditionsHold(fixed, move))
        assertFalse(LobbyPlanModel.preconditionsHold(fixed, move.copy(action = (move.action as LobbyAction.MovePlayer).copy(team = LobbyTeam.Fixed(2)))))
        assertFalse(LobbyPlanModel.preconditionsHold(fixed, Execution(LobbyAction.SetTeam(PlayerId("one"), LobbyTeam.Fixed(2), 0, 1), null)))
        val remove = Execution(LobbyAction.RemoveAi(LobbyMemberReference(PlayerId("ai"), 2, 1)), null)
        assertTrue(LobbyPlanModel.preconditionsHold(raw, remove))
        assertFalse(LobbyPlanModel.preconditionsHold(raw.copy(players = raw.players.map { if (it.id.value == "ai") it.copy(ai = false, remoteHuman = true) else it }), remove))
        assertFalse(LobbyPlanModel.preconditionsHold(raw, Execution(LobbyAction.RemovePlayer(PlayerId("one")), null)))
    }

    @Test fun sameFactsIgnoreDisplayNoiseButPreserveUnknownRulesAndStartAttempts() {
        val raw = snapshot()
        val attempt = MatchStartAttempt(1, raw.generation, MatchStartState.LOADING, "map")
        val before = raw.copy(startAttempt = attempt)
        val noisy = before.copy(tick = 999, lobbySettings = before.lobbySettings!!.copy(startingCredits = StartingCredits.Preset(0)),
            players = before.players.reversed().map { it.copy(name = "display", pingMillis = 999,
                matchState = PlayerMatchState(false, false, false, sampledTick = 999), clientFingerprint = "display") })
        assertTrue(LobbyPlanModel.sameFacts(before, noisy))
        assertFalse(LobbyPlanModel.sameFacts(before, before.copy(startAttempt = null)))
        assertFalse(LobbyPlanModel.sameFacts(before, before.copy(startAttempt = attempt.copy(attemptId = 2))))
        assertFalse(LobbyPlanModel.sameFacts(raw, raw.copy(lobbyRules = null)))
        val unknown = raw.copy(lobbySettings = null, teamsLocked = null, lobbyRules = null)
        assertTrue(LobbyPlanModel.sameFacts(unknown, unknown.copy(tick = 1)))
        assertFalse(LobbyPlanModel.sameFacts(unknown, unknown.copy(lobbyRules = LobbyRulesObservation())))
        for (changed in listOf(raw.copy(sessionId = SessionId("other")), raw.copy(generation = MatchGeneration(2)),
            raw.copy(controller = PlayerId("one")), raw.copy(teamsLocked = true),
            raw.copy(players = raw.players.map { if (it.id.value == "one") it.copy(spectator = null) else it })))
            assertFalse(LobbyPlanModel.sameFacts(raw, changed))
    }

    @Test fun settingsPredictionPreservesNullAndFalseFieldsAndNormalizesOnlyDefaultCredits() {
        val raw = snapshot().let { it.copy(teamsLocked = true,
            lobbySettings = it.lobbySettings!!.copy(noNukes = true, sharedControl = true),
            lobbyRules = it.lobbyRules!!.copy(fixedTeams = true, allowSpectators = true, revealedMap = true, roomLocked = true)) }
        val patch = LobbyChange.SettingsPatch(startingCredits = tserver.api.LobbyStartingCredits.Default,
            noNukes = false, sharedControl = false, teamsLocked = false, fixedTeams = false,
            allowSpectators = false, revealedMap = false, roomLocked = false, unitCap = 1)
        val predicted = LobbyPlanModel.simulate(raw, patch)
        assertEquals(raw.lobbySettings!!.copy(startingCredits = StartingCredits.Preset(0), noNukes = false, sharedControl = false), predicted.lobbySettings)
        assertEquals(false, predicted.teamsLocked)
        assertEquals(raw.lobbyRules!!.copy(fixedTeams = false, allowSpectators = false,
            revealedMap = false, roomLocked = false, unitCap = 1), predicted.lobbyRules)
        val execution = requireNotNull(LobbyPlanModel.resolve(patch, raw, scope(raw)))
        assertTrue(LobbyPlanModel.confirmed(raw, predicted, execution))
        assertFalse(LobbyPlanModel.confirmed(raw, predicted.copy(lobbyRules = predicted.lobbyRules!!.copy(capacity = 9)), execution))
        assertEquals(raw.lobbySettings, LobbyPlanModel.simulate(raw, LobbyChange.SettingsPatch(unitCap = 1)).lobbySettings)
        val unknown = raw.copy(lobbySettings = null, lobbyRules = null, teamsLocked = null)
        val unknownPrediction = LobbyPlanModel.simulate(unknown, patch)
        assertNull(unknownPrediction.lobbySettings)
        assertNull(unknownPrediction.lobbyRules)
        assertEquals(false, unknownPrediction.teamsLocked)
        assertTrue(LobbyPlanModel.affected(raw, predicted, execution).isEmpty())
    }

    @Test fun addAiRequiresExactlyOneValidObservedNewIncarnationAndPreservesUnrelatedFacts() {
        val raw = snapshot()
        val added = raw.players.last().copy(id = PlayerId("new-ai"), joinSequence = 20, slot = 3)
        val execution = Execution(LobbyAction.AddAi, null)
        val after = raw.copy(players = raw.players + added)
        assertTrue(LobbyPlanModel.confirmed(raw, after, execution))
        assertEquals(listOf(ref(added)), LobbyPlanModel.affected(raw, after, execution))
        val invalid = listOf(
            raw,
            after.copy(players = raw.players + added + added.copy(id = PlayerId("second-ai"), joinSequence = 21, slot = 4)),
            after.copy(players = raw.players + added.copy(ai = false, remoteHuman = true)),
            after.copy(players = raw.players + added.copy(id = PlayerId("one"))),
            after.copy(players = raw.players + added.copy(slot = 0)),
            after.copy(players = raw.players + added.copy(generation = MatchGeneration(99))),
            after.copy(players = raw.players + added.copy(spectator = null)),
            after.copy(players = raw.players + added.copy(connected = false)),
            after.copy(players = raw.players + added.copy(slot = 8)),
            after.copy(lobbyRules = raw.lobbyRules!!.copy(capacity = 9)),
            after.copy(sessionId = SessionId("other")),
            after.copy(generation = MatchGeneration(2)),
        )
        for (invalidAfter in invalid) assertFalse(LobbyPlanModel.confirmed(raw, invalidAfter, execution), invalidAfter.toString())
        assertFalse(LobbyPlanModel.confirmed(raw.copy(lobbyRules = null), after, execution))
    }

    @Test fun kickConfirmationAllowsOnlySameConnectionDisconnectionAndAiRemovalNeverAcceptsAHuman() {
        val raw = snapshot()
        val one = raw.players.first()
        val kick = Execution(null, PlayerKickRequest(RoomActor.Server, raw.sessionId, raw.generation, one.id, "bounded reason"))
        val disconnected = raw.copy(players = raw.players.map { if (it.id == one.id) it.copy(connected = false, remoteHuman = false) else it })
        assertTrue(LobbyPlanModel.confirmed(raw, disconnected, kick))
        assertTrue(LobbyPlanModel.confirmed(raw, raw.copy(players = raw.players.filterNot { it.id == one.id }), kick))
        assertEquals(listOf(ref(one)), LobbyPlanModel.affected(raw, disconnected, kick))
        assertFalse(LobbyPlanModel.confirmed(raw, raw, kick))
        for (row in listOf(one.copy(connected = false, remoteHuman = false, joinSequence = 99),
            one.copy(connected = false, remoteHuman = false, slot = 3),
            one.copy(connected = false, remoteHuman = false, ai = true),
            one.copy(connected = false, remoteHuman = false, team = LobbyTeam.Fixed(2))))
            assertFalse(LobbyPlanModel.confirmed(raw, raw.copy(players = listOf(row, raw.players.last())), kick))
        val ai = raw.players.last()
        val remove = Execution(LobbyAction.RemoveAi(LobbyMemberReference(ai.id, ai.joinSequence, ai.slot)), null)
        val removed = raw.copy(players = listOf(one))
        assertTrue(LobbyPlanModel.confirmed(raw, removed, remove))
        assertEquals(listOf(ref(ai)), LobbyPlanModel.affected(raw, removed, remove))
        assertFalse(LobbyPlanModel.confirmed(raw, raw.copy(players = listOf(one, ai.copy(connected = false))), remove))
        assertFalse(LobbyPlanModel.confirmed(raw.copy(players = listOf(one, ai.copy(ai = false, remoteHuman = true))), removed, remove))
    }

    @Test fun moveAndSwapConfirmationRequireExactObservedLocationsAndKeepOtherFactsGuarded() {
        val raw = snapshot()
        val one = raw.players.first()
        val ai = raw.players.last()
        val moved = raw.copy(players = raw.players.map { if (it.id == one.id) it.copy(slot = 3, team = LobbyTeam.Fixed(2)) else it })
        val move = Execution(LobbyAction.MovePlayer(one.id, LobbyPosition.Slot(3), LobbyTeam.Fixed(2),
            expectedSlot = 0, allowSwap = false, expectedJoinSequence = one.joinSequence), null)
        assertTrue(LobbyPlanModel.confirmed(raw, moved, move))
        assertEquals(listOf(LobbyMemberRef("one", 1, 3)), LobbyPlanModel.affected(raw, moved, move))
        assertFalse(LobbyPlanModel.confirmed(raw, moved.copy(players = moved.players.map { if (it.id == one.id) it.copy(team = LobbyTeam.Fixed(1)) else it }), move))
        assertFalse(LobbyPlanModel.confirmed(raw, moved.copy(players = moved.players.map { if (it.id == one.id) it.copy(joinSequence = 99) else it }), move))
        val spectator = raw.copy(players = raw.players.map { if (it.id == one.id) it.copy(slot = 20, team = null, spectator = true) else it })
        assertTrue(LobbyPlanModel.confirmed(raw, spectator, Execution(LobbyAction.MovePlayer(one.id, LobbyPosition.Spectator,
            expectedSlot = 0, allowSwap = false, expectedJoinSequence = one.joinSequence), null)))
        val swap = Execution(LobbyAction.SwapPlayers(LobbyMemberReference(one.id, one.joinSequence, one.slot),
            LobbyMemberReference(ai.id, ai.joinSequence, ai.slot)), null)
        val swapped = raw.copy(players = listOf(one.copy(slot = ai.slot), ai.copy(slot = one.slot)))
        assertTrue(LobbyPlanModel.confirmed(raw, swapped, swap))
        assertEquals(listOf(LobbyMemberRef("one", 1, 1), LobbyMemberRef("ai", 2, 0)), LobbyPlanModel.affected(raw, swapped, swap))
        assertFalse(LobbyPlanModel.confirmed(raw, swapped.copy(players = swapped.players.map { it.copy(team = LobbyTeam.Fixed(9)) }), swap))
        assertFalse(LobbyPlanModel.confirmed(raw, swapped.copy(teamsLocked = true), swap))
    }
}
