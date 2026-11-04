package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tserver.game.*

class AdminAiCommandsTest {
    @ParameterizedTest
    @ValueSource(strings = ["ai add 0", "ai add -1", "ai add 65", "ai add 2147483648", "ai add all", "ai add 2 extra", "ai fill extra", "ai clear extra"])
    fun invalidOrUnboundedBatchArgumentsNeverWrite(text: String) {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute(text).status)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun addDefaultsToOneAndMaximumBatchDoesNotExceedSixtyFour() {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.SUCCESS, f.execute("ai add").status)
            assertEquals(1, f.calls.size)
        }
        AdminCommandFixture().use { f ->
            f.rules = f.rules!!.copy(capacity = 100)
            val response = f.execute("ai add 64")
            assertEquals(CommandStatus.SUCCESS, response.status, response.text)
            assertEquals(64, f.calls.size)
            assertTrue(response.text.contains("已确认 64"), response.text)
            assertTrue(response.text.contains("不是原子事务"), response.text)
        }
    }

    @Test
    fun rejectedSecondAddReportsPriorSuccessAndAllUnexecutedStepsWithoutRetry() {
        AdminCommandFixture().use { f ->
            f.onCall = { number, _ -> if (number == 2) OperationResult.Rejected(RejectReason.INVALID_STATE,
                OperationRejectionDetail(OperationFailureCode.NO_FREE_SLOTS, "test-admission", mapOf(EXECUTION_NOT_STARTED to "true"))) else null }
            val response = f.execute("ai add 4")
            assertEquals(CommandStatus.FAILED, response.status)
            assertEquals(2, f.calls.size)
            assertTrue(response.text.contains("已确认 1"), response.text)
            assertTrue(response.text.contains("UNKNOWN 0"), response.text)
            assertTrue(response.text.contains("未执行 3"), response.text)
            assertTrue(response.text.contains("NO_FREE_SLOTS"), response.text)
        }
    }

    @Test
    fun unknownSecondAddSeparatesUnknownFromUnexecutedAndStopsImmediately() {
        for (mode in listOf("unconfirmed", "legacy", "throw")) AdminCommandFixture().use { f ->
            f.onCall = { number, _ -> if (number != 2) null else when (mode) {
                "unconfirmed" -> OperationResult.Rejected(RejectReason.INVALID_STATE,
                    OperationRejectionDetail(OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, "test-engine"))
                "legacy" -> OperationResult.Rejected(RejectReason.INVALID_STATE)
                else -> error("test engine may already have applied this call")
            } }
            val response = f.execute("ai add 4")
            assertEquals(CommandStatus.FAILED, response.status, mode)
            assertEquals(2, f.calls.size, mode)
            assertTrue(response.text.contains("已确认 1"), response.text)
            assertTrue(response.text.contains("UNKNOWN 1"), response.text)
            assertTrue(response.text.contains("未执行 2"), response.text)
            assertTrue(response.text.contains("勿盲重试"), response.text)
        }
    }

    @Test
    fun fillFreezesCountAndDoesNotChaseSlotsFreedDuringTheBatch() {
        AdminCommandFixture().use { f ->
            f.rules = f.rules!!.copy(capacity = 5)
            f.onCall = { number, _ ->
                if (number == 1) {
                    // The first AI takes an originally empty slot; an unrelated player then leaves.
                    // The next step sees that newly free slot, but the batch must not grow its count.
                    f.addAi(3, 30)
                    f.game.players = f.game.players.filterNot { it.id == f.guest }
                    OperationResult.Accepted
                } else null
            }
            val response = f.execute("ai fill")
            assertEquals(CommandStatus.SUCCESS, response.status, response.text)
            assertEquals(2, f.calls.size)
            assertEquals(4, f.game.players.count { it.connected }, "Must not chase the extra slot freed after planning")
        }
    }

    @Test
    fun fillRejectsUnknownOrOversizedCapacityAndStopsWhenCapacityChanges() {
        for (capacity in listOf<Int?>(null, 0, 200)) AdminCommandFixture().use { f ->
            f.rules = f.rules!!.copy(capacity = capacity)
            assertNotEquals(CommandStatus.SUCCESS, f.execute("ai fill").status)
            assertTrue(f.calls.isEmpty())
        }
        AdminCommandFixture().use { f ->
            f.onCall = { number, _ -> if (number == 1) f.rules = f.rules!!.copy(capacity = 20); null }
            val response = f.execute("ai fill")
            assertEquals(CommandStatus.STALE, response.status)
            assertEquals(1, f.calls.size)
            assertTrue(response.text.contains("已确认 1"), response.text)
            assertTrue(response.text.contains("未执行 6"), response.text)
        }
    }

    @Test
    fun batchRechecksControllerAndGenerationBeforeEveryStep() {
        for (change in listOf("controller", "generation", "incarnation", "phase")) AdminCommandFixture().use { f ->
            f.onCall = { number, _ ->
                if (number == 1) when (change) {
                    "controller" -> f.game.controller = f.guest
                    "generation" -> f.game.generation = MatchGeneration(2)
                    "incarnation" -> f.replace(f.host) { it.copy(joinSequence = 99) }
                    else -> f.game.phase = EnginePhase.IN_MATCH
                }
                null
            }
            val response = f.execute("ai add 3", CommandSource.Player(f.host))
            assertNotEquals(CommandStatus.SUCCESS, response.status, change)
            assertEquals(1, f.calls.size, change)
            assertTrue(response.text.contains(if (change == "controller") "已确认 1" else "已确认 0"), response.text)
            assertTrue(response.text.contains(if (change == "controller") "UNKNOWN 0" else "UNKNOWN 1"), response.text)
            assertTrue(response.text.contains("未执行 2"), response.text)
            assertEquals(RoomActor.Player(f.host), f.calls.single().actor)
        }
    }

    @Test
    fun clearFreezesAllAiIncarnationsAndDoesNotRemoveAReplacement() {
        for (change in listOf("id", "join", "slot", "type", "disconnect")) AdminCommandFixture().use { f ->
            val second = PlayerId("second-ai")
            f.addAi(3, 4, second)
            f.onCall = { number, _ ->
                if (number == 1) f.replace(second) { when (change) {
                    "id" -> it.copy(id = PlayerId("replacement"))
                    "join" -> it.copy(joinSequence = 44)
                    "slot" -> it.copy(slot = 4)
                    "type" -> it.copy(ai = false, remoteHuman = true)
                    else -> it.copy(connected = false)
                } }
                null
            }
            val response = f.execute("ai clear")
            assertEquals(CommandStatus.STALE, response.status, change + ":" + response.text)
            assertEquals(1, f.calls.size, change)
            assertEquals(LobbyAction.RemoveAi(LobbyMemberReference(f.ai, 3, 2)), f.calls.single().action)
            assertTrue(response.text.contains("已确认 1"), response.text)
            assertTrue(response.text.contains("未执行 1"), response.text)
        }
    }

    @Test
    fun clearDoesNotGrowTheFrozenTargetSetWhenANewAiAppears() {
        AdminCommandFixture().use { f ->
            f.onCall = { number, _ -> if (number == 1) f.addAi(3, 30); null }
            assertEquals(CommandStatus.SUCCESS, f.execute("ai clear").status)
            assertEquals(1, f.calls.size)
            assertTrue(f.game.players.any { it.joinSequence == 30L && it.ai == true })
        }
    }

    @Test
    fun clearUnknownOutcomeIsNotReportedAsRemovalOrRetried() {
        AdminCommandFixture().use { f ->
            f.addAi(3, 4)
            f.addAi(4, 5)
            f.onCall = { number, _ -> if (number == 2) OperationResult.Rejected(RejectReason.INVALID_STATE,
                OperationRejectionDetail(OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, "remove-ai")) else null }
            val response = f.execute("ai clear")
            assertEquals(CommandStatus.FAILED, response.status)
            assertEquals(2, f.calls.size)
            assertTrue(response.text.contains("已确认 1"), response.text)
            assertTrue(response.text.contains("UNKNOWN 1"), response.text)
            assertTrue(response.text.contains("未执行 1"), response.text)
        }
    }

    @Test
    fun clearExplicitlyReportsSkippedUnknownAndNeverClassifiesNonHumanAsAi() {
        AdminCommandFixture().use { f ->
            f.game.players = f.game.players + PlayerView(PlayerId("unknown"), f.game.generation, 3, true, false, 4, ai = null)
            val response = f.execute("ai clear")
            assertEquals(CommandStatus.FAILED, response.status, response.text)
            assertTrue(response.text.contains("另跳过身份/AI类型未确认成员 1"), response.text)
            assertEquals(1, f.calls.size)
            assertTrue(f.game.players.any { it.id.value == "unknown" })
            assertTrue(f.game.players.any { it.id == f.host })
        }
    }

    @Test
    fun tooManyClearTargetsIsRejectedBeforeTheFirstMutation() {
        AdminCommandFixture().use { f ->
            for (slot in 3..66) f.addAi(slot, (slot + 1).toLong())
            assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute("ai clear").status)
            assertTrue(f.calls.isEmpty())
        }
    }
}
