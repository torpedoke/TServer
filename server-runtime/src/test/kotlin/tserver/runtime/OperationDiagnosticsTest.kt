package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*

class OperationDiagnosticsTest {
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
