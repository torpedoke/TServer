package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.room.*
import java.time.Duration

class StandaloneAdmissionControllerTest {
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
    private fun ledger() = RoomAdmissionLedger(room, CompatibilityKey("p", "c"), RedirectEndpoint("localhost", 5123),
        capacity = 0, mode = AdmissionMode.OPEN)
    private fun conn(id: String) = ConnectionRef(room, ConnectionId(id))
    @Test fun backendCapacityAndAiOnlyPublicationDoNotDoubleCountAdmittedHumans() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val l = ledger(); var limit = 2
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { limit }, { true })
        controller.step(); assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("one")))
        assertEquals(RoomResult.Value(Unit), l.admit(conn("one")))
        game.players = listOf(
            PlayerView(PlayerId("one"), game.generation, 0, true, true, 1, ai = false),
            PlayerView(PlayerId("ai"), game.generation, 1, true, false, 2, ai = true))
        controller.step(); assertEquals(RoomCapacity(2, 2, 0), l.capacitySnapshot())
        limit = 0; controller.step(); assertEquals(2, l.capacitySnapshot().occupied)
        assertEquals(RoomResult.Value(Unit), l.admit(conn("one")))
        controller.close(); assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), l.claimDirect(conn("late")))
    }
    @Test fun samplingFailureImmediatelyClosesPreviousFreshGate() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }; val l = ledger(); var fail = false
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), {
            if (fail) throw IllegalStateException("capacity missing"); 1
        }, { true })
        controller.step(); assertEquals(1, l.capacitySnapshot().available)
        fail = true; controller.step()
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.claimDirect(conn("late")))
        fail = false; controller.step()
        assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("after")))
    }
    @Test fun startGuardWaitsForClaimsAndReopensOnlyAfterKnownReturnToLobby() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }; val l = ledger()
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { 2 }, { true })
        controller.step(); l.claimDirect(conn("one")); var calls = 0
        assertEquals(OperationFailureCode.HANDSHAKES_PENDING, (controller.guardStart { calls++; OperationResult.Accepted } as OperationResult.Rejected).detail?.code)
        assertEquals(0, calls)
        assertEquals(RoomResult.Value(Unit), l.admit(conn("one")))
        assertEquals(OperationResult.Accepted, controller.guardStart { calls++; game.phase = EnginePhase.IN_MATCH; OperationResult.Accepted })
        controller.step(); assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.claimDirect(conn("two")))
        game.phase = EnginePhase.LOBBY; game.generation = MatchGeneration(2); controller.step()
        assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("two")))
    }
    @Test fun rejectedStartReleasesBarrierAndSlowOrChangingSamplesCannotPublishAllow() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }; val l = ledger(); var now = 0L; var slow = false; var changed = false
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), {
            if (slow) now += Duration.ofSeconds(5).toNanos(); 2
        }, { if (changed) game.phase = EnginePhase.IN_MATCH; true }, nanoTime = { now })
        controller.step()
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), controller.guardStart { OperationResult.Rejected(RejectReason.INVALID_ARGUMENT) })
        controller.step(); assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("one"))); l.left(conn("one"))
        slow = true; controller.step(); assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.claimDirect(conn("two")))
        slow = false; changed = true; controller.step(); assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.claimDirect(conn("three")))
    }
    @Test fun fatalCapacityErrorIsRethrownAfterClosingGate() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }; val l = ledger(); var fatal = false
        val error = object : VirtualMachineError("test") {}
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { if (fatal) throw error; 1 }, { true })
        controller.step(); fatal = true
        assertSame(error, assertThrows(VirtualMachineError::class.java) { controller.step() })
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.claimDirect(conn("late")))
    }
    @Test fun unknownBackendCapacityImmediatelyClosesGate() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }; val l = ledger(); var limit: Int? = 1
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { limit }, { true })
        controller.step(); limit = null; controller.step()
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.claimDirect(conn("late")))
        limit = 1; controller.step(); assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("after")))
    }
}
