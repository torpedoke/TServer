package tserver.runtime

import tserver.game.*

/** One translation shared by player replies, host logs and the application control surface. */
fun operationRejectionText(result: OperationResult.Rejected): String {
    val detail = result.detail ?: return when (result.reason) {
        RejectReason.UNSUPPORTED -> "暂不支持"
        RejectReason.INVALID_STATE -> "操作条件不满足，服务端未提供细化原因"
        RejectReason.STALE_GENERATION -> "对局代次已过期"
        RejectReason.DESTROYED -> "服务器已关闭"
        RejectReason.INVALID_CONFIGURATION -> "运行配置无效"
        RejectReason.LOAD_FAILED -> "引擎加载失败"
        RejectReason.RELEASE_FAILED -> "资源释放失败"
        RejectReason.OPEN_FAILED -> "战役室开放失败"
        RejectReason.NOT_AUTHORIZED -> "没有房间控制权限"
        RejectReason.INVALID_ARGUMENT -> "操作参数无效"
    }
    val message = when (detail.code) {
        OperationFailureCode.NO_FREE_SLOTS -> "没有空闲参赛位置"
        OperationFailureCode.HANDSHAKES_PENDING -> startBlockerText(detail.context["blocker"]) ?: "仍有连接正在完成握手，请稍后重试开局"
        OperationFailureCode.MAP_NOT_SELECTED -> "尚未选择地图"
        OperationFailureCode.MAP_SOURCE_UNAVAILABLE -> "选中的地图文件不可用，请重新选图"
        OperationFailureCode.MAP_TYPE_UNSUPPORTED -> "当前地图类型不支持开局"
        OperationFailureCode.MAP_CAPACITY_MISMATCH -> "地图需要的玩家位超出实际房间容量"
        OperationFailureCode.ALREADY_STARTING -> "开局已在处理中，请等待结果"
        OperationFailureCode.MOD_SYNC_PENDING -> startBlockerText(detail.context["blocker"]) ?: "房间仍有待处理的 Mod 同步记录，请稍后重试开局"
        OperationFailureCode.POLICY_DENIED -> when (detail.context["coordination"]) {
            "OBSERVATION_READ_ONLY" -> "当前为观察阶段，操作必须排队到执行阶段"
            "LOBBY_WRITES_NOT_CONFIRMED" -> "本轮大厅编排未全部确认，暂不允许开局"
            "SCOPE_EXECUTION_UNCERTAIN" -> "大厅编排结果未知，已暂停自动写入和开局；请管理员核验并重建房间"
            else -> "开局条件未满足（房间策略拒绝）"
        }
        OperationFailureCode.FACTS_UNAVAILABLE -> if (detail.context["blocker"] == "maintenance") "房间正在维护，请等待维护结束" else "房间状态尚未确认，请稍后重试"
        OperationFailureCode.STALE_FACTS -> "房间状态已变化，请重新操作"
        OperationFailureCode.WRONG_PHASE -> "当前房间阶段不支持该操作"
        OperationFailureCode.START_LOAD_FAILED -> "地图或模拟加载失败；本房间不可继续使用，请管理员执行 room restart 重建"
        OperationFailureCode.START_EXECUTION_UNCERTAIN -> "开局调用异常，可能已经发送开始包；禁止重试，请管理员执行 room restart 重建"
        OperationFailureCode.START_FAILED_REBUILD_REQUIRED -> "上次开局已失败，房间处于保护状态；请管理员执行 room restart 重建"
        OperationFailureCode.ENGINE_START_REJECTED -> "官方引擎拒绝开局，未返回进一步原因"
        OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED -> "官方引擎操作结果未确认，请查看房间状态，勿自动重试"
    }
    val relevant = listOf("pending", "occupied", "limit", "capacity", "requiredSlots", "requiredPlayerSlot", "engineCapacity", "map", "mapId", "attemptId", "reason")
        .mapNotNull { key -> detail.context[key]?.let { key + "=" + cleanDiagnosticValue(it) } }
    return message + if (relevant.isEmpty()) "" else "（" + relevant.joinToString("，") + "）"
}

private fun startBlockerText(blocker: String?): String? = when (blocker) {
    "sync_reserved" -> "房间有尚未由游戏连接认领的 Mod 同步预约，请等待入房或预约释放"
    "sync_registering" -> "游戏连接已认领同步预约，正在等待入房注册完成"
    "connection_closing" -> "服务器正在等待旧连接关闭确认，确认后将释放席位"
    "sync_presence" -> "同步客户端尚未报告就绪，请等待同步状态更新"
    "sync_connection" -> "已接入的游戏连接仍在等待同步确认"
    "maintenance" -> "房间正在维护，请等待维护结束"
    else -> null
}

fun operationDiagnostic(result: OperationResult): String = when (result) {
    OperationResult.Accepted -> "ACCEPTED"
    is OperationResult.Rejected -> buildString {
        append(result.reason.name)
        result.detail?.let { detail ->
            append(" code=").append(detail.code.name).append(" layer=").append(cleanDiagnosticValue(detail.layer))
            detail.context.toSortedMap().entries.take(16).forEach { (key, value) ->
                append(' ').append(cleanDiagnosticValue(key)).append('=').append(cleanDiagnosticValue(value))
            }
        }
    }
}

private fun cleanDiagnosticValue(value: String): String = value.take(256).map { if (it.isISOControl()) ' ' else it }.joinToString("")
