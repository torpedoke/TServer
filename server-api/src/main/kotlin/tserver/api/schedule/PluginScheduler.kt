package tserver.api.schedule

import tserver.api.Registration
import tserver.api.io.CallbackTarget

data class ScheduledFire(val sequence: Long, val elapsedMillis: Long, val latenessMillis: Long)
fun interface ScheduledCallback { fun run(fire: ScheduledFire) }

enum class ScheduleFailure { UNSUPPORTED, WRONG_THREAD, OWNER_CLOSED, STALE_TARGET, INVALID_ARGUMENT, QUEUE_FULL }
enum class ScheduledTaskState { SCHEDULED, RUNNING, CANCELLED, FINISHED, FAILED, TARGET_EXPIRED, UNKNOWN }
data class ScheduledTaskSnapshot(val id: Long, val state: ScheduledTaskState)
interface ScheduledTicket : Registration { fun snapshot(): ScheduledTaskSnapshot }

sealed interface ScheduleSubmission {
    data class Accepted(val ticket: ScheduledTicket) : ScheduleSubmission
    data class Rejected(val reason: ScheduleFailure) : ScheduleSubmission
}

/** 仅由宿主循环触发短回调；目标由当前插件的 IO 租约发放。 */
interface PluginScheduler {
    fun after(target: CallbackTarget, delayMillis: Long, callback: ScheduledCallback): ScheduleSubmission
    fun every(target: CallbackTarget, intervalMillis: Long, callback: ScheduledCallback): ScheduleSubmission

    object Unsupported : PluginScheduler {
        override fun after(target: CallbackTarget, delayMillis: Long, callback: ScheduledCallback) =
            ScheduleSubmission.Rejected(ScheduleFailure.UNSUPPORTED)
        override fun every(target: CallbackTarget, intervalMillis: Long, callback: ScheduledCallback) =
            ScheduleSubmission.Rejected(ScheduleFailure.UNSUPPORTED)
    }
}
