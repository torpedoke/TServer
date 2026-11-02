package tserver.runtime

import tserver.game.EnginePhase
import tserver.game.HostLifecycle
import tserver.game.MatchGeneration
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.game.SessionId
import java.time.Duration
import java.time.Instant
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

data class SessionEndOperation(
    val id: Long,
    val request: SessionEndRequest,
    val state: SessionEndState,
    val failure: SessionEndFailure? = null,
    val rejection: RejectReason? = null,
    /** 请求是否可能已经执行；为真时禁止继续提交游戏状态操作。 */
    val uncertain: Boolean = false,
    /** Fixed at host acceptance; polling and wall-clock changes never rewrite it. */
    val submittedAt: Instant = Instant.EPOCH,
)

/**
 * runtime 的结束操作协调器，不推断胜负，不启动线程，也不调用 exitProcess。
 * 请求被接受不代表完成；由会话循环 poll，只有官方事实满足完成条件才确认。
 * 入口调用须由宿主认证；此内部接口不直接暴露给插件或聊天参数。
 */
class SessionLifecycle(
    private val host: HostLifecycle,
    timeout: Duration = Duration.ofSeconds(30),
    private val wallTime: () -> Instant = Instant::now,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val timeoutNanos = timeout.toNanos().also { require(it > 0) }
    private var nextId = 0L
    private var operation: SessionEndOperation? = null
    private var startedAt = 0L
    private var submitted = false

    @Synchronized
    fun status(): SessionEndOperation? = operation

    /** 当前操作的剩余等待秒数，向上取整；结束或没有延迟时为 null。 */
    @Synchronized
    fun remainingDelaySeconds(): Int? {
        val current = operation ?: return null
        if (current.state != SessionEndState.PENDING || current.request.returnDelaySeconds == 0) return null
        val duration = java.util.concurrent.TimeUnit.SECONDS.toNanos(current.request.returnDelaySeconds.toLong())
        val elapsed = (nanoTime() - startedAt).coerceAtLeast(0)
        val remaining = (duration - elapsed).coerceAtLeast(0)
        return ((remaining + 999_999_999L) / 1_000_000_000L).toInt()
    }

    @Synchronized
    fun blocksMutations(): Boolean = operation?.let {
        it.state == SessionEndState.PENDING || it.uncertain
    } ?: false

    @Synchronized
    fun request(request: SessionEndRequest): OperationResult {
        if (request.returnDelaySeconds !in 0..3600) {
            return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        }
        val report = host.report()
        if (report.sessionId != request.sessionId || report.generation != request.generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        val previous = operation
        if (previous?.state == SessionEndState.PENDING && previous.request == request) {
            return OperationResult.Accepted // 重复请求不重发官方调用，也不重置超时。
        }
        if (request.target == SessionEndTarget.RETURN_TO_LOBBY &&
            (blocksMutations() || report.phase != EnginePhase.IN_MATCH)
        ) {
            return OperationResult.Rejected(if (report.phase == EnginePhase.DESTROYED) {
                RejectReason.DESTROYED
            } else RejectReason.INVALID_STATE)
        }
        if (previous?.state == SessionEndState.COMPLETED &&
            previous.request.target == SessionEndTarget.CLOSE && report.phase == EnginePhase.DESTROYED
        ) return OperationResult.Accepted

        // CLOSE 可替代正在进行或状态不确定的返厅；失败后的 CLOSE 会重新尝试资源释放。
        operation = SessionEndOperation(++nextId, request, SessionEndState.PENDING, submittedAt = wallTime())
        startedAt = nanoTime()
        submitted = false
        // 关房延迟只由本会话循环等待；到点后只提交一次 host.destroy。
        if (request.target == SessionEndTarget.CLOSE && request.returnDelaySeconds > 0) {
            return OperationResult.Accepted
        }
        val result = submitCurrent(request)
        if (result == OperationResult.Accepted) poll()
        return result
    }

    private fun submitCurrent(request: SessionEndRequest): OperationResult {
        // 在调用引擎前占用提交权；异常后不能自动重发可能已经执行的关房操作。
        submitted = true
        val result = try {
            when (request.target) {
                SessionEndTarget.RETURN_TO_LOBBY -> host.returnToLobby(request.returnDelaySeconds)
                SessionEndTarget.CLOSE -> host.destroy()
            }
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            LOG.log(Level.WARNING, "会话结束调用失败：$request", error)
            operation = operation!!.copy(state = SessionEndState.FAILED,
                failure = SessionEndFailure.EXECUTION_FAILED, uncertain = true)
            return OperationResult.Rejected(if (request.target == SessionEndTarget.CLOSE) {
                RejectReason.RELEASE_FAILED
            } else RejectReason.INVALID_STATE)
        }
        if (result is OperationResult.Rejected) {
            operation = operation!!.copy(state = SessionEndState.FAILED,
                failure = SessionEndFailure.REJECTED, rejection = result.reason,
                uncertain = request.target == SessionEndTarget.CLOSE ||
                    result.reason !in setOf(RejectReason.UNSUPPORTED, RejectReason.INVALID_STATE,
                        RejectReason.DESTROYED, RejectReason.STALE_GENERATION, RejectReason.NOT_AUTHORIZED,
                        RejectReason.INVALID_ARGUMENT))
        }
        return result
    }

    /** 超时仅表示无法确认；不重发官方调用，也不把阶段伪装为 LOBBY。 */
    @Synchronized
    fun poll(): SessionEndOperation? {
        val current = operation ?: return null
        if (current.state != SessionEndState.PENDING) return current
        val delayNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(current.request.returnDelaySeconds.toLong())
        if (!submitted) {
            if (nanoTime() - startedAt < delayNanos) return current
            val report = host.report()
            if (report.sessionId != current.request.sessionId ||
                report.generation != current.request.generation) {
                return current.copy(
                    state = SessionEndState.FAILED,
                    failure = SessionEndFailure.CONTEXT_CHANGED,
                    uncertain = false,
                ).also { operation = it }
            }
            if (submitCurrent(current.request) is OperationResult.Rejected) return operation
        }
        try { host.pollLifecycle() } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            LOG.log(Level.WARNING, "会话结束确认失败", error)
            return current.copy(state = SessionEndState.FAILED, failure = SessionEndFailure.EXECUTION_FAILED,
                uncertain = true).also { operation = it }
        }
        val report = host.report()
        val sameSession = report.sessionId == current.request.sessionId
        val completed = sameSession && when (current.request.target) {
            SessionEndTarget.RETURN_TO_LOBBY -> report.phase == EnginePhase.LOBBY &&
                report.generation.value > current.request.generation.value
            SessionEndTarget.CLOSE -> report.phase == EnginePhase.DESTROYED
        }
        val confirmationLimit = timeoutNanos.coerceAtMost(Long.MAX_VALUE - delayNanos) + delayNanos
        operation = when {
            completed -> current.copy(state = SessionEndState.COMPLETED)
            !sameSession || report.generation != current.request.generation -> current.copy(
                state = SessionEndState.FAILED, failure = SessionEndFailure.CONTEXT_CHANGED,
                uncertain = submitted)
            nanoTime() - startedAt >= confirmationLimit -> current.copy(
                state = SessionEndState.FAILED, failure = SessionEndFailure.TIMED_OUT,
                uncertain = submitted)
            else -> current
        }
        return operation
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(SessionLifecycle::class.java.name)
    }
}
