package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*

class StartFailureLifecycleTest {
    private fun failure(generation: MatchGeneration) = MatchStartAttempt(1, generation, MatchStartState.FAILED,
        "bad-map.tmx", OperationFailureCode.START_LOAD_FAILED, "Only orthogonal maps supported")

    @Test fun failedLoadBlocksEvenUnconfiguredAdmissionAndAllNewLobbyStartsButNotExplicitClose() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val attempt = failure(game.generation)
        val host = object : HostLifecycle by game { override fun report() = game.report().copy(startAttempt = attempt) }
        val observation = object : MatchObservation by game { override fun snapshot() = game.snapshot().copy(startAttempt = attempt) }
        val session = GameSession(game.ports().copy(lifecycle = host, observation = observation))
        assertFalse(session.admissionPolicyAllows(), "even without configured gate plugins the room must fail closed")
        listOf(session.startMatch(), session.requestStartMatch(PlayerId("any"), game.generation),
            session.openLobby(), session.returnToLobby(), session.applyTrustedLobbyAction(LobbyRequest(RoomActor.Server,
                game.generation, LobbyAction.UpdateSettings(LobbySettingsPatch(noNukes = true)))))
            .forEach { result ->
                val rejected = result as OperationResult.Rejected
                assertEquals(OperationFailureCode.START_FAILED_REBUILD_REQUIRED, rejected.detail?.code)
                assertTrue(operationRejectionText(rejected).contains("room restart"))
                assertTrue(operationRejectionText(rejected).contains("orthogonal"))
            }
        assertEquals(0, game.startCalls)
        assertEquals(0, game.returnCalls)
        assertTrue(game.lobbyActions.isEmpty())
        assertSame(attempt, session.report().startAttempt)
        assertEquals(OperationResult.Accepted, session.requestEnd(SessionEndRequest(game.report().sessionId,
            game.generation, SessionEndTarget.CLOSE, SessionEndReason.ADMINISTRATIVE)))
        assertEquals(EnginePhase.DESTROYED, game.phase)
    }

    @Test fun loadingAndCompletedFactsDoNotInventFailureAndProjectionRetainsDetails() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        var current = MatchStartAttempt(1, game.generation, MatchStartState.LOADING, "map")
        val host = object : HostLifecycle by game { override fun report() = game.report().copy(startAttempt = current) }
        val session = GameSession(game.ports().copy(lifecycle = host))
        assertTrue(session.admissionPolicyAllows(), "existing start mutex, not this failure guard, owns loading admission")
        current = failure(game.generation)
        assertFalse(session.admissionPolicyAllows())
        val public = current.toPublicStartAttempt()
        assertEquals(tserver.api.RoomStartState.FAILED, public.state)
        assertEquals(current.failureReason, public.failureReason)
        assertEquals(current.generation.value, public.generation)
        assertTrue(public.rebuildRequired)
    }
}
