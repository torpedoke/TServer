package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import java.time.Instant

class Official115SpawnParticipantsTest {
    private val context = GameplayContext(SessionId("room"), MatchGeneration(2), SimulationEpoch(0))
    private val origin = MatchTimeOrigin("logical", Instant.EPOCH, 1)
    private val entrant = PlayerView(PlayerId("at-start"), context.generation, 0, false, true, 0,
        team = LobbyTeam.Fixed(0), ai = false, spectator = false, participantId = MatchParticipantId("logical-slot-0"))
    private val start = Official115MatchStart(origin, MatchStartFacts(origin, context.generation, 0), listOf(entrant))
    private val player = Any()
    private val proof = Official115SpawnParticipants(start, mapOf(0 to player))
    private val request = GuardedUnitSpawnRequest(context, entrant.participantId!!, 0, "allowedMod", 1.0, 2.0)

    @Test fun sameOriginalPlayerRequiresAllContextAndIdentityFields() {
        assertNull(proof.rejection(request, context, start, player))
        assertEquals(UnitGameplayFailure.STALE_CONTEXT, proof.rejection(request.copy(expectedContext = context.copy(
            sessionId = SessionId("other"))), context, start, player))
        assertEquals(UnitGameplayFailure.STALE_CONTEXT, proof.rejection(request.copy(expectedParticipantId = MatchParticipantId("other")),
            context, start, player))
        assertEquals(UnitGameplayFailure.STALE_CONTEXT, proof.rejection(request.copy(ownerSlot = 1), context, start, player))
    }

    @Test fun resyncReplacementsCannotBorrowFrozenParticipantIdentityEvenWithFreshEpoch() {
        val afterResync = context.copy(epoch = SimulationEpoch(1))
        assertEquals(UnitGameplayFailure.STALE_CONTEXT, proof.rejection(request, afterResync, start, player))
        assertEquals(UnitGameplayFailure.STALE_CONTEXT, proof.rejection(request.copy(expectedContext = afterResync),
            afterResync, start, Any()))
        assertNull(proof.rejection(request.copy(expectedContext = afterResync), afterResync, start, player))
        assertEquals(UnitGameplayFailure.NOT_FOUND, proof.rejection(request, context, start, null))
    }

    @Test fun unknownStartAndNewMatchNeverReuseAuthorizationProof() {
        assertEquals(UnitGameplayFailure.NOT_READY, proof.rejection(request, context, null, player))
        val incomplete = Official115MatchStart(origin, start.facts, null)
        assertEquals(UnitGameplayFailure.NOT_READY, proof.rejection(request, context, incomplete, player))
        val newStart = Official115MatchStart(origin.copy(matchId = "new"), start.facts, listOf(entrant))
        assertEquals(UnitGameplayFailure.STALE_CONTEXT, proof.rejection(request, context, newStart, player))
    }

    @Test fun spectatorCannotOwnTrackedSpawn() {
        val watching = Official115MatchStart(origin, start.facts, listOf(entrant.copy(spectator = true)))
        val spectators = Official115SpawnParticipants(watching, mapOf(0 to player))
        assertEquals(UnitGameplayFailure.NOT_AUTHORIZED, spectators.rejection(request, context, watching, player))
    }
}
