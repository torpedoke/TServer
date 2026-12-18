package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.room.*
import java.time.Duration
import tserver.api.policy.*
import tserver.runtime.policy.RoomPolicyRuntime

class StandaloneAdmissionControllerTest {
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
    private fun ledger() = RoomAdmissionLedger(room, CompatibilityKey("p", "c"), RedirectEndpoint("localhost", 5123),
        capacity = 0, mode = AdmissionMode.OPEN)
    private fun conn(id: String) = ConnectionRef(room, ConnectionId(id))
    @Test fun totalAdmissionPolicyIsEvaluatedInMatch() {
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        val ledger = ledger()
        val authority = SessionResumeAuthority(ledger)
        val policies = RoomPolicyRuntime(room, PolicySelection(admissionGates = setOf(PolicyId("test", "gate"))))
        var calls = 0
        policies.forOwner("test") { true }.registerAdmissionGate("gate") { calls++; GateDecision.Deny(GateReason.POLICY) }
        val controller = StandaloneAdmissionController(ledger, GameSession(game.ports(), policyRuntime = policies),
            { 1 }, { true }, resumeAuthority = authority)
        controller.step()
        assertEquals(1, calls)
        assertFalse(authority.status().available)
    }
    @Test fun resumeStatusClosesDuringStartAndWhenLifecycleCloses() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val ledger = ledger()
        val authority = SessionResumeAuthority(ledger)
        var accepting = true
        val controller = StandaloneAdmissionController(ledger, GameSession(game.ports()), { 1 }, { accepting }, resumeAuthority = authority)
        controller.step()
        assertTrue(authority.status().available)
        accepting = false; controller.step()
        assertFalse(authority.status().available)
        accepting = true; controller.step()
        assertTrue(authority.status().available)
        assertEquals(OperationResult.Accepted, controller.guardStart { OperationResult.Accepted })
        controller.step()
        assertFalse(authority.status().available)
        controller.close()
    }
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
    @Test fun configuredCapacityCapsStandaloneAdmissionBelowEnginePhysicalCapacity() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val l = ledger()
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { 10 }, { true },
            configuredCapacity = 4)
        controller.step()
        assertEquals(RoomCapacity(4, 0, 0), l.capacitySnapshot())
        for (id in listOf("one", "two", "three", "four"))
            assertEquals(RoomResult.Value(Unit), l.claimDirect(conn(id)))
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.claimDirect(conn("five")))
        // Re-publication must not overwrite the configured limit with the engine's ten slots.
        controller.step()
        assertEquals(RoomCapacity(4, 0, 4), l.capacitySnapshot())
        l.left(conn("one"))
        assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("replacement")))
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.claimDirect(conn("still-full")))
        controller.close()
    }

    @Test fun configuredCapacityNeverExceedsBackendAndFollowsBackendShrinkAndRecovery() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val l = ledger(); var backend = 10
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { backend }, { true },
            configuredCapacity = 12)
        controller.step(); assertEquals(10, l.capacitySnapshot().limit)
        backend = 2
        controller.step(); assertEquals(2, l.capacitySnapshot().limit)
        backend = 16
        controller.step(); assertEquals(12, l.capacitySnapshot().limit)
        controller.close()
    }

    @Test fun absentConfiguredCapacityPreservesBackendDrivenAdmission() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val l = ledger(); var backend = 10
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { backend }, { true })
        controller.step(); assertEquals(10, l.capacitySnapshot().limit)
        backend = 13
        controller.step(); assertEquals(13, l.capacitySnapshot().limit)
        controller.close()
    }

    @Test fun configuredLimitIsSharedByAiHumansHandoffAndSyncReservations() {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(PlayerId("ai"), generation, 0, true, false, 1, ai = true))
        }
        val l = ledger()
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { 10 }, { true },
            configuredCapacity = 4)
        controller.step(); l.publishSyncScope("scope")
        assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("human")))
        assertEquals(RoomResult.Value(Unit), l.admit(conn("human")))
        val handoff = ReservationRequest(TransferId("handoff"), conn("source"), room,
            CompatibilityKey("p", "c"), RequestBudget(Duration.ofSeconds(10)))
        assertTrue(l.reserve(handoff).result() is RoomResult.Value)
        val token = "a".repeat(64)
        assertTrue(l.reserveSync("scope", token) is RoomResult.Value)
        controller.step()
        assertEquals(RoomCapacity(4, 2, 2), l.capacitySnapshot())
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.claimDirect(conn("fifth")))
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.reserveSync("scope", "b".repeat(64)))
        assertEquals(RoomResult.Rejected(RoomFailure.FULL),
            l.reserve(handoff.copy(transfer = TransferId("overflow"))).result())
        assertFalse(l.addExistingSlot { fail("Full logical capacity must reject AI before invoking native add") })
        l.releaseSync("scope", token)
        assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("replacement")))
        assertEquals(RoomCapacity(4, 2, 2), l.capacitySnapshot())
        controller.close()
    }

    @Test fun configuredCapacityCannotReplaceUnknownOrInvalidBackendFacts() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val l = ledger(); var backend: Int? = 10
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { backend }, { true },
            configuredCapacity = 4)
        controller.step()
        for (invalid in listOf(null, -1)) {
            backend = invalid; controller.step()
            assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.claimDirect(conn("unavailable")))
            backend = 10; controller.step()
            assertEquals(4, l.capacitySnapshot().limit)
        }
        backend = 0; controller.step()
        assertEquals(0, l.capacitySnapshot().limit)
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.claimDirect(conn("zero")))
        backend = 10; controller.step()
        assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("recovered")))
        controller.close()
    }

    @Test fun backendShrinkUnderConfiguredLimitDoesNotEvictAdmittedConnections() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val l = ledger(); var backend = 10
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { backend }, { true },
            configuredCapacity = 4)
        controller.step()
        for (id in listOf("one", "two")) {
            assertEquals(RoomResult.Value(Unit), l.claimDirect(conn(id)))
            assertEquals(RoomResult.Value(Unit), l.admit(conn(id)))
        }
        assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("pending")))
        backend = 1; controller.step()
        assertEquals(RoomCapacity(1, 2, 1), l.capacitySnapshot())
        assertEquals(RoomResult.Value(Unit), l.admit(conn("one")))
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.admit(conn("pending")))
        assertEquals(RoomCapacity(1, 2, 1), l.capacitySnapshot())
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.claimDirect(conn("late")))
        l.left(conn("pending"))
        backend = 10; controller.step()
        assertEquals(RoomCapacity(4, 2, 0), l.capacitySnapshot())
        assertEquals(RoomResult.Value(Unit), l.claimDirect(conn("after")))
        controller.close()
    }

    @Test fun configuredCapacityMustBePositive() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        for (invalid in listOf(0, -1)) {
            assertThrows(IllegalArgumentException::class.java) {
                StandaloneAdmissionController(ledger(), GameSession(game.ports()), { 10 }, { true },
                    configuredCapacity = invalid)
            }
        }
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
    @Test fun syncReservationWaitsThroughStartAndTransitionalReturnUsesTheRealPublisher() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }; val l = ledger()
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { 1 }, { true })
        l.publishSyncScope("scope"); controller.step()
        val token = "a".repeat(64)
        assertTrue(l.reserveSync("scope", token) is RoomResult.Value)
        val pending = controller.guardStart { fail("Sync lease must block start") } as OperationResult.Rejected
        assertEquals(OperationFailureCode.MOD_SYNC_PENDING, pending.detail?.code)
        assertFalse(l.startInProgress())
        l.releaseSync("scope", token)
        assertEquals(OperationResult.Accepted, controller.guardStart { OperationResult.Accepted })
        controller.step()
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.reserveSync("scope", "b".repeat(64)))
        game.phase = EnginePhase.IN_MATCH; controller.step()
        game.phase = EnginePhase.READY; controller.step()
        game.phase = EnginePhase.LOBBY; controller.step()
        assertTrue(l.reserveSync("scope", "c".repeat(64)) is RoomResult.Value)
    }

    @Test fun publisherMaintainsExpiredSyncLeaseHistoryWithoutASecondLedger() {
        var now = 0L
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val l = RoomAdmissionLedger(room, CompatibilityKey("p", "c"), RedirectEndpoint("localhost", 5123),
            capacity = 1, mode = AdmissionMode.OPEN, maxRecords = 2, nanoTime = { now })
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), { 1 }, { true }, nanoTime = { now })
        controller.step(); l.publishSyncScope("scope")
        for (token in listOf("a".repeat(64), "b".repeat(64))) {
            assertTrue(l.reserveSync("scope", token) is RoomResult.Value)
            l.releaseSync("scope", token)
        }
        assertEquals(RoomResult.Rejected(RoomFailure.LIMIT_REACHED), l.reserveSync("scope", "c".repeat(64)))
        now = Duration.ofMinutes(11).toNanos(); controller.step()
        assertTrue(l.reserveSync("scope", "c".repeat(64)) is RoomResult.Value)
    }

    @Test fun aiAddedWhileSamplingCannotBeOverwrittenByAnEarlierRosterCount() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }; val l = ledger()
        var addDuringSample = false
        val controller = StandaloneAdmissionController(l, GameSession(game.ports()), {
            if (addDuringSample) {
                addDuringSample = false
                assertTrue(l.addExistingSlot { true })
            }
            1
        }, { true })
        controller.step(); l.publishSyncScope("scope")
        addDuringSample = true
        controller.step()
        // The sampled roster still has zero AI; the revision must retain the committed add.
        assertEquals(RoomCapacity(1, 1, 0), l.capacitySnapshot())
        assertEquals(tserver.room.RoomResult.Rejected(RoomFailure.FULL), l.reserveSync("scope", "a".repeat(64)))
        game.players = listOf(PlayerView(PlayerId("ai"), game.generation, 0, true, false, 1, ai = true))
        controller.step(); assertEquals(RoomCapacity(1, 1, 0), l.capacitySnapshot())
        game.players = emptyList(); controller.step()
        assertTrue(l.reserveSync("scope", "b".repeat(64)) is RoomResult.Value)
    }

}
