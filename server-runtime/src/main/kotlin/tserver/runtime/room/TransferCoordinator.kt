package tserver.runtime.room

import tserver.room.*
import java.time.Duration

/** 默认策略：授权判断与阶段判断分别执行；局内转移须显式提供另一种宿主策略。 */
class LobbyTransferPolicy(private val authorized: (TransferRequest) -> Boolean) : TransferPolicy {
    override fun check(request: TransferRequest, source: ConnectionState): RoomFailure? = when {
        !authorized(request) -> RoomFailure.NOT_AUTHORIZED
        source.role == RoomRole.GAME && source.gamePhase != GamePhase.LOBBY -> RoomFailure.INVALID_STATE
        else -> null
    }
}

/**
 * 单写者、非阻塞转移编排。一次 redirect 最多调用一次；发出后源断开不会撤销 token。
 * 只有目标报告 ADMITTED 才完成受管转移。Unknown 保留来源锁，必须继续查询/人工处理。
 * 所有依赖均为宿主 SPI；需要远程传输时实现 RoomCall，不在这里等待 Future。
 */
class TransferCoordinator(
    private val selector: TargetSelector,
    private val admissions: AdmissionClient,
    private val sourceTransport: (RoomRef) -> ConnectionTransport?,
    private val policy: TransferPolicy,
    private val maxRecords: Int = 4096,
    private val lookupInterval: Duration = Duration.ofMillis(250),
    private val nanoTime: () -> Long = System::nanoTime,
    private val journal: TransferJournal = TransferJournal.Volatile,
    private val epochMillis: () -> Long = System::currentTimeMillis,
) : TransferService {
    private class Record(val request: TransferRequest, val started: Long, val created: Long) {
        var target: SelectedTarget? = null
        var snapshot = TransferSnapshot(request.id, request.source, TransferState.SELECTING)
        var selection: RoomCall<SelectedTarget>? = null
        var reserve: RoomCall<ReservationGrant>? = null
        var lookup: RoomCall<ReservationSnapshot>? = null
        var cancel: RoomCall<Unit>? = null
        var redirectAttempted = false
        var reserveAttempted = false
        var journalCall: RoomCall<Unit>? = null
        var afterJournal: (() -> Unit)? = null
        var durable: TransferCheckpoint? = null
        var saving: TransferCheckpoint? = null
        var persistenceFailed = false
        var lastLookup: Long? = null
        var releaseRequested = false
    }
    private val thread = RoomThread()
    private val records = linkedMapOf<TransferId, Record>()
    private val queue = linkedSetOf<TransferId>()
    init { require(maxRecords > 0 && !lookupInterval.isNegative && lookupInterval <= Duration.ofMinutes(5)) }

    init {
        val restored = journal.load()
        require(restored.size <= maxRecords && restored.map { it.request.id }.distinct().size == restored.size)
        restored.forEach { checkpoint ->
            val elapsed = (epochMillis() - checkpoint.createdAtMillis).coerceIn(0, checkpoint.request.budget.duration.toMillis())
            val record = Record(checkpoint.request, nanoTime() - Duration.ofMillis(elapsed).toNanos(), checkpoint.createdAtMillis)
            require(checkpoint.snapshot.id == checkpoint.request.id && checkpoint.snapshot.source == checkpoint.request.source)
            record.snapshot = checkpoint.snapshot; record.durable = checkpoint
            record.reserveAttempted = checkpoint.reserveAttempted; record.redirectAttempted = checkpoint.redirectAttempted
            record.target = checkpoint.snapshot.target?.let(SelectedTarget::Managed)
            records[checkpoint.request.id] = record
            if (checkpoint.snapshot.state in setOf(TransferState.SELECTING, TransferState.RESERVING, TransferState.REDIRECTING,
                    TransferState.AWAITING_ADMISSION, TransferState.UNKNOWN)) {
                if (record.reserveAttempted || record.redirectAttempted) unknown(record)
                else reject(record, RoomFailure.EXPIRED) // no effect was started; never select another target on recovery
                if (needsPolling(record)) queue += checkpoint.request.id
            }
        }
    }

    override fun submit(request: TransferRequest): RoomResult<TransferSnapshot> {
        thread.check()
        records[request.id]?.let {
            return if (it.request == request) RoomResult.Value(requireNotNull(find(request.id))) else RoomResult.Rejected(RoomFailure.KEY_CONFLICT)
        }
        if (records.size >= maxRecords) return RoomResult.Rejected(RoomFailure.LIMIT_REACHED)
        val source = source(request.source) ?: return RoomResult.Rejected(RoomFailure.STALE_CONNECTION)
        policy.check(request, source.second)?.let { return RoomResult.Rejected(it) }
        if (RoomCapability.REDIRECT !in source.first.capabilities) return RoomResult.Rejected(RoomFailure.UNSUPPORTED)
        if (records.values.any { it.request.source == request.source && locksSource(it) }) {
            return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        }
        val record = Record(request, nanoTime(), epochMillis())
        records[request.id] = record
        queue += request.id
        try { persist(record) {
            record.selection = safely { selector.select(request.route) }
            advanceSelection(record)
        } }
        catch (error: Exception) { interrupted(error); unknown(record) }
        return RoomResult.Value(record.snapshot)
    }

    override fun find(id: TransferId): TransferSnapshot? {
        thread.check()
        return records[id]?.let { if (it.persistenceFailed) it.snapshot else it.durable?.snapshot ?: it.snapshot.copy(state = TransferState.SELECTING) }
    }

    fun snapshots(): List<TransferSnapshot> { thread.check(); return records.keys.mapNotNull(::find) }
    fun request(id: TransferId): TransferRequest? { thread.check(); return records[id]?.request }

    /** 轮转推进，慢调用不会饿死排在后面的转移；每轮至多 limit 个状态机。 */
    fun step(limit: Int = 32) {
        thread.check()
        require(limit in 1..1024)
        repeat(minOf(limit, queue.size)) {
            val id = queue.firstOrNull() ?: return
            queue.remove(id)
            val record = records[id] ?: return@repeat
            try { advance(record) }
            catch (error: Exception) { interrupted(error); unknown(record) }
            finally { scheduleOrRelease(id, record) }
        }
    }

    /**
     * 可信运维入口：源连接已消失、异步调用均已收敛后，可以停止追踪未知结果。
     * ABANDONED 仍表示没有接纳结论，不伪装成成功；不撤销目标已认领的容量。
     */
    fun abandon(id: TransferId): RoomResult<Unit> {
        thread.check()
        val record = records[id] ?: return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        if (record.persistenceFailed) return RoomResult.Unknown
        if (record.journalCall != null) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (record.snapshot.state != TransferState.UNKNOWN || record.selection != null || record.reserve != null || record.lookup != null ||
            record.cancel != null || !sourceConfirmedGone(record.request.source)) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        record.snapshot = record.snapshot.copy(state = TransferState.ABANDONED)
        persist(record) {}
        queue.remove(id)
        scheduleOrRelease(id, record)
        return if (record.persistenceFailed) RoomResult.Unknown else RoomResult.Value(Unit)
    }

    /** 宿主只在幂等保留窗口结束后清理终态；不清除仍未知或仍有调用在途的记录。 */
    fun forget(id: TransferId): RoomResult<Unit> {
        thread.check()
        val record = records[id] ?: return RoomResult.Value(Unit)
        if (needsPolling(record) || locksSource(record)) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        records.remove(id)
        queue.remove(id)
        return RoomResult.Value(Unit)
    }

    /** The host has released its reference. Retain unresolved effects until reconciliation settles. */
    fun releaseWhenSettled(id: TransferId) {
        thread.check()
        val record = records[id] ?: return
        record.releaseRequested = true
        scheduleOrRelease(id, record)
    }

    private fun scheduleOrRelease(id: TransferId, record: Record) {
        if (needsPolling(record)) {
            queue += id
        } else if (record.releaseRequested && !record.persistenceFailed) {
            if (record.snapshot.state == TransferState.REDIRECT_SUBMITTED) {
                // A temporarily unavailable roster does not confirm the source has left.
                if (!sourceConfirmedGone(record.request.source)) {
                    queue += id
                    return
                }
            } else if (locksSource(record)) {
                return
            }
            records.remove(id)
            queue.remove(id)
        }
    }

    private fun advance(record: Record) {
        if (record.persistenceFailed) return
        record.journalCall?.let { call ->
            when (poll(call)) {
                null -> return
                is RoomResult.Value -> {
                    record.journalCall = null; record.durable = record.saving; record.saving = null
                    val action = record.afterJournal; record.afterJournal = null
                    action?.invoke()
                }
                else -> { persistenceFailure(record); return }
            }
            return
        }
        if (record.selection != null) { advanceSelection(record); return }
        record.cancel?.let { if (poll(it) != null) record.cancel = null }
        record.reserve?.let { call ->
            val result = poll(call)
            if (result == null) {
                if (expired(record)) unknown(record)
                return
            }
            record.reserve = null
            when (result) {
                is RoomResult.Value -> {
                    val grant = result.value
                    if (grant.transfer != record.request.id || grant.target != (record.target as SelectedTarget.Managed).room) {
                        unknown(record)
                    } else if (expired(record)) {
                        cancel(record)
                        reject(record, RoomFailure.EXPIRED)
                    } else redirect(record, grant.endpoint.copy(query = grant.token.value))
                }
                is RoomResult.Rejected -> reject(record, result.reason)
                RoomResult.Unknown -> unknown(record)
            }
            return
        }
        if (record.snapshot.state !in setOf(TransferState.AWAITING_ADMISSION, TransferState.UNKNOWN)) return
        val target = (record.target as? SelectedTarget.Managed)?.room ?: return
        if (expired(record)) unknown(record)
        // Settle the timeout checkpoint before a lookup can publish another transition.
        if (record.journalCall != null || record.persistenceFailed) return
        if (record.lookup == null) {
            val last = record.lastLookup
            if (last != null && nanoTime() - last < lookupInterval.toNanos()) return
            record.lastLookup = nanoTime()
            record.lookup = safely { admissions.lookup(target, record.request.id) }
        }
        val result = poll(requireNotNull(record.lookup)) ?: return
        record.lookup = null
        when (result) {
            is RoomResult.Value -> {
                val status = result.value
                if (status.transfer != record.request.id || status.target != target) { unknown(record); return }
                when (status.state) {
                    ReservationState.ADMITTED -> {
                        if (status.connection?.room != target) unknown(record)
                        else {
                            record.snapshot = record.snapshot.copy(state = TransferState.ADMITTED, failure = null)
                            persist(record) {}
                        }
                    }
                    ReservationState.EXPIRED -> reject(record, RoomFailure.EXPIRED)
                    ReservationState.CANCELLED, ReservationState.FAILED -> reject(record, RoomFailure.FAILED)
                    ReservationState.RESERVED -> if (!record.redirectAttempted) {
                        // reserve 结果未知但确认从未尝试发跳转：补偿释放，不重新发包。
                        cancel(record)
                        reject(record, RoomFailure.OUTCOME_UNKNOWN)
                    }
                    ReservationState.CLAIMED -> Unit
                }
            }
            is RoomResult.Rejected, RoomResult.Unknown -> unknown(record)
        }
    }

    private fun advanceSelection(record: Record) {
        if (expired(record)) {
            record.selection = null // 选房没有容量/发包副作用，可以安全停止等待。
            reject(record, RoomFailure.EXPIRED)
            return
        }
        val result = poll(requireNotNull(record.selection)) ?: return
        record.selection = null
        val selected = when (result) {
            is RoomResult.Value -> result.value
            is RoomResult.Rejected -> { reject(record, result.reason); return }
            RoomResult.Unknown -> { reject(record, RoomFailure.UNAVAILABLE); return }
        }
        if (selected is SelectedTarget.Managed && selected.room == record.request.source.room) {
            reject(record, RoomFailure.INVALID_ARGUMENT)
            return
        }
        val source = source(record.request.source)
        if (source == null) { reject(record, RoomFailure.STALE_CONNECTION); return }
        policy.check(record.request, source.second)?.let { reject(record, it); return }
        record.target = selected
        if (selected is SelectedTarget.Managed) {
            record.snapshot = record.snapshot.copy(state = TransferState.RESERVING, target = selected.room)
            val remaining = record.request.budget.duration.toNanos() - (nanoTime() - record.started)
            if (remaining <= 0) { reject(record, RoomFailure.EXPIRED); return }
            record.reserveAttempted = true
            persist(record) {
                val budget = record.request.budget.duration.toNanos() - (nanoTime() - record.started)
                if (budget <= 0) reject(record, RoomFailure.EXPIRED)
                else record.reserve = safely { admissions.reserve(ReservationRequest(
                    record.request.id, record.request.source, selected.room, record.request.route.compatibility,
                    RequestBudget(Duration.ofNanos(budget)),
                )) }
            }
        } else {
            selected as SelectedTarget.External
            try { redirect(record, selected.endpoint) }
            catch (error: Exception) { interrupted(error); unknown(record) }
        }
    }

    private fun redirect(record: Record, endpoint: RedirectEndpoint) {
        if (expired(record)) { cancel(record); reject(record, RoomFailure.EXPIRED); return }
        val source = source(record.request.source)
        if (source == null) { cancel(record); reject(record, RoomFailure.STALE_CONNECTION); return }
        policy.check(record.request, source.second)?.let { cancel(record); reject(record, it); return }
        record.snapshot = record.snapshot.copy(state = TransferState.REDIRECTING)
        record.redirectAttempted = true // 在调用前设置，异常也可能已经产生发送副作用。
        persist(record) { sendRedirect(record, endpoint) }
    }

    private fun sendRedirect(record: Record, endpoint: RedirectEndpoint) {
        if (expired(record)) { cancel(record); reject(record, RoomFailure.EXPIRED); return }
        val source = source(record.request.source)
        if (source == null) { cancel(record); reject(record, RoomFailure.STALE_CONNECTION); return }
        policy.check(record.request, source.second)?.let { cancel(record); reject(record, it); return }
        val result = try { source.first.redirect(record.request.source, endpoint) }
        catch (error: Exception) { interrupted(error); RedirectSubmission.Unknown }
        when (result) {
            RedirectSubmission.Submitted -> record.snapshot = record.snapshot.copy(
                state = if (record.target is SelectedTarget.Managed) TransferState.AWAITING_ADMISSION
                    else TransferState.REDIRECT_SUBMITTED,
            )
            is RedirectSubmission.Rejected -> { cancel(record); reject(record, result.reason) }
            RedirectSubmission.Unknown -> unknown(record)
        }
        if (result == RedirectSubmission.Submitted) persist(record) {}
    }

    private fun source(ref: ConnectionRef): Pair<ConnectionTransport, ConnectionState>? {
        val transport = sourceTransport(ref.room) ?: return null
        val state = transport.connection(ref) ?: return null
        return if (state.ref == ref) transport to state else null
    }

    private fun sourceConfirmedGone(ref: ConnectionRef): Boolean = try {
        val transport = sourceTransport(ref.room)
        transport == null || transport.snapshot()?.none { it.ref == ref } == true
    } catch (error: Exception) {
        interrupted(error)
        false
    }

    private fun cancel(record: Record) {
        val target = (record.target as? SelectedTarget.Managed)?.room ?: return
        record.cancel = safely { admissions.cancel(target, record.request.id) }
    }

    private fun expired(record: Record): Boolean = nanoTime() - record.started >= record.request.budget.duration.toNanos()
    private fun unknown(record: Record) {
        record.snapshot = record.snapshot.copy(state = TransferState.UNKNOWN, failure = RoomFailure.OUTCOME_UNKNOWN)
        persist(record) {}
    }
    private fun reject(record: Record, reason: RoomFailure) {
        record.snapshot = record.snapshot.copy(state = TransferState.REJECTED, failure = reason)
        persist(record) {}
    }
    private fun persist(record: Record, action: () -> Unit) {
        if (record.persistenceFailed) return
        check(record.journalCall == null) { "Overlapping transfer checkpoints" }
        val checkpoint = TransferCheckpoint(record.request, record.snapshot, record.reserveAttempted, record.redirectAttempted, record.created)
        if (checkpoint == record.durable) { action(); return }
        val call = try { journal.save(checkpoint) } catch (_: Exception) { persistenceFailure(record); return }
        when (poll(call)) {
            is RoomResult.Value -> { record.durable = checkpoint; action() }
            null -> { record.journalCall = call; record.afterJournal = action; record.saving = checkpoint }
            else -> persistenceFailure(record)
        }
    }
    private fun persistenceFailure(record: Record) {
        record.persistenceFailed = true; record.journalCall = null; record.afterJournal = null
        record.snapshot = record.snapshot.copy(state = TransferState.UNKNOWN, failure = RoomFailure.UNAVAILABLE)
    }
    private fun locksSource(record: Record): Boolean = when (record.snapshot.state) {
        TransferState.SELECTING, TransferState.RESERVING, TransferState.REDIRECTING, TransferState.AWAITING_ADMISSION, TransferState.UNKNOWN -> true
        TransferState.REDIRECT_SUBMITTED -> source(record.request.source) != null
        else -> false
    }
    private fun needsPolling(record: Record): Boolean = !record.persistenceFailed && (record.journalCall != null || record.selection != null || record.reserve != null || record.lookup != null || record.cancel != null ||
        record.snapshot.state in setOf(TransferState.AWAITING_ADMISSION, TransferState.UNKNOWN))
    private fun interrupted(error: Exception) { if (error is InterruptedException) Thread.currentThread().interrupt() }
    private fun <T> safely(call: () -> RoomCall<T>): RoomCall<T> = try { call() }
        catch (error: Exception) { interrupted(error); RoomCall.completed(RoomResult.Unknown) }
    private fun <T> poll(call: RoomCall<T>): RoomResult<T>? = try { call.poll() }
        catch (error: Exception) { interrupted(error); RoomResult.Unknown }
}
