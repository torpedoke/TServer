package tserver.runtime.io

import tserver.api.io.IoFailure

/**
 * 单个租约的额度占用。字段只在 [ManagedIoRuntime] 的锁内修改；
 * 这里不持有锁，避免出现第二把锁与跨锁等待。
 */
internal class LeaseUsage {
    var queuedTasks: Int = 0
    var runningTasks: Int = 0
    var reservedCallbacks: Int = 0
    var reservedBytes: Long = 0

    /** 任务槽按“排队中 + 运行中”计算：超时后仍在运行的物理任务继续占预算。 */
    val taskSlots: Int get() = queuedTasks + runningTasks
}

/**
 * 全局与租约两级额度。预留是一次原子操作：任务槽、回投槽、结果字节
 * 要么全部成功，要么全部不生效。
 */
internal class IoQuota(private val config: IoRuntimeConfig) {
    var ownerCount: Int = 0
        private set
    var queuedTasks: Int = 0
        private set
    var runningTasks: Int = 0
        private set
    var reservedCallbacks: Int = 0
        private set
    var reservedBytes: Long = 0
        private set

    val taskSlots: Int get() = queuedTasks + runningTasks

    fun tryAddOwner(): IoFailure? {
        if (ownerCount >= config.maxOwners) return IoFailure.RATE_LIMITED
        ownerCount++
        return null
    }

    fun removeOwner() {
        check(ownerCount > 0) { "IO owner 计数下溢" }
        ownerCount--
    }

    /** 提交受理：任务槽 + 回投槽 + 结果字节一次性预留。 */
    fun tryReserveTask(usage: LeaseUsage, maxResultBytes: Int): IoFailure? {
        if (usage.taskSlots >= config.maxTasksPerOwner || taskSlots >= config.maxTasks) {
            return IoFailure.QUEUE_FULL
        }
        return tryReserveCallback(usage, maxResultBytes.toLong())
    }

    /** 普通 post：只预留回投槽与载荷字节。 */
    fun tryReserveCallback(usage: LeaseUsage, bytes: Long): IoFailure? {
        if (usage.reservedCallbacks >= config.maxCallbacksPerOwner || reservedCallbacks >= config.maxCallbacks) {
            return IoFailure.QUEUE_FULL
        }
        if (usage.reservedBytes + bytes > config.maxReservedBytesPerOwner ||
            reservedBytes + bytes > config.maxReservedBytes
        ) {
            return IoFailure.RESULT_BUDGET_EXCEEDED
        }
        usage.reservedCallbacks++
        usage.reservedBytes += bytes
        reservedCallbacks++
        reservedBytes += bytes
        return null
    }

    /** 入队后补充任务槽计数（[tryReserveTask] 已校验上限）。 */
    fun enqueueTask(usage: LeaseUsage) {
        usage.queuedTasks++
        queuedTasks++
    }

    fun taskStarted(usage: LeaseUsage) {
        check(usage.queuedTasks > 0 && queuedTasks > 0) { "IO 排队计数下溢" }
        usage.queuedTasks--
        queuedTasks--
        usage.runningTasks++
        runningTasks++
    }

    fun taskLeftQueue(usage: LeaseUsage) {
        check(usage.queuedTasks > 0 && queuedTasks > 0) { "IO 排队计数下溢" }
        usage.queuedTasks--
        queuedTasks--
    }

    fun taskFinished(usage: LeaseUsage) {
        check(usage.runningTasks > 0 && runningTasks > 0) { "IO 运行计数下溢" }
        usage.runningTasks--
        runningTasks--
    }

    /** 回投执行、丢弃或任务终止时结算一次；同一预留不允许重复结算。 */
    fun releaseReservation(usage: LeaseUsage, bytes: Long) {
        check(usage.reservedCallbacks > 0 && reservedCallbacks > 0) { "IO 回投槽计数下溢" }
        check(usage.reservedBytes >= bytes && reservedBytes >= bytes) { "IO 结果字节计数下溢" }
        usage.reservedCallbacks--
        usage.reservedBytes -= bytes
        reservedCallbacks--
        reservedBytes -= bytes
    }
}
