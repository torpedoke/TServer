package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*

class OperationDiagnosticsTest {
    @Test fun startBlockersDescribeWhatTheHostCanObserve() {
        val messages = mapOf(
            "sync_reserved" to "尚未由游戏连接认领", "sync_registering" to "注册完成",
            "connection_closing" to "关闭确认", "sync_presence" to "报告就绪",
            "sync_connection" to "等待同步确认", "maintenance" to "维护结束",
        )
        for ((blocker, expected) in messages) {
            val code = if (blocker == "maintenance") OperationFailureCode.HANDSHAKES_PENDING else OperationFailureCode.MOD_SYNC_PENDING
            val result = OperationResult.Rejected(RejectReason.INVALID_STATE,
                OperationRejectionDetail(code, "test", mapOf("blocker" to blocker)))
            assertTrue(operationRejectionText(result).contains(expected), blocker)
            assertTrue(operationDiagnostic(result).contains("blocker=$blocker"))
        }
    }

    @org.junit.jupiter.api.Test fun coordinationBlocksExplainTheActionableReason() {
        val result = tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE,
            tserver.game.OperationRejectionDetail(tserver.game.OperationFailureCode.POLICY_DENIED, "session",
                mapOf("coordination" to "SCOPE_EXECUTION_UNCERTAIN")))
        org.junit.jupiter.api.Assertions.assertTrue(operationRejectionText(result).contains("重建房间"))
        org.junit.jupiter.api.Assertions.assertTrue(operationRejectionText(result).contains("结果未知"))
    }

    @Test fun fullRoomAndPendingHandshakeNeverPretendToBeWrongPhase() {
        for (code in listOf(OperationFailureCode.NO_FREE_SLOTS, OperationFailureCode.HANDSHAKES_PENDING)) {
            val result = OperationResult.Rejected(RejectReason.INVALID_STATE,
                OperationRejectionDetail(code, "admission", mapOf("pending" to "2", "limit" to "16")))
            val message = operationRejectionText(result)
            assertFalse(message.contains("阶段"))
            assertTrue(message.contains("2")); assertTrue(message.contains("16"))
            assertTrue(operationDiagnostic(result).contains("code=" + code.name))
        }
        assertTrue(operationRejectionText(OperationResult.Rejected(RejectReason.INVALID_STATE)).contains("未提供细化原因"))
    }

    @Test fun uncertainAiResultNeverReportsAStartFailure() {
        val result = OperationResult.Rejected(RejectReason.INVALID_STATE,
            OperationRejectionDetail(OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, "engine",
                mapOf("operation" to "add-ai")))
        assertTrue(operationRejectionText(result).contains("结果未确认"))
        assertFalse(operationRejectionText(result).contains("拒绝开局"))
        assertTrue(result.toRoomRequestResult() is RoomRequestResult.Unknown)
    }

    @Test fun logContextCannotInjectNewLogLines() {
        val result = OperationResult.Rejected(RejectReason.INVALID_STATE,
            OperationRejectionDetail(OperationFailureCode.MAP_SOURCE_UNAVAILABLE, "engine\nforged",
                mapOf("map" to "name\r\nspoof", "limit" to "16")))
        assertFalse(operationDiagnostic(result).contains('\n'))
        assertFalse(operationRejectionText(result).contains('\r'))
        assertTrue(operationRejectionText(result).contains("地图文件不可用"))
    }
}
