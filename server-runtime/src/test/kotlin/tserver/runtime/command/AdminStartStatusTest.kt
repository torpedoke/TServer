package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.RoomStartState
import tserver.game.*

class AdminStartStatusTest {
    @Test
    fun loadingDoesNotClaimThatTheGameHasStarted() {
        AdminCommandFixture().use { f ->
            f.startAttempt = MatchStartAttempt(7, f.game.generation, MatchStartState.LOADING, "峡谷.tmx")
            val response = f.execute("status")
            assertEquals(CommandStatus.SUCCESS, response.status)
            assertTrue(response.text.contains("LOADING"), response.text)
            assertTrue(response.text.contains("请求已受理/加载中，尚未确认开局完成"), response.text)
            assertTrue(response.text.contains("#7"), response.text)
            assertFalse(response.text.contains("引擎已确认运行"))
            assertEquals(RoomStartState.LOADING, f.commands.matchStartDiagnostic()?.state)
            assertEquals(7L, f.commands.matchStartDiagnostic()?.attemptId)
            assertEquals(f.game.generation.value, f.commands.matchStartDiagnostic()?.generation)
        }
    }

    @Test
    fun runningIsDisplayedOnlyWhenTheEngineReportConfirmsIt() {
        AdminCommandFixture().use { f ->
            f.game.phase = EnginePhase.IN_MATCH
            f.startAttempt = MatchStartAttempt(8, f.game.generation, MatchStartState.RUNNING, "峡谷.tmx")
            val response = f.execute("status")
            assertTrue(response.text.contains("RUNNING：引擎已确认运行"), response.text)
            assertFalse(response.text.contains("加载中"))
            assertFalse(response.text.contains("room restart"))
            assertEquals(RoomStartState.RUNNING, f.commands.matchStartDiagnostic()?.state)
        }
    }

    @Test
    fun failedStatusAndPublicBridgeKeepFailureReasonAndExplicitRebuildInstruction() {
        AdminCommandFixture().use { f ->
            f.startAttempt = MatchStartAttempt(9, f.game.generation, MatchStartState.FAILED, "坏地图.tmx",
                OperationFailureCode.START_FAILED_REBUILD_REQUIRED, "地图不是正交格式，加载失败")
            val response = f.execute("status")
            assertTrue(response.text.contains("FAILED"), response.text)
            assertTrue(response.text.contains("START_FAILED_REBUILD_REQUIRED"), response.text)
            assertTrue(response.text.contains("地图不是正交格式，加载失败"), response.text)
            assertTrue(response.text.contains("room restart"), response.text)
            assertTrue(response.text.contains("rebuildRequired=true"), response.text)
            assertFalse(response.text.contains("引擎已确认运行"))
            val diagnostic = f.commands.matchStartDiagnostic()!!
            assertEquals(RoomStartState.FAILED, diagnostic.state)
            assertEquals("START_FAILED_REBUILD_REQUIRED", diagnostic.failureCode)
            assertEquals("坏地图.tmx", diagnostic.mapId)
            assertEquals("地图不是正交格式，加载失败", diagnostic.failureReason)
            assertTrue(diagnostic.rebuildRequired)
        }
    }

    @Test
    fun absenceOfStartFactsDoesNotInventAnAttempt() {
        AdminCommandFixture().use { f ->
            val response = f.execute("status")
            assertEquals(CommandStatus.SUCCESS, response.status)
            assertFalse(response.text.contains("开局尝试"))
            assertNull(f.commands.matchStartDiagnostic())
        }
    }
}
