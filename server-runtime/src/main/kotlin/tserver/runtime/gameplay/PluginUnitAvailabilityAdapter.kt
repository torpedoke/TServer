package tserver.runtime.gameplay

import tserver.api.gameplay.*
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetFailure
import tserver.api.io.CallbackTargetResult
import tserver.api.schedule.ScheduleFailure
import tserver.api.schedule.ScheduleSubmission
import tserver.api.schedule.ScheduledTaskState
import tserver.api.schedule.ScheduledTicket
import tserver.runtime.io.PluginIoRuntime

/** 在宿主循环上等待一次有界查询；观察到单位并不证明它由某个生成操作创建。 */
internal class PluginUnitAvailabilityAdapter(
    private val gameplay: PluginGameplay,
    private val counting: PluginUnitOperations,
    private val owner: PluginIoRuntime.Owner?,
) : PluginUnitOperations {
    override fun count(query: UnitCountQuery): UnitCountResult = counting.count(query)

    override fun whenAvailable(target: CallbackTarget, spec: UnitAvailabilitySpec,
                               listener: UnitAvailabilityListener): AvailabilitySubmission {
        if (!spec.query.valid() || spec.notBeforeTick < 0 || spec.timeoutMillis !in 1..10_000) {
            return AvailabilitySubmission.Rejected(AvailabilityFailure.INVALID_ARGUMENT)
        }
        val lease = owner ?: return AvailabilitySubmission.Rejected(AvailabilityFailure.UNSUPPORTED)
        when (val captured = lease.targets.currentMatch()) {
            is CallbackTargetResult.Rejected -> return AvailabilitySubmission.Rejected(when (captured.reason) {
                CallbackTargetFailure.WRONG_THREAD -> AvailabilityFailure.WRONG_THREAD
                CallbackTargetFailure.OWNER_CLOSED -> AvailabilityFailure.OWNER_CLOSED
                CallbackTargetFailure.UNAVAILABLE -> AvailabilityFailure.UNSUPPORTED
                else -> AvailabilityFailure.STALE_TARGET
            })
            is CallbackTargetResult.Captured -> if (captured.target !== target) {
                return AvailabilitySubmission.Rejected(AvailabilityFailure.STALE_TARGET)
            }
        }
        val query = spec.query.copy(memoryKeys = spec.query.memoryKeys?.toSet())
        val waiting = Waiting()
        val result = lease.scheduler.every(target, POLL_MILLIS) { fire ->
            if (fire.elapsedMillis >= spec.timeoutMillis) {
                waiting.finish(AvailabilityState.TIMED_OUT, UnitAvailabilityResult.TimedOut, listener)
            } else {
                val read = gameplay.readUnits(query)
                // 查询期间也可能发生重同步；重新捕获并检查原目标后才能投递回调。
                val currentTarget = lease.targets.currentMatch()
                if (currentTarget !is CallbackTargetResult.Captured || currentTarget.target !== target) {
                    waiting.expire()
                } else when (read) {
                    is UnitQueryResult.Available -> when {
                        read.snapshot.context != spec.context -> waiting.finish(AvailabilityState.REJECTED,
                            UnitAvailabilityResult.Rejected(UnitGameplayFailure.STALE_CONTEXT), listener)
                        read.snapshot.tick >= spec.notBeforeTick && read.snapshot.units.isNotEmpty() ->
                            waiting.finish(AvailabilityState.AVAILABLE, UnitAvailabilityResult.Available(read.snapshot), listener)
                    }
                    is UnitQueryResult.Rejected -> if (read.reason != UnitGameplayFailure.RATE_LIMITED &&
                        read.reason != UnitGameplayFailure.NOT_READY) {
                        waiting.finish(AvailabilityState.REJECTED, UnitAvailabilityResult.Rejected(read.reason), listener)
                    }
                }
            }
        }
        return when (result) {
            is ScheduleSubmission.Accepted -> {
                waiting.timer = result.ticket
                AvailabilitySubmission.Accepted(waiting)
            }
            is ScheduleSubmission.Rejected -> AvailabilitySubmission.Rejected(when (result.reason) {
                ScheduleFailure.UNSUPPORTED -> AvailabilityFailure.UNSUPPORTED
                ScheduleFailure.WRONG_THREAD -> AvailabilityFailure.WRONG_THREAD
                ScheduleFailure.OWNER_CLOSED -> AvailabilityFailure.OWNER_CLOSED
                ScheduleFailure.STALE_TARGET -> AvailabilityFailure.STALE_TARGET
                ScheduleFailure.INVALID_ARGUMENT -> AvailabilityFailure.INVALID_ARGUMENT
                ScheduleFailure.QUEUE_FULL -> AvailabilityFailure.QUEUE_FULL
            })
        }
    }

    private class Waiting : UnitAvailabilityTicket {
        lateinit var timer: ScheduledTicket
        @Volatile private var result = AvailabilityState.PENDING

        override fun state(): AvailabilityState {
            if (result != AvailabilityState.PENDING) return result
            return when (timer.snapshot().state) {
                ScheduledTaskState.TARGET_EXPIRED -> AvailabilityState.CONTEXT_EXPIRED
                ScheduledTaskState.CANCELLED -> AvailabilityState.CANCELLED
                ScheduledTaskState.FAILED -> AvailabilityState.REJECTED
                ScheduledTaskState.UNKNOWN -> AvailabilityState.UNKNOWN
                else -> AvailabilityState.PENDING
            }
        }

        override fun close() {
            if (result == AvailabilityState.PENDING) result = AvailabilityState.CANCELLED
            timer.close()
        }

        fun finish(state: AvailabilityState, value: UnitAvailabilityResult, listener: UnitAvailabilityListener) {
            if (result != AvailabilityState.PENDING) return
            result = state
            timer.close()
            listener.onResult(value)
        }

        fun expire() {
            if (result != AvailabilityState.PENDING) return
            result = AvailabilityState.CONTEXT_EXPIRED
            timer.close()
        }
    }

    private companion object { const val POLL_MILLIS = 100L }
}
