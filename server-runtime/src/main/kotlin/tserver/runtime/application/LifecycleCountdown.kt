package tserver.runtime.application

import tserver.runtime.SessionEndOperation
import tserver.runtime.SessionEndState
import tserver.runtime.SessionEndTarget

/** 不拥有计时器；只根据生命周期的真实剩余时间产生一次性提醒。 */
internal class LifecycleCountdown {
    private var operationId: Long? = null
    private var previousSeconds: Int? = null

    fun observe(operation: SessionEndOperation?, remaining: Int?, transition: PendingRoomTransition?): String? {
        if (operation == null || operation.state != SessionEndState.PENDING || remaining == null || remaining <= 0) {
            operationId = null
            previousSeconds = null
            return null
        }
        val first = operationId != operation.id
        val previous = previousSeconds
        operationId = operation.id
        previousSeconds = remaining
        // 返厅的首次通知由既有消息插件或官方引擎发送；其后的读秒由宿主统一负责。
        if (first && operation.request.target == SessionEndTarget.RETURN_TO_LOBBY) return null
        val milestones = intArrayOf(1800, 600, 300, 120, 60, 30, 10, 5, 3, 2, 1)
        if (!first && (previous == null || previous <= remaining || milestones.none { it < previous && it >= remaining })) return null
        val action = when {
            operation.request.target == SessionEndTarget.RETURN_TO_LOBBY -> "返回战役室"
            transition == PendingRoomTransition.RESTART -> "关闭并重新开放房间，请稍后重新连接"
            else -> "关闭房间"
        }
        return "$remaining 秒后将$action。"
    }
}
