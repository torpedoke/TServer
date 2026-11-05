package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tserver.game.*

class AdminLobbyReadbackTest {
    @ParameterizedTest
    @ValueSource(strings = ["settings set income 2", "settings set revealedmap true", "settings set roomlock true", "settings set unitcap 750",
        "player team #2 3", "player move #2 4", "player spectate #2", "player swap #2 #3", "ai add 3", "ai clear"])
    fun backendAcceptedWithoutAnObservedEffectIsNeverSuccess(text: String) {
        AdminCommandFixture().use { f ->
            f.onCall = { _, _ -> OperationResult.Accepted }
            val response = f.execute(text)
            assertEquals(CommandStatus.FAILED, response.status, text + ":" + response.text)
            assertTrue(response.text.contains("UNKNOWN"), response.text)
            assertTrue(response.text.contains("ENGINE_OPERATION_UNCONFIRMED"), response.text)
            assertTrue(response.text.contains("勿盲重试"), response.text)
            assertEquals(1, f.calls.size, "Must not continue batch or retry an unconfirmed effect")
        }
    }

    @Test
    fun unknownRequestedRuleDoesNotEnterTheBackendButUnrequestedUnknownRulesDoNotBlockOldSettings() {
        for (text in listOf("revealedmap true", "roomlock true", "unitcap 750")) AdminCommandFixture().use { f ->
            f.rules = LobbyRulesObservation(fixedTeams = false, allowSpectators = true, capacity = 10)
            val response = f.execute("settings set " + text)
            assertEquals(CommandStatus.FAILED, response.status)
            assertTrue(response.text.contains("FACTS_UNAVAILABLE"), response.text)
            assertFalse(response.text.contains("UNKNOWN"), response.text)
            assertTrue(f.calls.isEmpty())
            assertEquals(CommandStatus.SUCCESS, f.execute("settings set income 2").status)
            assertEquals(1, f.calls.size)
        }
        AdminCommandFixture().use { f ->
            f.settings = null
            val response = f.execute("settings set income 2")
            assertEquals(CommandStatus.FAILED, response.status)
            assertTrue(response.text.contains("FACTS_UNAVAILABLE"), response.text)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun nullRuleAfterAnAcceptedWriteIsUnknownNotTheRequestedValue() {
        for (text in listOf("revealedmap true", "roomlock true", "unitcap 750")) AdminCommandFixture().use { f ->
            f.onCall = { _, _ -> f.rules = null; OperationResult.Accepted }
            val response = f.execute("settings set " + text)
            assertEquals(CommandStatus.FAILED, response.status)
            assertTrue(response.text.contains("UNKNOWN"), response.text)
            assertEquals(1, f.calls.size)
        }
    }

    @Test
    fun missingOperationCapabilityIsReportedUnsupportedWithoutInvokingIt() {
        for (text in listOf("settings set income 2", "player team #2 3", "player move #2 4", "player swap #2 #3", "ai add", "ai clear")) {
            AdminCommandFixture().use { f ->
                f.support = emptySet()
                val response = f.execute(text)
                assertEquals(CommandStatus.FAILED, response.status, text)
                assertTrue(response.text.contains("UNSUPPORTED"), response.text)
                assertTrue(f.calls.isEmpty())
            }
        }
    }

    @Test
    fun secondAcceptedAiWithoutEffectLeavesFirstConfirmedAndStopsRemainingWork() {
        AdminCommandFixture().use { f ->
            f.onCall = { number, _ -> if (number == 2) OperationResult.Accepted else null }
            val response = f.execute("ai add 4")
            assertEquals(CommandStatus.FAILED, response.status)
            assertEquals(2, f.calls.size)
            assertTrue(response.text.contains("已确认 1"), response.text)
            assertTrue(response.text.contains("UNKNOWN 1"), response.text)
            assertTrue(response.text.contains("未执行 2"), response.text)
        }
    }

    @Test
    fun aSwapIsNotConfirmedUnlessBothPreciseTargetsReachTheirDestinations() {
        for (changed in listOf("first", "second", "replacement")) AdminCommandFixture().use { f ->
            f.onCall = { _, request ->
                val swap = request.action as LobbyAction.SwapPlayers
                if (changed == "first") f.replace(swap.first.player) { it.copy(slot = 4) }
                else if (changed == "second") f.replace(swap.second.player) { it.copy(slot = 4) }
                else f.replace(swap.second.player) { it.copy(joinSequence = 20) }
                OperationResult.Accepted
            }
            val response = f.execute("player swap #2 #3")
            assertEquals(CommandStatus.FAILED, response.status, changed)
            assertTrue(response.text.contains("UNKNOWN"), response.text)
        }
    }

    @Test
    fun postWriteScopeChangeOrSnapshotFailureNeverTurnsAcceptedIntoConfirmed() {
        for (change in listOf("generation", "instance", "phase", "start-failed", "snapshot")) AdminCommandFixture().use { f ->
            f.onCall = { _, _ ->
                when (change) {
                    "generation" -> f.game.generation = MatchGeneration(2)
                    "instance" -> f.game.messageInstanceId = "replacement"
                    "phase" -> f.game.phase = EnginePhase.IN_MATCH
                    "start-failed" -> f.startAttempt = MatchStartAttempt(1, f.game.generation, MatchStartState.FAILED,
                        failureCode = OperationFailureCode.START_FAILED_REBUILD_REQUIRED, failureReason = "加载失败")
                    else -> f.snapshotFailure = true
                }
                null
            }
            val response = f.execute("settings set income 2")
            assertEquals(CommandStatus.FAILED, response.status, change)
            assertTrue(response.text.contains("UNKNOWN"), response.text)
            assertEquals(1, f.calls.size)
        }
    }

    @Test
    fun canonicalCreditDefaultAndPresetZeroAreEquivalentObservedEffects() {
        AdminCommandFixture().use { f ->
            f.onCall = { _, _ ->
                f.settings = f.settings!!.copy(startingCredits = StartingCredits.Preset(0))
                OperationResult.Accepted
            }
            assertEquals(CommandStatus.SUCCESS, f.execute("settings set credits default").status)
        }
    }
}
