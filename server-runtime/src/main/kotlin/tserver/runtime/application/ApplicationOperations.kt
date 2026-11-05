package tserver.runtime.application

import tserver.api.application.ApplicationSnapshot
import tserver.api.application.RoomDiagnosticsReport
import tserver.api.application.OperationFailure
import tserver.api.application.OperationId
import tserver.api.application.OperationLookup
import tserver.api.application.OperationSnapshot
import tserver.api.application.OperationState
import tserver.api.application.OperationSubmission
import tserver.api.application.ServerAccessDeniedException
import tserver.api.application.ServerAction
import tserver.api.application.ServerRequestAccess
import tserver.api.application.ServerView
import tserver.api.web.WebAccess
import tserver.api.web.WebPrincipal
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * 应用级操作中心：唯一编排线程（创建线程）采样后端、执行有界队列并原子发布状态。
 *
 * 契约：
 * - 构造时采样一次后端快照；[publish] 是常规再采样入口，[snapshot] 只读缓存，
 *   任何线程（含 HTTP 工作线程）读取都不会触碰后端；
 * - [drain] 在每次真正执行前还会在 owner 线程、内部锁外重新采样后端并发布，
 *   用于校验该条操作自己的上下文；采样失败按 [OperationFailure.UNAVAILABLE] 拒绝执行；
 * - [drain] 与 [publish] 只允许创建线程调用，后端调用绝不在内部锁下进行，
 *   也绝不从后台线程发起；
 * - [owner] 每个插件 ID 同时只允许一个未关闭租约；租约关闭后不可复活，
 *   重新启用必须新建租约，旧租约的去重记录与操作结果不会泄漏给新租约；
 * - 请求入口同时校验真实主体权限、路由声明和宿主授予的插件能力，
 *   [WebAccess.Public] 或其他业务权限不产生任何核心能力；
 * - 请求范围的读取、查询和提交都在调用时实时复查租约/全局存活、请求生命周期、
 *   授权回调、主体身份与当前权限；已结束或已撤销的引用不能再读新状态，
 *   但已受理操作的执行不依赖请求是否结束；
 * - 幂等作用域为“租约 + 主体 + requestKey”，同键同参数返回原操作编号，
 *   同键不同参数返回 [OperationFailure.KEY_CONFLICT]；
 * - 未终态操作（排队中与执行中）总数受 [maxPending] 约束，全部记录受 [maxRecords] 约束；
 *   容量不足时只淘汰已过期或最老的终态记录，未终态记录绝不静默淘汰；
 * - 终态保留期以 [nanoTime] 计时、从完成时刻起算，对外时间仍来自 [clock]；
 * - 执行超时或异常一律记为 [OperationState.UNKNOWN] / [OperationFailure.OUTCOME_UNKNOWN]，
 *   已提交的引擎调用绝不重发；JVM 致命错误（`Error`）不被吞掉。
 *
 * 本类不创建任何线程，也不持有房间锁。
 */
class ApplicationOperations(
    private val backend: ApplicationBackend,
    private val maxPending: Int = 64,
    private val maxRecords: Int = 1024,
    private val retention: Duration = Duration.ofMinutes(10),
    private val executionTimeout: Duration = Duration.ofSeconds(30),
    private val clock: Clock = Clock.systemUTC(),
    private val nanoTime: () -> Long = System::nanoTime,
    private val pluginHealth: () -> List<tserver.api.application.PluginHealth> = { emptyList() },
) : AutoCloseable, ServerView {
    init {
        require(maxPending > 0) { "maxPending 必须大于 0" }
        require(maxRecords >= maxPending) { "maxRecords 不能小于 maxPending" }
        require(!retention.isZero && !retention.isNegative) { "retention 必须为正数" }
        require(!executionTimeout.isZero && !executionTimeout.isNegative) { "executionTimeout 必须为正数" }
    }

    /** 创建线程即编排线程；只有它可以访问后端。 */
    private val ownerThread: Thread = Thread.currentThread()
    private val callbackTiming = tserver.runtime.CallbackTiming(java.util.logging.Logger.getLogger(ApplicationOperations::class.java.name))
    private val stateLock = Any()
    private val retentionNanos: Long = durationToNanosSaturated(retention)
    private val baseTimeoutNanos: Long = durationToNanosSaturated(executionTimeout)

    /** 按创建顺序保存全部记录，容量与淘汰都以此为准。 */
    private val records = LinkedHashMap<Long, Record>()
    private val idempotency = HashMap<IdempotencyKey, Record>()
    private val pending = ArrayDeque<Record>()
    private val running = LinkedHashMap<Long, Record>()
    private val leasesById = HashMap<Long, Lease>()
    private val owners = HashMap<String, Lease>()
    private var nextSequence = 1L
    private var nextLeaseId = 1L
    private var nonTerminalCount = 0

    /** 全局关闭标志；HTTP 线程的实时检查会无锁读取，因此必须是 volatile。 */
    @Volatile
    private var closed = false
    private var draining = false

    /** 构造时采样，之后仅由 owner 的 publish/drain 原子替换整对发布值。 */
    @Volatile
    private var publication: Publication = Publication(backend.snapshot(), backend.roomDiagnostics())

    private data class Publication(val snapshot: ApplicationSnapshot, val diagnostics: RoomDiagnosticsReport)

    /** Both values are obtained before the single volatile publication. */
    private fun samplePublication(): Publication {
        val sampled = backend.snapshot().copy(plugins = java.util.Collections.unmodifiableList(pluginHealth().toList()))
        return Publication(sampled, backend.roomDiagnostics())
    }

    /** HTTP/管理面只读缓存；不采样引擎，也不等待会话线程。 */
    override fun snapshot(): ApplicationSnapshot = publication.snapshot

    override fun roomDiagnostics(): RoomDiagnosticsReport = publication.diagnostics

    /**
     * 编排线程从后端采样并原子发布。
     *
     * 发布本身不推进 revision，也不触发操作执行；revision 由宿主维护。
     */
    fun publish(): ApplicationSnapshot {
        requireOwnerThread("publish")
        val sampled = samplePublication()
        publication = sampled
        return sampled.snapshot
    }

    /**
     * 为一个插件启用租约创建操作入口。
     *
     * @param grants 宿主授予该插件的能力集合；读取需要 `server.read`，
     *   管理操作需要 `room.manage`，两者都不做通配扩展。
     * @param active 真实租约是否仍然有效；抛异常视为失效。读取与提交都会在调用时复查，
     *   失效后 [ApplicationOperationOwner.server] 与请求范围读取一并拒绝。
     */
    fun owner(
        pluginId: String,
        grants: Set<String>,
        active: () -> Boolean = { true },
    ): ApplicationOperationOwner {
        require(pluginId.isNotBlank()) { "插件 ID 不能为空" }
        val granted = grants.toSet()
        return synchronized(stateLock) {
            check(!closed) { "操作中心已关闭，拒绝新建租约" }
            val existing = owners[pluginId]
            check(existing == null || existing.isClosed) { "插件 $pluginId 已有活动操作租约" }
            val lease = Lease(pluginId, granted, active, nextLeaseId++)
            owners[pluginId] = lease
            leasesById[lease.leaseId] = lease
            lease
        }
    }

    /**
     * 先轮询所有执行中的操作，再从队列启动至多 [maxStarts] 个。
     *
     * @return 本次真正调用 [ApplicationBackend.execute] 的操作数；仅轮询、预检失败或取消的不计。
     */
    fun drain(maxStarts: Int = 8): Int {
        require(maxStarts > 0) { "maxStarts 必须大于 0" }
        requireOwnerThread("drain")
        synchronized(stateLock) {
            check(!draining) { "不能并发或递归执行操作队列" }
            if (closed) return 0
            draining = true
        }
        try {
            synchronized(stateLock) { pruneExpiredLocked(nanoTime()) }
            pollRunning()
            var attempted = 0
            var started = 0
            while (attempted < maxStarts) {
                val record = synchronized(stateLock) {
                    val next = pending.removeFirstOrNull()
                    if (next != null) {
                        next.state = OperationState.RUNNING
                        next.updatedAt = clock.instant()
                        next.startedNanos = nanoTime()
                        next.timeoutNanos = timeoutNanos(next.action)
                        running[next.id.sequence] = next
                    }
                    next
                } ?: break
                attempted += 1
                if (executeRecord(record)) started += 1
            }
            return started
        } finally {
            synchronized(stateLock) { draining = false }
        }
    }

    /**
     * 全局关闭：拒绝新提交和旧引用读取，并把全部未终态记录收敛为终态
     * （不回滚已生效的执行）。终态仍保留在宿主内部，直到正常淘汰。
     */
    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            for (lease in leasesById.values.toList()) lease.markClosed()
            owners.clear()
            leasesById.clear()
            for (record in records.values.toList()) {
                if (record.isTerminal) continue
                if (record.state == OperationState.PENDING) {
                    finishLocked(
                        record,
                        OperationState.CANCELLED,
                        OperationFailure.OWNER_CLOSED,
                        "操作中心已关闭，未执行的操作已取消",
                    )
                } else {
                    finishLocked(
                        record,
                        OperationState.UNKNOWN,
                        OperationFailure.OUTCOME_UNKNOWN,
                        "操作中心关闭时执行结果未确认",
                    )
                }
            }
            pending.clear()
            running.clear()
        }
    }

    // ---------------------------------------------------------------- 执行

    /** 只轮询，不重发已提交的引擎调用；超时记为结果未知。 */
    private fun pollRunning() {
        val snapshot = synchronized(stateLock) { running.values.toList() }
        for (record in snapshot) {
            val poller = synchronized(stateLock) { if (record.isTerminal) null else record.poll }
            val result = if (poller == null) {
                null
            } else {
                try {
                    callbackTiming.measure("application operation poll") { poller.poll() }
                } catch (error: Exception) {
                    BackendResult(
                        OperationState.UNKNOWN,
                        OperationFailure.OUTCOME_UNKNOWN,
                        "执行结果查询失败，结果未确认",
                    )
                }
            }
            val now = nanoTime()
            synchronized(stateLock) {
                if (record.isTerminal) return@synchronized
                when {
                    result != null ->
                        finishLocked(record, result.state, result.failure, result.detail)
                    // 用有符号差值比较，nanoTime 回绕后仍然正确（期限远小于 2^63 ns）。
                    now - record.startedNanos >= record.timeoutNanos ->
                        finishLocked(
                            record,
                            OperationState.UNKNOWN,
                            OperationFailure.OUTCOME_UNKNOWN,
                            "执行超时，结果未确认",
                        )
                }
            }
        }
    }

    /** @return 是否真正调用了后端执行。 */
    private fun executeRecord(record: Record): Boolean {
        val lease = synchronized(stateLock) { leasesById[record.leaseId] } ?: run {
            synchronized(stateLock) {
                finishLocked(
                    record,
                    OperationState.CANCELLED,
                    OperationFailure.OWNER_CLOSED,
                    "插件租约已关闭，操作不再执行",
                )
            }
            return false
        }
        val rejection = rejectionNow(record, lease)
        if (rejection != null) {
            synchronized(stateLock) { finishLocked(record, rejection.first, rejection.second, rejection.third) }
            return false
        }

        // 同一批 drain 里前一条操作可能已经推进 revision/代次，因此必须逐条重新采样；
        // 采样在 owner 线程、内部锁外进行，失败即不可执行。
        val sampled = try {
            samplePublication()
        } catch (error: Exception) {
            synchronized(stateLock) {
                finishLocked(
                    record,
                    OperationState.FAILED,
                    OperationFailure.UNAVAILABLE,
                    "宿主状态采样失败，操作未执行",
                )
            }
            return false
        }
        publication = sampled
        if (!contextMatches(record.action, sampled.snapshot)) {
            synchronized(stateLock) {
                finishLocked(
                    record,
                    OperationState.FAILED,
                    OperationFailure.STALE_CONTEXT,
                    "宿主上下文已变化，操作未执行",
                )
            }
            return false
        }

        // 采样可能耗时，期间租约关闭、插件失效或授权撤销都会让这条操作失去执行资格。
        // 必须在真正调用后端前再复查一次，尤其不能把已在 close 中收敛为终态的操作继续执行。
        val lateRejection = rejectionNow(record, lease)
        if (lateRejection != null) {
            synchronized(stateLock) {
                finishLocked(record, lateRejection.first, lateRejection.second, lateRejection.third)
            }
            return false
        }
        val cancelled = synchronized(stateLock) {
            when {
                record.isTerminal -> true
                closed || lease.isClosed || leasesById[record.leaseId] !== lease -> {
                    finishLocked(
                        record,
                        OperationState.CANCELLED,
                        OperationFailure.OWNER_CLOSED,
                        "插件租约已关闭，操作不再执行",
                    )
                    true
                }
                else -> false
            }
        }
        if (cancelled) return false

        val execution = try {
            callbackTiming.measure("application ${record.action.javaClass.simpleName}") { backend.execute(record.action) }
        } catch (error: Exception) {
            // 异常时无法排除执行已生效，只能记为结果未知；不得自动重放。
            synchronized(stateLock) {
                finishLocked(
                    record,
                    OperationState.UNKNOWN,
                    OperationFailure.OUTCOME_UNKNOWN,
                    "执行异常，结果未确认",
                )
            }
            return true
        }

        synchronized(stateLock) {
            if (record.isTerminal) return@synchronized
            when (execution) {
                is BackendExecution.Finished ->
                    finishLocked(record, execution.result.state, execution.result.failure, execution.result.detail)
                is BackendExecution.Pending -> record.poll = execution.operation
            }
        }
        return true
    }

    /** 租约与执行授权的最新状态；仅在真正执行前后调用，不访问正在执行的引擎。 */
    private fun rejectionNow(
        record: Record,
        lease: Lease,
    ): Triple<OperationState, OperationFailure, String>? =
        when {
            lease.isClosed ->
                Triple(OperationState.CANCELLED, OperationFailure.OWNER_CLOSED, "插件租约已关闭，操作不再执行")
            !lease.activeNow() ->
                Triple(OperationState.CANCELLED, OperationFailure.OWNER_CLOSED, "插件租约已失效，操作不再执行")
            !record.authorization.authorizationLive() ->
                Triple(OperationState.FAILED, OperationFailure.NOT_AUTHORIZED, "执行前授权已失效")
            !record.authorization.permitsManageNow() ->
                Triple(OperationState.FAILED, OperationFailure.NOT_AUTHORIZED, "执行前主体权限已失效")
            else -> null
        }

    private fun contextMatches(action: ServerAction, snapshot: ApplicationSnapshot): Boolean {
        if (action.expectedHost != snapshot.context) return false
        if (action is ServerAction.ReturnToLobby && snapshot.room?.context != action.expectedRoom) return false
        return true
    }

    private fun timeoutNanos(action: ServerAction): Long {
        val delay = if (action is ServerAction.ReturnToLobby) {
            action.delaySeconds.toLong() * 1_000_000_000L
        } else {
            0L
        }
        val total = baseTimeoutNanos + delay
        // 两项都非负，符号翻转即溢出：饱和到上限表示“实际上不会超时”。
        return if (total < 0) Long.MAX_VALUE else total
    }

    // ---------------------------------------------------------------- 提交与查询

    private fun submitOperation(
        lease: Lease,
        authorization: Authorization,
        requestKey: String,
        action: ServerAction,
    ): OperationSubmission {
        if (lease.isClosed || closed) {
            return OperationSubmission.Rejected(OperationFailure.OWNER_CLOSED)
        }
        if (!lease.activeNow()) return OperationSubmission.Rejected(OperationFailure.OWNER_CLOSED)
        // 受理前就复查授权与当前主体权限：不能先回 202、到执行时才拒绝。
        if (!authorization.manageableNow()) {
            return OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED)
        }
        if (!validRequestKey(requestKey)) {
            return OperationSubmission.Rejected(OperationFailure.INVALID_ARGUMENT)
        }
        val delaySeconds = (action as? ServerAction.ReturnToLobby)?.delaySeconds
        if (delaySeconds != null && delaySeconds !in 0..3600) {
            return OperationSubmission.Rejected(OperationFailure.INVALID_ARGUMENT)
        }

        return synchronized(stateLock) {
            // 入口检查与拿锁之间租约可能已被关闭：这里复查关闭标志与登记身份，
            // 否则撤销后仍会受理出归属已删除租约的 pending，占着容量却永远不会执行。
            // 回调不在锁内调用，这里只读取固定的租约状态与登记表。
            if (closed || lease.isClosed || leasesById[lease.leaseId] !== lease) {
                return@synchronized OperationSubmission.Rejected(OperationFailure.OWNER_CLOSED)
            }
            val now = nanoTime()
            pruneExpiredLocked(now)

            // 幂等优先于上下文校验：HTTP 重试不应因为宿主已变化而变成另一个错误。
            val key = IdempotencyKey(lease.leaseId, authorization.subject, requestKey)
            val existing = idempotency[key]
            if (existing != null) {
                return@synchronized if (existing.action == action) {
                    OperationSubmission.Accepted(existing.id)
                } else {
                    OperationSubmission.Rejected(OperationFailure.KEY_CONFLICT)
                }
            }

            val snapshot = publication.snapshot
            if (action.expectedHost != snapshot.context) {
                return@synchronized OperationSubmission.Rejected(OperationFailure.STALE_CONTEXT)
            }
            if (action is ServerAction.ReturnToLobby && snapshot.room?.context != action.expectedRoom) {
                return@synchronized OperationSubmission.Rejected(OperationFailure.STALE_CONTEXT)
            }
            if (nonTerminalCount >= maxPending) {
                return@synchronized OperationSubmission.Rejected(OperationFailure.QUEUE_FULL)
            }
            while (records.size >= maxRecords) {
                if (!evictOldestTerminalLocked()) {
                    return@synchronized OperationSubmission.Rejected(OperationFailure.QUEUE_FULL)
                }
            }

            val record = Record(
                id = OperationId(snapshot.context.applicationId, nextSequence++),
                key = requestKey,
                action = action,
                leaseId = lease.leaseId,
                subject = authorization.subject,
                authorization = authorization,
                createdAt = clock.instant(),
            )
            records[record.id.sequence] = record
            idempotency[key] = record
            pending.addLast(record)
            nonTerminalCount += 1
            OperationSubmission.Accepted(record.id)
        }
    }

    private fun lookupOperation(lease: Lease, authorization: Authorization, id: OperationId): OperationLookup {
        if (!canReadNow(lease, authorization)) return OperationLookup.Denied
        return synchronized(stateLock) {
            val record = records[id.sequence]
            if (record == null || record.id.applicationId != id.applicationId) {
                OperationLookup.Missing
            } else if (record.leaseId != lease.leaseId || record.subject != authorization.subject) {
                OperationLookup.Denied
            } else {
                OperationLookup.Found(record.toSnapshot())
            }
        }
    }

    /** 请求范围读取的实时门槛：全局存活、租约活跃、请求与授权仍有效、主体权限未撤销。 */
    private fun canReadNow(lease: Lease, authorization: Authorization): Boolean =
        !closed && lease.isActive && authorization.readableNow()

    private fun validRequestKey(key: String): Boolean =
        key.length in 1..128 && key.none { Character.isISOControl(it) }

    // ---------------------------------------------------------------- 记录维护

    private fun finishLocked(record: Record, state: OperationState, failure: OperationFailure?, detail: String?) {
        if (record.isTerminal) return
        require(isTerminalState(state)) { "只能以终态结束操作" }
        record.state = state
        record.failure = failure
        record.detail = detail
        record.updatedAt = clock.instant()
        record.completedNanos = nanoTime()
        record.poll = null
        pending.remove(record)
        running.remove(record.id.sequence)
        nonTerminalCount -= 1
    }

    /** 只淘汰已过保留期的终态记录，未终态记录始终保留。 */
    private fun pruneExpiredLocked(now: Long) {
        val iterator = records.values.iterator()
        while (iterator.hasNext()) {
            val record = iterator.next()
            if (!record.isTerminal) continue
            // 同样用有符号差值，nanoTime 回绕不会误判过期。
            if (now - record.completedNanos < retentionNanos) continue
            iterator.remove()
            removeIdempotencyLocked(record)
        }
    }

    /** @return 是否淘汰了一条终态记录；没有可淘汰记录时返回 false。 */
    private fun evictOldestTerminalLocked(): Boolean {
        var oldest: Record? = null
        for (record in records.values) {
            if (!record.isTerminal) continue
            if (oldest == null || record.completedNanos < oldest.completedNanos) oldest = record
        }
        val target = oldest ?: return false
        records.remove(target.id.sequence)
        removeIdempotencyLocked(target)
        return true
    }

    private fun removeIdempotencyLocked(record: Record) {
        val key = IdempotencyKey(record.leaseId, record.subject, record.key)
        if (idempotency[key] === record) idempotency.remove(key)
    }

    private fun requireOwnerThread(operation: String) {
        check(Thread.currentThread() === ownerThread) {
            "$operation 只能在创建 ApplicationOperations 的线程执行"
        }
    }

    // ---------------------------------------------------------------- 租约与请求能力

    private inner class Lease(
        override val pluginId: String,
        private val grants: Set<String>,
        private val activeCheck: () -> Boolean,
        val leaseId: Long,
    ) : ApplicationOperationOwner {
        @Volatile
        var isClosed: Boolean = false
            private set

        override val isActive: Boolean
            get() = !isClosed && activeNow()

        override val server: ServerView = object : ServerView {
            override fun snapshot(): ApplicationSnapshot {
                // 插件常驻视图也跟随真实租约：失效后不能再读新状态。
                if (!isActive || SERVER_READ_PERMISSION !in grants) throw ServerAccessDeniedException()
                return publication.snapshot
            }

            override fun roomDiagnostics(): RoomDiagnosticsReport {
                if (!isActive || SERVER_READ_PERMISSION !in grants) throw ServerAccessDeniedException()
                return publication.diagnostics
            }
        }

        /** 租约自身抛异常时按失效处理，避免把插件故障扩散到编排线程。 */
        fun activeNow(): Boolean =
            try {
                activeCheck()
            } catch (error: Exception) {
                false
            }

        fun markClosed() {
            isClosed = true
        }

        override fun request(
            principal: WebPrincipal?,
            access: WebAccess,
            requestActive: () -> Boolean,
            authorizationActive: () -> Boolean,
        ): ServerRequestAccess =
            RequestAccess(this, Authorization(principal, grants, access, requestActive, authorizationActive))

        /** 关闭租约：取消未执行操作，执行中的记为结果未知；已生效的执行不回滚。 */
        override fun close() {
            synchronized(stateLock) {
                if (isClosed) return
                isClosed = true
                if (owners[pluginId] === this) owners.remove(pluginId)
                leasesById.remove(leaseId)
                for (record in records.values.toList()) {
                    if (record.leaseId != leaseId || record.isTerminal) continue
                    if (record.state == OperationState.PENDING) {
                        finishLocked(
                            record,
                            OperationState.CANCELLED,
                            OperationFailure.OWNER_CLOSED,
                            "插件租约已关闭，未执行的操作已取消",
                        )
                    } else {
                        finishLocked(
                            record,
                            OperationState.UNKNOWN,
                            OperationFailure.OUTCOME_UNKNOWN,
                            "插件租约关闭时执行结果未确认",
                        )
                    }
                }
            }
        }
    }

    private inner class RequestAccess(
        private val lease: Lease,
        private val authorization: Authorization,
    ) : ServerRequestAccess {
        override fun snapshot(): ApplicationSnapshot {
            if (!canReadNow(lease, authorization)) throw ServerAccessDeniedException()
            return publication.snapshot
        }

        override fun roomDiagnostics(): RoomDiagnosticsReport {
            if (!canReadNow(lease, authorization)) throw ServerAccessDeniedException()
            return publication.diagnostics
        }

        override fun submit(requestKey: String, action: ServerAction): OperationSubmission =
            submitOperation(lease, authorization, requestKey, action)

        override fun operation(id: OperationId): OperationLookup =
            lookupOperation(lease, authorization, id)
    }

    /**
     * 请求范围内的能力快照：真实主体 + 路由声明 + 宿主授予。
     *
     * - 读取的主体必须持有 `server.read`（或 `*`），宿主也必须授予 `server.read`；
     *   `room.manage` 路由只是允许读取，不能替主体补 `server.read`；
     * - 管理操作需要主体持有 `room.manage`（或 `*`）且宿主授予 `room.manage`；
     * - [WebAccess.Public] 与其他业务权限不产生核心能力，不能借用管理员身份；
     * - 所有能力都在调用时复查：请求生命周期、授权回调、主体身份与当前权限。
     */
    private class Authorization(
        private val principal: WebPrincipal?,
        private val grants: Set<String>,
        route: WebAccess,
        private val requestActive: () -> Boolean,
        private val authorizationActive: () -> Boolean,
    ) {
        val subject: String = principal?.subject ?: ""
        private val routePermission: String? = (route as? WebAccess.Permission)?.name

        /** 创建时快照：只用于拒绝明显越权的入口，真正放行还要看 [readableNow]/[manageableNow]。 */
        val canRead: Boolean
        val canManage: Boolean

        init {
            val permission = routePermission
            canRead = permission != null &&
                permission in CORE_PERMISSIONS &&
                hasPermission(SERVER_READ_PERMISSION) &&
                SERVER_READ_PERMISSION in grants
            canManage = permission == ROOM_MANAGE_PERMISSION &&
                hasPermission(ROOM_MANAGE_PERMISSION) &&
                ROOM_MANAGE_PERMISSION in grants
        }

        /** 读取放行：创建时的路由许可 + 请求/授权仍有效 + 主体当前仍有 server.read。 */
        fun readableNow(): Boolean =
            canRead && live() && hasPermission(SERVER_READ_PERMISSION) && SERVER_READ_PERMISSION in grants

        /** 提交放行：创建时的管理许可 + 请求/授权仍有效 + 主体当前仍有 room.manage。 */
        fun manageableNow(): Boolean =
            canManage && live() && hasPermission(ROOM_MANAGE_PERMISSION) && ROOM_MANAGE_PERMISSION in grants

        /** 执行前复查：只看授权回调与主体身份，不看 HTTP 请求是否已经结束。 */
        fun authorizationLive(): Boolean = subjectUnchanged() && call(authorizationActive)

        /** 执行前复查：主体权限可能已撤销，租约授予按当前集合再核对一次。 */
        fun permitsManageNow(): Boolean =
            canManage &&
                subjectUnchanged() &&
                hasPermission(ROOM_MANAGE_PERMISSION) &&
                ROOM_MANAGE_PERMISSION in grants

        private fun live(): Boolean = subjectUnchanged() && call(requestActive) && call(authorizationActive)

        /** 主体身份在引用存续期间变化也按撤销处理。 */
        private fun subjectUnchanged(): Boolean = principal?.subject == subject

        private fun hasPermission(name: String): Boolean {
            val permissions = principal?.permissions ?: return false
            return name in permissions || WILDCARD_PERMISSION in permissions
        }

        private fun call(check: () -> Boolean): Boolean =
            try {
                check()
            } catch (error: Exception) {
                false
            }
    }

    private data class IdempotencyKey(val leaseId: Long, val subject: String, val key: String)

    private class Record(
        val id: OperationId,
        val key: String,
        val action: ServerAction,
        val leaseId: Long,
        val subject: String,
        val authorization: Authorization,
        val createdAt: Instant,
    ) {
        var state: OperationState = OperationState.PENDING
        var updatedAt: Instant = createdAt
        var failure: OperationFailure? = null
        var detail: String? = null
        var poll: PendingApplicationOperation? = null
        var startedNanos: Long = 0
        var timeoutNanos: Long = 0
        var completedNanos: Long = 0

        val isTerminal: Boolean
            get() = state != OperationState.PENDING && state != OperationState.RUNNING

        fun toSnapshot(): OperationSnapshot =
            OperationSnapshot(id, action, state, createdAt, updatedAt, failure, detail)
    }

}

private const val SERVER_READ_PERMISSION = "server.read"
private const val ROOM_MANAGE_PERMISSION = "room.manage"
private const val WILDCARD_PERMISSION = "*"

private val CORE_PERMISSIONS = setOf(SERVER_READ_PERMISSION, ROOM_MANAGE_PERMISSION)

private fun isTerminalState(state: OperationState): Boolean =
    state == OperationState.COMPLETED || state == OperationState.FAILED ||
        state == OperationState.CANCELLED || state == OperationState.UNKNOWN

/** 时长转纳秒；超出 Long 表示范围时饱和到上限，表示“实际上不会到期”。 */
private fun durationToNanosSaturated(duration: Duration): Long =
    try {
        duration.toNanos()
    } catch (error: ArithmeticException) {
        Long.MAX_VALUE
    }
