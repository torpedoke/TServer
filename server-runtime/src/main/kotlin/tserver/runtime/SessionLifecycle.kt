package tserver.runtime

import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.HostLifecycle
import tserver.game.MatchGeneration
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.game.SessionId
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.logging.Level
import java.util.logging.Logger

enum class SessionEndTarget { RETURN_TO_LOBBY, CLOSE }

/** 调用方的结束动机；不是由适配器确认的胜负结论。 */
enum class SessionEndReason { ADMINISTRATIVE, OFFICIAL_RESULT, INFERRED_RESULT, EMPTY_ROOM, TIME_LIMIT, POLICY }

data class SessionEndRequest(
    val sessionId: SessionId,
    val generation: MatchGeneration,
    val target: SessionEndTarget,
    val reason: SessionEndReason,
    val returnDelaySeconds: Int = 0,
)

enum class SessionEndState { PENDING, COMPLETED, FAILED }
enum class SessionEndFailure { REJECTED, TIMED_OUT, CONTEXT_CHANGED, EXECUTION_FAILED }

/** ACCEPTED 只证明宿主受理；MAY_HAVE_EXECUTED 包括调用中、异常及无法证明无副作用的拒绝。 */
enum class SessionEndSubmissionState { NOT_SUBMITTED, REJECTED_WITHOUT_EFFECT, MAY_HAVE_EXECUTED, ACCEPTED }

enum class SessionEndEvidence {
    CREATED, SUBMITTING, HOST_ACCEPTED, HOST_REJECTED, SUBMISSION_FAILED,
    POLL_FAILED, TIMED_OUT, CONTEXT_CHANGED, SUPERSEDED, CONFIRMED,
}

data class SessionEndTransition(
    val state: SessionEndState,
    val failure: SessionEndFailure?,
    val rejection: RejectReason?,
    val uncertain: Boolean,
    val submissionState: SessionEndSubmissionState,
    val evidence: SessionEndEvidence,
    val observedAt: Instant,
)

data class SessionEndOperation(
    val id: Long,
    val request: SessionEndRequest,
    val state: SessionEndState,
    val failure: SessionEndFailure? = null,
    val rejection: RejectReason? = null,
    /** FAILED + uncertain 表示 UNKNOWN，不是确定失败。历史 UNKNOWN 不因恢复关闭成功而消失。 */
    val uncertain: Boolean = false,
    /** Fixed at host acceptance; polling and wall-clock changes never rewrite it. */
    val submittedAt: Instant = Instant.EPOCH,
    val linkedOperationId: Long? = null,
    // 保守默认值：其他内部调用者手工构造 FAILED 时不能凭默认值获得重试许可。
    val submissionState: SessionEndSubmissionState = SessionEndSubmissionState.MAY_HAVE_EXECUTED,
    val transitions: List<SessionEndTransition> = emptyList(),
) {
    /** 只证明本次未产生副作用；重评仍须检查新事实、作用域、权限及上层次数预算。 */
    val retrySafe: Boolean get() = state == SessionEndState.FAILED && !uncertain &&
        submissionState in NO_EFFECT_STATES
}

enum class SessionEndRequestRejection { VALIDATION, OBSERVATION_FAILED, ACTIVE_OPERATION, HISTORY_CAPACITY }

/** 最近一次 request/recoverClose 的独立回执；无新记录的拒绝不能借用旧 status() 的结果。 */
data class SessionEndRequestOutcome(
    val result: OperationResult,
    val operationId: Long?,
    val submissionState: SessionEndSubmissionState,
    val rejection: SessionEndRequestRejection? = null,
) {
    val retrySafe: Boolean get() = result is OperationResult.Rejected && submissionState in NO_EFFECT_STATES
}

private val NO_EFFECT_STATES = setOf(
    SessionEndSubmissionState.NOT_SUBMITTED, SessionEndSubmissionState.REJECTED_WITHOUT_EFFECT,
)

/**
 * 单宿主结束操作协调器；请求受理不代表完成，只有会话循环 poll 推进已有操作。
 * 入口须由宿主认证，不直接暴露给插件。自动策略须先检查 blocksMutations，不能隐式恢复 CLOSE。
 *
 * 默认最多 1024 条操作；本会话内不驱逐任何记录（包括终态及关联链），满额确定拒绝新提交。
 * status(id)==null 表示从未登记，不表示被淘汰。宿主应归档/处置满额会话，不得重建账本重放 UNKNOWN。
 * 每条转换证据由有限状态机产生；反复超时/查询失败不追加相同未知状态，故总内存有界。
 */
class SessionLifecycle(
    private val host: HostLifecycle,
    timeout: Duration = Duration.ofSeconds(30),
    private val wallTime: () -> Instant = Instant::now,
    val historyCapacity: Int = 1024,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val timeoutNanos = timeout.toNanos().also { require(it > 0) }
    private class Record(var value: SessionEndOperation, val startedAt: Long, val matchId: String?) {
        var canReconcile = true
    }
    private val records = linkedMapOf<Long, Record>()
    private var nextId = 0L
    private var latestId: Long? = null
    private var releasedThroughId = 0L
    private var lastOutcome: SessionEndRequestOutcome? = null

    init { require(historyCapacity > 0) }

    @Synchronized
    fun status(): SessionEndOperation? = latest()?.value

    @Synchronized
    fun status(id: Long): SessionEndOperation? = records[id]?.value

    /** 返回脱离内部容器的只读快照；之后的状态转换不会修改旧快照。 */
    @Synchronized
    fun history(): List<SessionEndOperation> = Collections.unmodifiableList(records.values.map { it.value })

    @Synchronized
    fun lastRequestOutcome(): SessionEndRequestOutcome? = lastOutcome

    @Synchronized
    fun remainingDelaySeconds(): Int? {
        val record = latest() ?: return null
        val current = record.value
        if (current.state != SessionEndState.PENDING || current.request.returnDelaySeconds == 0) return null
        val remaining = (delayNanos(current.request) - elapsed(record)).coerceAtLeast(0)
        return ((remaining + 999_999_999L) / 1_000_000_000L).toInt()
    }

    @Synchronized
    fun blocksMutations(): Boolean = records.values.any {
        // 已确认释放是安全屏障，不是将此前 UNKNOWN 改写为成功。
        it.value.id > releasedThroughId && unresolved(it.value)
    }

    @Synchronized
    fun request(request: SessionEndRequest): OperationResult {
        val previous = latest()?.value
        // 同一未决意图先查询原记录；迟到的换代不能将原 UNKNOWN 伪装成未提交的 STALE 拒绝。
        if (previous?.request == request) {
            if (previous.state == SessionEndState.PENDING) return outcome(OperationResult.Accepted, previous)
            if (previous.uncertain && request.target == SessionEndTarget.RETURN_TO_LOBBY) {
                return outcome(OperationResult.Rejected(RejectReason.INVALID_STATE), previous)
            }
        }
        val report = validate(request) ?: return requireNotNull(lastOutcome).result
        if (request.target == SessionEndTarget.RETURN_TO_LOBBY &&
            (blocksMutations() || report.phase != EnginePhase.IN_MATCH)
        ) {
            val reason = if (report.phase == EnginePhase.DESTROYED) RejectReason.DESTROYED else RejectReason.INVALID_STATE
            return reject(reason, SessionEndRequestRejection.ACTIVE_OPERATION)
        }
        if (request.target == SessionEndTarget.CLOSE) {
            if (previous?.state == SessionEndState.COMPLETED && previous.request.target == SessionEndTarget.CLOSE &&
                report.phase == EnginePhase.DESTROYED
            ) return outcome(OperationResult.Accepted, previous)
            // 兼容可信宿主显式关闭入口；自动意图必须在调用之前自行挡住未决操作。
            if (previous != null && recoverable(previous)) return recoverClose(previous.id, request)
        }
        return create(request, null, report)
    }

    /** 显式清理恢复；重试同一关联不会再发一次，继续恢复失败的 CLOSE 须关联该失败 CLOSE 的 ID。 */
    @Synchronized
    fun recoverClose(linkedOperationId: Long, request: SessionEndRequest): OperationResult {
        if (request.target != SessionEndTarget.CLOSE) return reject(RejectReason.INVALID_ARGUMENT)
        val original = records[linkedOperationId]?.value ?: return reject(RejectReason.INVALID_ARGUMENT)
        if (original.request.sessionId != request.sessionId) return reject(RejectReason.STALE_GENERATION)
        val child = records.values.firstOrNull { it.value.linkedOperationId == linkedOperationId }?.value
        if (child != null) {
            if (child.request != request) return reject(RejectReason.INVALID_STATE, SessionEndRequestRejection.ACTIVE_OPERATION)
            return outcome(if (child.state == SessionEndState.FAILED) {
                OperationResult.Rejected(child.rejection ?: RejectReason.RELEASE_FAILED)
            } else OperationResult.Accepted, child)
        }
        // 重复请求查询原 child，不受迟到换代影响；只有新恢复需要当前后端上下文校验。
        val report = validate(request) ?: return requireNotNull(lastOutcome).result
        // 不允许从旧祖先另开分支；除失败的 CLOSE 外，确定旧终态不能作为恢复授权。
        if (latestId != linkedOperationId || !recoverable(original)) {
            return reject(RejectReason.INVALID_STATE, SessionEndRequestRejection.ACTIVE_OPERATION)
        }
        return create(request, linkedOperationId, report)
    }

    private fun validate(request: SessionEndRequest): EngineReport? {
        if (request.returnDelaySeconds !in 0..3600) {
            reject(RejectReason.INVALID_ARGUMENT)
            return null
        }
        val report = try { host.report() } catch (error: Exception) {
            log("会话结束前置采样失败", error)
            reject(RejectReason.INVALID_STATE, SessionEndRequestRejection.OBSERVATION_FAILED)
            return null
        }
        if (report.sessionId != request.sessionId || report.generation != request.generation) {
            reject(RejectReason.STALE_GENERATION)
            return null
        }
        return report
    }

    private fun create(request: SessionEndRequest, linkedOperationId: Long?, report: EngineReport): OperationResult {
        // 必须先保留登记容量，再取代前驱及调用后端。容量拒绝不改变任何原操作。
        if (records.size >= historyCapacity || nextId == Long.MAX_VALUE) {
            return reject(RejectReason.INVALID_STATE, SessionEndRequestRejection.HISTORY_CAPACITY)
        }
        val acceptedAt = wallTime()
        val record = Record(SessionEndOperation(++nextId, request, SessionEndState.PENDING,
            submittedAt = acceptedAt, linkedOperationId = linkedOperationId,
            submissionState = SessionEndSubmissionState.NOT_SUBMITTED), nanoTime(), report.matchTimeOrigin?.matchId)
        if (linkedOperationId != null) {
            val original = records.getValue(linkedOperationId)
            original.canReconcile = false
            val before = original.value
            change(original, if (before.state == SessionEndState.PENDING) before.copy(
                state = SessionEndState.FAILED, failure = SessionEndFailure.CONTEXT_CHANGED,
                uncertain = before.submissionState !in NO_EFFECT_STATES,
            ) else before, SessionEndEvidence.SUPERSEDED)
        }
        records[record.value.id] = record
        latestId = record.value.id
        change(record, record.value, SessionEndEvidence.CREATED, acceptedAt)
        if (request.target == SessionEndTarget.CLOSE && request.returnDelaySeconds > 0) {
            return outcome(OperationResult.Accepted, record.value)
        }
        val result = submit(record)
        if (result == OperationResult.Accepted) poll()
        return outcome(result, record.value)
    }

    private fun submit(record: Record): OperationResult {
        val request = record.value.request
        // 调用前占用唯一提交权；异常不是取消证明。
        change(record, record.value.copy(submissionState = SessionEndSubmissionState.MAY_HAVE_EXECUTED),
            SessionEndEvidence.SUBMITTING)
        val result = try {
            when (request.target) {
                SessionEndTarget.RETURN_TO_LOBBY -> host.returnToLobby(request.returnDelaySeconds)
                SessionEndTarget.CLOSE -> host.destroy()
            }
        } catch (error: Exception) {
            log("会话结束调用失败：$request", error)
            fail(record, SessionEndFailure.EXECUTION_FAILED, SessionEndEvidence.SUBMISSION_FAILED)
            return OperationResult.Rejected(if (request.target == SessionEndTarget.CLOSE) {
                RejectReason.RELEASE_FAILED
            } else RejectReason.INVALID_STATE)
        }
        if (result is OperationResult.Rejected) {
            // 仅返厅的已知前置拒绝可证明无副作用；CLOSE 可能已释放部分资源，任何拒绝都保守 UNKNOWN。
            val noEffect = request.target == SessionEndTarget.RETURN_TO_LOBBY && result.reason in SAFE_RETURN_REJECTIONS
            change(record, record.value.copy(state = SessionEndState.FAILED,
                failure = SessionEndFailure.REJECTED, rejection = result.reason, uncertain = !noEffect,
                submissionState = if (noEffect) SessionEndSubmissionState.REJECTED_WITHOUT_EFFECT
                    else SessionEndSubmissionState.MAY_HAVE_EXECUTED), SessionEndEvidence.HOST_REJECTED)
        } else {
            change(record, record.value.copy(submissionState = SessionEndSubmissionState.ACCEPTED),
                SessionEndEvidence.HOST_ACCEPTED)
        }
        return result
    }

    /** UNKNOWN 只调和原操作，不重发；竞争操作或已观测到的上下文断裂永久撤销归因资格。 */
    @Synchronized
    fun poll(): SessionEndOperation? {
        val record = latest() ?: return null
        if (!unresolved(record.value) || !record.canReconcile) return record.value
        val request = record.value.request
        if (record.value.submissionState == SessionEndSubmissionState.NOT_SUBMITTED) {
            if (elapsed(record) < delayNanos(request)) return record.value
            val report = try { host.report() } catch (error: Exception) {
                log("延迟关闭前置采样失败", error)
                fail(record, SessionEndFailure.EXECUTION_FAILED, SessionEndEvidence.POLL_FAILED)
                return record.value
            }
            if (report.sessionId != request.sessionId || report.generation != request.generation || differentMatch(record, report)) {
                loseContext(record)
                return record.value
            }
            if (submit(record) is OperationResult.Rejected) return record.value
        }
        // destroy 拒绝/异常之后没有释放确认契约；DESTROYED 不足以调和该 UNKNOWN。
        if (request.target == SessionEndTarget.CLOSE &&
            record.value.submissionState != SessionEndSubmissionState.ACCEPTED) return record.value
        val report = try {
            // CLOSED 的唯一释放证据来自 destroy Accepted，不用返厅确认器制造清理成功。
            if (request.target == SessionEndTarget.RETURN_TO_LOBBY) host.pollLifecycle()
            host.report()
        } catch (error: Exception) {
            log("会话结束确认失败", error)
            if (record.value.state == SessionEndState.PENDING) {
                fail(record, SessionEndFailure.EXECUTION_FAILED, SessionEndEvidence.POLL_FAILED)
            }
            return record.value
        }
        val sameSession = report.sessionId == request.sessionId
        val expectedReturnGeneration = request.generation.value != Long.MAX_VALUE &&
            report.generation.value == request.generation.value + 1
        val completed = sameSession && !differentMatch(record, report) && when (request.target) {
            SessionEndTarget.RETURN_TO_LOBBY -> report.phase == EnginePhase.LOBBY && expectedReturnGeneration
            SessionEndTarget.CLOSE -> report.phase == EnginePhase.DESTROYED && report.generation == request.generation
        }
        if (completed) {
            change(record, record.value.copy(state = SessionEndState.COMPLETED, failure = null,
                rejection = null, uncertain = false), SessionEndEvidence.CONFIRMED)
            if (request.target == SessionEndTarget.CLOSE) releasedThroughId = record.value.id
        } else if (!sameSession || differentMatch(record, report) || report.generation != request.generation ||
            (request.target == SessionEndTarget.RETURN_TO_LOBBY &&
                report.phase !in setOf(EnginePhase.IN_MATCH, EnginePhase.LOBBY))) {
            loseContext(record)
        } else if (record.value.state == SessionEndState.PENDING && elapsed(record) >= confirmationLimit(request)) {
            fail(record, SessionEndFailure.TIMED_OUT, SessionEndEvidence.TIMED_OUT)
        }
        return record.value
    }

    private fun loseContext(record: Record) {
        record.canReconcile = false
        // 已有 UNKNOWN 的首个失败原因不被后续观测擦掉，额外证据记录归因资格丢失。
        if (record.value.uncertain) change(record, record.value, SessionEndEvidence.CONTEXT_CHANGED)
        else fail(record, SessionEndFailure.CONTEXT_CHANGED, SessionEndEvidence.CONTEXT_CHANGED)
    }

    private fun fail(record: Record, failure: SessionEndFailure, evidence: SessionEndEvidence) {
        change(record, record.value.copy(state = SessionEndState.FAILED, failure = failure,
            uncertain = record.value.submissionState !in NO_EFFECT_STATES), evidence)
    }

    private fun change(record: Record, value: SessionEndOperation, evidence: SessionEndEvidence,
        at: Instant = wallTime()) {
        val transition = SessionEndTransition(value.state, value.failure, value.rejection, value.uncertain,
            value.submissionState, evidence, at)
        record.value = value.copy(transitions = Collections.unmodifiableList(value.transitions + transition))
    }

    private fun outcome(result: OperationResult, operation: SessionEndOperation): OperationResult {
        lastOutcome = SessionEndRequestOutcome(result, operation.id, operation.submissionState)
        return result
    }

    private fun reject(reason: RejectReason,
        rejection: SessionEndRequestRejection = SessionEndRequestRejection.VALIDATION): OperationResult {
        val result = OperationResult.Rejected(reason)
        lastOutcome = SessionEndRequestOutcome(result, null, SessionEndSubmissionState.NOT_SUBMITTED, rejection)
        return result
    }

    private fun differentMatch(record: Record, report: EngineReport): Boolean = record.matchId != null &&
        report.matchTimeOrigin?.matchId?.let { it != record.matchId } == true

    private fun latest(): Record? = latestId?.let(records::get)
    private fun recoverable(value: SessionEndOperation) = unresolved(value) ||
        (value.state == SessionEndState.FAILED && value.request.target == SessionEndTarget.CLOSE)
    private fun unresolved(value: SessionEndOperation) = value.state == SessionEndState.PENDING || value.uncertain
    private fun elapsed(record: Record) = (nanoTime() - record.startedAt).coerceAtLeast(0)
    private fun delayNanos(request: SessionEndRequest) = Duration.ofSeconds(request.returnDelaySeconds.toLong()).toNanos()
    private fun confirmationLimit(request: SessionEndRequest): Long {
        val delay = delayNanos(request)
        return timeoutNanos.coerceAtMost(Long.MAX_VALUE - delay) + delay
    }

    private fun log(message: String, error: Exception) {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        LOG.log(Level.WARNING, message, error)
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(SessionLifecycle::class.java.name)
        // INVALID_STATE 也可能是后端线程交付结果未知，不能仅凭此枚举认定未执行。
        val SAFE_RETURN_REJECTIONS = setOf(RejectReason.UNSUPPORTED,
            RejectReason.DESTROYED, RejectReason.STALE_GENERATION, RejectReason.NOT_AUTHORIZED,
            RejectReason.INVALID_ARGUMENT)
    }
}
