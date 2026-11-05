package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.game.*
import tserver.runtime.room.PluginRoomAutomationAdapter

class AdminUncertaintyCoordinationTest {
    @Test fun manualFalseAcceptanceVetoesSameBoundaryAutoStartAndLaterWritesWithoutResettingThePluginLease() {
        AdminCommandFixture().use { f ->
            val starter = PluginRoomAutomationAdapter("auto-start", f.session, { true })
            var admitted: RoomStartResult? = null
            starter.subscribe { admitted = starter.requestStart(it) }
            val coordinator = f.session.automationCoordinator
            val before = f.raw()
            coordinator.begin(before)
            try {
                starter.observe(before)
                assertEquals(RoomStartResult.ACCEPTED, admitted)
                coordinator.executeLobby()
                f.onCall = { _, _ -> OperationResult.Accepted } // No effect, as with a lost/delayed backend write.
                val unknown = f.execute("settings set income 2")
                assertEquals(CommandStatus.FAILED, unknown.status)
                assertTrue(unknown.text.contains("UNKNOWN"), unknown.text)
                assertTrue(coordinator.diagnosticSnapshot().unknownScope)
                coordinator.executeLifecycle()
            } finally { if (!coordinator.idle) coordinator.abort() }
            assertEquals(0, f.game.startCalls)
            assertEquals("SCOPE_EXECUTION_UNCERTAIN", starter.drainExecutions().results.single().code)
            assertFalse(f.session.admissionPolicyAllows())
            f.onCall = null
            val calls = f.calls.size
            val retry = f.execute("settings set income 2")
            assertEquals(CommandStatus.FAILED, retry.status)
            assertTrue(retry.text.contains("重建"), retry.text)
            assertEquals(calls, f.calls.size, "a fresh command ID must not escape the same scope quarantine")
            starter.observe(f.raw())
            assertEquals(RoomStartResult.FAILED, admitted)
            assertEquals(0, f.game.startCalls)
            assertEquals(calls, f.calls.size)
            starter.close()
            // A new plugin lease or idempotency key in the same room cannot escape the quarantine.
            val writer = PluginRoomAutomationAdapter("fresh-writer", f.session, { true })
            var planResult: LobbyPlanSubmission? = null
            writer.subscribe { snap ->
                val state = (writer.lobbyAutomation.snapshot(snap) as LobbyStateResult.Available).state
                planResult = writer.lobbyAutomation.submit(snap, "fresh-key",
                    LobbyPlan(state.revision, listOf(LobbyChange.SettingsPatch(noNukes = true))))
            }
            writer.observe(f.raw())
            assertEquals(LobbyPlanSubmission.Rejected(LobbyPlanCode.SCOPE_UNCERTAIN), planResult)
            assertEquals(calls, f.calls.size)
            writer.close()
        }
    }

    @Test fun thrownOrUncertainBackendAlsoQuarantinesButDefiniteRejectionAndPreflightDoNot() {
        for (kind in 0..3) AdminCommandFixture().use { f ->
            f.onCall = { _, _ -> when (kind) {
                0 -> throw IllegalStateException("write effect unknown")
                1 -> OperationResult.Rejected(RejectReason.INVALID_STATE)
                2 -> OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
                else -> null
            } }
            val result = f.execute(if (kind == 3) "settings set unitcap 0" else "settings set income 2")
            val unknown = kind <= 1
            assertEquals(unknown, f.session.automationCoordinator.diagnosticSnapshot().unknownScope, result.text)
            assertEquals(!unknown, f.session.admissionPolicyAllows())
            if (unknown) assertTrue(result.text.contains("UNKNOWN"), result.text)
        }
    }

    @Test fun memberChangingBetweenReadbackPreparationAndSessionPreflightNeverCreatesFalseUnknownQuarantine() {
        for (move in listOf(true, false)) AdminCommandFixture().use { f ->
            val before = f.raw()
            val target = before.players.single { it.id == f.guest }
            // Equivalent to a native update landing between the command's snapshot and final session preflight.
            f.replace(f.guest) { if (move) it.copy(slot = 5) else it.copy(joinSequence = it.joinSequence + 1) }
            val result = adminWrite(f.session, f.invocation(), LobbyAction.SetTeam(f.guest, LobbyTeam.Fixed(2),
                expectedSlot = target.slot, expectedJoinSequence = target.joinSequence), before) as AdminWriteResult.Stopped
            assertFalse(result.unknown, result.reply.text)
            assertTrue(result.reply.text.contains("STALE_FACTS"), result.reply.text)
            assertFalse(f.session.automationCoordinator.diagnosticSnapshot().unknownScope)
            assertTrue(f.calls.isEmpty())
            assertTrue(f.session.admissionPolicyAllows())
        }
    }

    @Test fun failedManualAiStepQuarantinesTheScopeAfterConfirmedEarlierSteps() {
        AdminCommandFixture().use { f ->
            f.onCall = { index, _ -> if (index == 2) OperationResult.Accepted else null }
            val result = f.execute("ai add 3")
            assertEquals(CommandStatus.FAILED, result.status)
            assertTrue(result.text.contains("已确认 1"), result.text)
            assertTrue(result.text.contains("UNKNOWN 1"), result.text)
            assertTrue(result.text.contains("未执行 1"), result.text)
            assertTrue(f.session.automationCoordinator.diagnosticSnapshot().unknownScope)
            assertEquals(2, f.calls.size)
            assertEquals(0, f.game.startCalls)
            assertTrue(f.session.startMatch() is OperationResult.Rejected)
        }
    }
}
