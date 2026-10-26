package tserver.runtime.io

/**
 * I1 调度额度。所有上限都在提交被接受的同一临界区内原子预留，
 * 不在执行、回投阶段补扣或临时放宽。
 *
 * 默认值来自[后台IO与数据库实施规划](../../../../../../docs/后台IO与数据库实施规划-2026-10-26.md)：
 * 4 个固定 worker、每租约 32 个在途任务/回投槽、每轮最多 8 个回投且每租约 2 个。
 */
data class IoRuntimeConfig(
    val workerCount: Int = 4,
    val maxOwners: Int = 64,
    val maxTasks: Int = 256,
    val maxTasksPerOwner: Int = 32,
    val maxCallbacks: Int = 256,
    val maxCallbacksPerOwner: Int = 32,
    val maxReservedBytes: Long = 32L * 1024 * 1024,
    val maxReservedBytesPerOwner: Long = 4L * 1024 * 1024,
    val maxCallbacksPerTurn: Int = 8,
    val maxCallbacksPerOwnerPerTurn: Int = 2,
    val maxCallbackTurnNanos: Long = 2_000_000,
    val closeWaitMillis: Long = 10_000,
) {
    init {
        require(workerCount in 1..64) { "workerCount 必须在 1..64" }
        require(maxOwners > 0) { "maxOwners 必须为正数" }
        require(maxTasks > 0 && maxTasksPerOwner > 0) { "任务额度必须为正数" }
        require(maxCallbacks > 0 && maxCallbacksPerOwner > 0) { "回投额度必须为正数" }
        require(maxReservedBytes > 0 && maxReservedBytesPerOwner > 0) { "结果字节额度必须为正数" }
        require(maxCallbacksPerTurn > 0 && maxCallbacksPerOwnerPerTurn > 0) { "每轮回投额度必须为正数" }
        require(maxCallbackTurnNanos > 0) { "maxCallbackTurnNanos 必须为正数" }
        require(closeWaitMillis > 0) { "closeWaitMillis 必须为正数" }
    }
}

enum class IoCloseState {
    OPEN,
    DRAINING,

    /** 期限内未确认终止；保留诊断，不冒充已关闭。 */
    CLEANUP_FAILED,
    CLOSED,
}

/** 仅供宿主诊断；插件没有写入或伪造指标的入口。 */
data class IoRuntimeSnapshot(
    val accepting: Boolean,
    val ownerCount: Int,
    val queuedTasks: Int,
    val runningTasks: Int,
    val reservedCallbacks: Int,
    val reservedBytes: Long,
    val acceptedTasks: Long,
    val rejectedSubmissions: Long,
    val completedTasks: Long,
    val timedOutRunningTasks: Long,
    val cancelledBeforeStartTasks: Long,
    val droppedDeliveries: Long,
    val failedCallbacks: Long,
    val oldestQueuedNanos: Long,
    val longestQueueWaitNanos: Long,
    val longestExecutionNanos: Long,
)
