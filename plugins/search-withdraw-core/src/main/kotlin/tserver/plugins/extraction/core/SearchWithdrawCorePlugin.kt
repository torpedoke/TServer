package tserver.plugins.extraction.core

import tserver.api.Registration
import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetResult
import tserver.api.io.IoOptions
import tserver.api.io.IoSubmission
import tserver.api.io.TaskTicket
import tserver.api.schedule.ScheduleSubmission
import tserver.api.schedule.ScheduledTicket

internal data class RecoveryCycleStart(
    val generation: Long?,
    val previousCycleExpired: Boolean,
)

/** Scheduler callback delivery is not guaranteed; a timed cycle may be replaced by a newer generation. */
internal class RecoveryCycleTracker(private val timeoutMillis: Long) {
    private var generation = 0L
    private var running = false
    private var startedElapsedMillis = 0L

    init {
        require(timeoutMillis > 0)
    }

    @Synchronized
    fun begin(elapsedMillis: Long): RecoveryCycleStart {
        val expired = running && elapsedMillis - startedElapsedMillis >= timeoutMillis
        if (running && !expired) return RecoveryCycleStart(null, previousCycleExpired = false)
        generation += 1
        running = true
        startedElapsedMillis = elapsedMillis
        return RecoveryCycleStart(generation, previousCycleExpired = expired)
    }

    @Synchronized
    fun isCurrent(candidate: Long): Boolean = running && candidate == generation

    @Synchronized
    fun finish(candidate: Long): Boolean {
        if (!running || candidate != generation) return false
        running = false
        return true
    }

    @Synchronized
    fun cancel() {
        running = false
        generation += 1
    }
}

/** Cancels the currently active submission when a cycle times out or the plugin is disabled. */
internal class RecoverySubmissionTracker {
    private var currentGeneration: Long? = null
    private var sequence = 0L
    private var finished = true
    private var ticket: TaskTicket? = null

    @Synchronized
    fun advanceGeneration(generation: Long) {
        val current = currentGeneration
        if (current != null && generation <= current) return
        if (!finished) ticket?.cancel()
        ticket = null
        currentGeneration = generation
        finished = true
    }

    @Synchronized
    fun start(generation: Long): Long? {
        if (currentGeneration != generation) return null
        if (!finished) ticket?.cancel()
        ticket = null
        finished = false
        return ++sequence
    }

    @Synchronized
    fun bind(generation: Long, token: Long, submission: IoSubmission) {
        when (submission) {
            is IoSubmission.Accepted -> {
                if (currentGeneration == generation && token == sequence && !finished) {
                    ticket = submission.ticket
                } else {
                    submission.ticket.cancel()
                }
            }
            is IoSubmission.Rejected -> finish(generation, token)
        }
    }

    @Synchronized
    fun finish(generation: Long, token: Long) {
        if (currentGeneration == generation && token == sequence) {
            ticket = null
            finished = true
        }
    }

    @Synchronized
    fun cancel() {
        ticket?.cancel()
        ticket = null
        currentGeneration = null
        finished = true
        sequence += 1
    }
}

/** Bounds a keyset sweep even while new full pages keep arriving. */
internal class RecoverySweepTracker(private val maxPages: Int) {
    private var completedPages = 0

    init {
        require(maxPages > 0)
    }

    @Synchronized
    fun completePage(shortPage: Boolean): Boolean {
        completedPages += 1
        val wrap = shortPage || completedPages >= maxPages
        if (wrap) completedPages = 0
        return wrap
    }

    @Synchronized
    fun reset() {
        completedPages = 0
    }
}

class SearchWithdrawCorePlugin : ApplicationPlugin {
    private var registration: Registration? = null
    private var recoveryTask: ScheduledTicket? = null
    private val recoveryCycles = RecoveryCycleTracker(RECOVERY_CYCLE_TIMEOUT_MILLIS)
    private val recoverySubmissions = RecoverySubmissionTracker()
    private val recoveryAttemptSweep = RecoverySweepTracker(RECOVERY_MAX_PAGES_BEFORE_WRAP)
    private val recoveryPreparedSettlementSweep = RecoverySweepTracker(RECOVERY_MAX_PAGES_BEFORE_WRAP)
    private var recoveryAttemptCursor: RecoveryAttemptCursor? = null
    private var recoveryPreparedSettlementCursor: SettlementRecoveryCursor? = null

    override fun onEnable(context: ApplicationPluginContext) {
        val target = when (val result = context.io.targets.application()) {
            is CallbackTargetResult.Captured -> result.target
            is CallbackTargetResult.Rejected -> error("application callback target unavailable: ${result.reason}")
        }
        val api = DefaultSearchWithdrawCoreApi(context.storage, target, context.io)
        registration = context.services.publish(
            SEARCH_WITHDRAW_CORE_SERVICE,
            SearchWithdrawCoreServiceHandler(api, target),
        )
        recoveryTask = when (
            val submission = context.scheduler.every(target, RECOVERY_INTERVAL_MILLIS) { fire ->
                recoverPending(api, target, context, fire.elapsedMillis)
            }
        ) {
            is ScheduleSubmission.Accepted -> submission.ticket
            is ScheduleSubmission.Rejected -> {
                context.logger.warning("搜打撤自动恢复调度不可用：${submission.reason}")
                null
            }
        }
    }

    override fun onDisable() {
        recoveryCycles.cancel()
        recoverySubmissions.cancel()
        recoveryAttemptSweep.reset()
        recoveryPreparedSettlementSweep.reset()
        recoveryTask?.close()
        recoveryTask = null
        registration?.close()
        registration = null
    }

    private fun recoverPending(
        api: SearchWithdrawCoreApi,
        target: CallbackTarget,
        context: ApplicationPluginContext,
        elapsedMillis: Long,
    ) {
        val cycle = recoveryCycles.begin(elapsedMillis)
        val generation = cycle.generation ?: return
        recoverySubmissions.advanceGeneration(generation)
        if (cycle.previousCycleExpired) {
            context.logger.warning("搜打撤恢复周期超时；新周期将接管仍处于 PREPARED/UNKNOWN 的任务")
        }
        val token = recoverySubmissions.start(generation) ?: return
        var callbackHandled = false
        val submission = api.listRecoverableAttempts(
            recoveryAttemptCursor,
            RECOVERY_BATCH_LIMIT,
            target.sink { result ->
                callbackHandled = true
                recoverySubmissions.finish(generation, token)
                if (!recoveryCycles.isCurrent(generation)) return@sink
                when (result) {
                    is CoreResult.Success -> {
                        recoverSequential(
                            api,
                            target,
                            context,
                            result.value,
                            0,
                            0,
                            0,
                            false,
                            generation,
                        )
                    }
                    is CoreResult.Rejected -> {
                        if (recoveryCycles.finish(generation)) {
                            context.logger.warning("搜打撤恢复扫描失败：${result.code} ${result.detail.orEmpty()}")
                        }
                    }
                }
            },
            IoOptions(timeoutMillis = RECOVERY_TIMEOUT_MILLIS, maxResultBytes = RECOVERY_RESULT_BYTES),
        )
        recoverySubmissions.bind(generation, token, submission)
        if (submission is IoSubmission.Rejected && !callbackHandled && recoveryCycles.finish(generation)) {
            context.logger.warning("搜打撤恢复扫描提交被拒绝：${submission.reason}")
        }
    }

    private fun recoverSequential(
        api: SearchWithdrawCoreApi,
        target: CallbackTarget,
        context: ApplicationPluginContext,
        attempts: List<RecoverableAttempt>,
        index: Int,
        recovered: Int,
        reviewed: Int,
        attemptBlocked: Boolean,
        generation: Long,
    ) {
        if (!recoveryCycles.isCurrent(generation)) return
        if (index >= attempts.size) {
            recoveryAttemptCursor = if (
                recoveryAttemptSweep.completePage(attempts.size < RECOVERY_BATCH_LIMIT)
            ) {
                null
            } else {
                attempts.lastOrNull()?.cursor()
            }
            recoverPreparedSettlements(api, target, context, recovered, reviewed, attemptBlocked, generation)
            return
        }
        val entry = attempts[index]
        val token = recoverySubmissions.start(generation) ?: return
        var callbackHandled = false
        val submission = api.recoverAttempt(
            entry.query,
            target.sink { result ->
                callbackHandled = true
                recoverySubmissions.finish(generation, token)
                if (!recoveryCycles.isCurrent(generation)) return@sink
                when (result) {
                    is CoreResult.Success -> {
                        recoverSequential(
                            api,
                            target,
                            context,
                            attempts,
                            index + 1,
                            recovered + 1,
                            reviewed,
                            attemptBlocked,
                            generation,
                        )
                    }
                    is CoreResult.Rejected -> {
                        context.logger.warning(
                            "搜打撤恢复保留待处理：${entry.query.matchKey}#${entry.query.attemptNo} " +
                                "${result.code} ${result.detail.orEmpty()}",
                        )
                        if (shouldMarkAttemptReview(result.code)) {
                            markAttemptReview(
                                api,
                                target,
                                context,
                                attempts,
                                index,
                                recovered,
                                reviewed,
                                attemptBlocked,
                                generation,
                                result,
                            )
                        } else {
                            recoverSequential(
                                api,
                                target,
                                context,
                                attempts,
                                index + 1,
                                recovered,
                                reviewed,
                                true,
                                generation,
                            )
                        }
                    }
                }
            },
            IoOptions(timeoutMillis = RECOVERY_TIMEOUT_MILLIS, maxResultBytes = RECOVERY_RESULT_BYTES),
        )
        recoverySubmissions.bind(generation, token, submission)
        if (submission is IoSubmission.Rejected && !callbackHandled && recoveryCycles.isCurrent(generation)) {
            context.logger.warning(
                "搜打撤恢复提交被拒绝：${entry.query.matchKey}#${entry.query.attemptNo} ${submission.reason}",
            )
            recoverSequential(api, target, context, attempts, index + 1, recovered, reviewed, true, generation)
        }
    }

    private fun markAttemptReview(
        api: SearchWithdrawCoreApi,
        target: CallbackTarget,
        context: ApplicationPluginContext,
        attempts: List<RecoverableAttempt>,
        index: Int,
        recovered: Int,
        reviewed: Int,
        attemptBlocked: Boolean,
        generation: Long,
        rejection: CoreResult.Rejected,
    ) {
        val entry = attempts[index]
        val token = recoverySubmissions.start(generation) ?: return
        var callbackHandled = false
        val submission = api.markAttemptReview(
            entry.query,
            rejection.code,
            rejection.detail.orEmpty(),
            target.sink { result ->
                callbackHandled = true
                recoverySubmissions.finish(generation, token)
                if (!recoveryCycles.isCurrent(generation)) return@sink
                if (result is CoreResult.Success) {
                    context.logger.warning(
                        "搜打撤结算 attempt 已转 REVIEW：" +
                            "${entry.query.matchKey}#${entry.query.attemptNo}",
                    )
                } else if (result is CoreResult.Rejected) {
                    context.logger.warning(
                        "搜打撤尝试转 REVIEW 失败：${entry.query.matchKey}#${entry.query.attemptNo} " +
                            "${result.code} ${result.detail.orEmpty()}",
                    )
                }
                if (result is CoreResult.Success) {
                    recoverSequential(
                        api,
                        target,
                        context,
                        attempts,
                        index + 1,
                        recovered,
                        reviewed + 1,
                        attemptBlocked,
                        generation,
                    )
                } else {
                    recoverSequential(
                        api,
                        target,
                        context,
                        attempts,
                        index + 1,
                        recovered,
                        reviewed,
                        true,
                        generation,
                    )
                }
            },
            IoOptions(timeoutMillis = RECOVERY_TIMEOUT_MILLIS, maxResultBytes = RECOVERY_RESULT_BYTES),
        )
        recoverySubmissions.bind(generation, token, submission)
        if (submission is IoSubmission.Rejected && !callbackHandled && recoveryCycles.isCurrent(generation)) {
            context.logger.warning(
                "搜打撤尝试转 REVIEW 提交被拒绝：${entry.query.matchKey}#${entry.query.attemptNo} " +
                    submission.reason,
            )
            recoverSequential(api, target, context, attempts, index + 1, recovered, reviewed, true, generation)
        }
    }

    private fun recoverPreparedSettlements(
        api: SearchWithdrawCoreApi,
        target: CallbackTarget,
        context: ApplicationPluginContext,
        recovered: Int,
        reviewed: Int,
        attemptBlocked: Boolean,
        generation: Long,
    ) {
        if (!recoveryCycles.isCurrent(generation)) return
        val token = recoverySubmissions.start(generation) ?: return
        var callbackHandled = false
        val submission = api.listPreparedSettlementsWithoutAttempts(
            recoveryPreparedSettlementCursor,
            RECOVERY_BATCH_LIMIT,
            target.sink { result ->
                callbackHandled = true
                recoverySubmissions.finish(generation, token)
                if (!recoveryCycles.isCurrent(generation)) return@sink
                when (result) {
                    is CoreResult.Success -> {
                        reviewPreparedSettlements(
                            api,
                            target,
                            context,
                            result.value,
                            0,
                            recovered,
                            reviewed,
                            attemptBlocked,
                            false,
                            generation,
                        )
                    }
                    is CoreResult.Rejected -> {
                        if (recoveryCycles.finish(generation)) {
                            context.logger.warning(
                                "搜打撤无 attempt 结算扫描失败：${result.code} ${result.detail.orEmpty()}",
                            )
                        }
                    }
                }
            },
            IoOptions(timeoutMillis = RECOVERY_TIMEOUT_MILLIS, maxResultBytes = RECOVERY_RESULT_BYTES),
        )
        recoverySubmissions.bind(generation, token, submission)
        if (submission is IoSubmission.Rejected && !callbackHandled && recoveryCycles.finish(generation)) {
            context.logger.warning("搜打撤无 attempt 结算扫描提交被拒绝：${submission.reason}")
        }
    }

    private fun reviewPreparedSettlements(
        api: SearchWithdrawCoreApi,
        target: CallbackTarget,
        context: ApplicationPluginContext,
        settlements: List<RecoverableSettlement>,
        index: Int,
        recovered: Int,
        reviewed: Int,
        attemptBlocked: Boolean,
        settlementBlocked: Boolean,
        generation: Long,
    ) {
        if (!recoveryCycles.isCurrent(generation)) return
        if (index >= settlements.size) {
            recoveryPreparedSettlementCursor = if (
                recoveryPreparedSettlementSweep.completePage(settlements.size < RECOVERY_BATCH_LIMIT)
            ) {
                null
            } else {
                settlements.lastOrNull()?.cursor()
            }
            if (recoveryCycles.finish(generation)) {
                if (attemptBlocked || settlementBlocked) {
                    context.logger.warning(
                        "搜打撤恢复保留重试屏障：$recovered 个结算，$reviewed 个待人工复核；" +
                            "下一周期从失败项继续",
                    )
                } else if (recovered > 0 || reviewed > 0) {
                    context.logger.info("搜打撤自动恢复完成：$recovered 个结算，$reviewed 个待人工复核")
                }
            }
            return
        }
        val entry = settlements[index]
        val token = recoverySubmissions.start(generation) ?: return
        var callbackHandled = false
        val submission = api.markSettlementReview(
            SettlementReviewRequest(
                entry.matchKey,
                CoreErrorCode.REVIEW_REQUIRED,
                "PREPARED settlement has no persisted attempt",
            ),
            target.sink { result ->
                callbackHandled = true
                recoverySubmissions.finish(generation, token)
                if (!recoveryCycles.isCurrent(generation)) return@sink
                if (result is CoreResult.Success) {
                    context.logger.warning("搜打撤无 attempt 结算已转 REVIEW：${entry.matchKey}")
                    reviewPreparedSettlements(
                        api,
                        target,
                        context,
                        settlements,
                        index + 1,
                        recovered,
                        reviewed + 1,
                        attemptBlocked,
                        settlementBlocked,
                        generation,
                    )
                } else if (result is CoreResult.Rejected) {
                    context.logger.warning(
                        "搜打撤无 attempt 结算转 REVIEW 失败：${entry.matchKey} " +
                            "${result.code} ${result.detail.orEmpty()}",
                    )
                    reviewPreparedSettlements(
                        api,
                        target,
                        context,
                        settlements,
                        index + 1,
                        recovered,
                        reviewed,
                        attemptBlocked,
                        true,
                        generation,
                    )
                }
            },
            IoOptions(timeoutMillis = RECOVERY_TIMEOUT_MILLIS, maxResultBytes = RECOVERY_RESULT_BYTES),
        )
        recoverySubmissions.bind(generation, token, submission)
        if (submission is IoSubmission.Rejected && !callbackHandled && recoveryCycles.isCurrent(generation)) {
            context.logger.warning(
                "搜打撤无 attempt 结算转 REVIEW 提交被拒绝：${entry.matchKey} ${submission.reason}",
            )
            reviewPreparedSettlements(
                api,
                target,
                context,
                settlements,
                index + 1,
                recovered,
                reviewed,
                attemptBlocked,
                true,
                generation,
            )
        }
    }

    private companion object {
        const val RECOVERY_INTERVAL_MILLIS = 30_000L
        const val RECOVERY_CYCLE_TIMEOUT_MILLIS = 7 * 60_000L
        const val RECOVERY_TIMEOUT_MILLIS = 15_000L
        const val RECOVERY_RESULT_BYTES = 32 * 1024
        const val RECOVERY_BATCH_LIMIT = 4
        const val RECOVERY_MAX_PAGES_BEFORE_WRAP = 16
    }
}

private fun RecoverableAttempt.cursor() = RecoveryAttemptCursor(
    updatedAt = updatedAt,
    matchKey = query.matchKey,
    attemptNo = query.attemptNo,
)

private fun RecoverableSettlement.cursor() = SettlementRecoveryCursor(
    preparedAt = preparedAt,
    matchKey = matchKey,
)

internal fun shouldMarkAttemptReview(code: CoreErrorCode): Boolean =
    code !in setOf(CoreErrorCode.STORAGE_FAILED, CoreErrorCode.OUTCOME_UNKNOWN)
