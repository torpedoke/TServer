package tserver.plugins.extraction.core

import tserver.api.Registration
import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetResult
import tserver.api.io.IoOptions
import tserver.api.schedule.ScheduleSubmission
import tserver.api.schedule.ScheduledTicket

class SearchWithdrawCorePlugin : ApplicationPlugin {
    private var registration: Registration? = null
    private var recoveryTask: ScheduledTicket? = null
    private var recoveryRunning = false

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
            val submission = context.scheduler.every(target, RECOVERY_INTERVAL_MILLIS) {
                recoverPending(api, target, context)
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
        recoveryRunning = false
        recoveryTask?.close()
        recoveryTask = null
        registration?.close()
        registration = null
    }

    private fun recoverPending(
        api: SearchWithdrawCoreApi,
        target: CallbackTarget,
        context: ApplicationPluginContext,
    ) {
        if (recoveryRunning) return
        recoveryRunning = true
        api.listRecoverableAttempts(
            target.sink { result ->
                when (result) {
                    is CoreResult.Success -> recoverSequential(api, target, context, result.value, 0, 0)
                    is CoreResult.Rejected -> {
                        recoveryRunning = false
                        context.logger.warning("搜打撤恢复扫描失败：${result.code} ${result.detail.orEmpty()}")
                    }
                }
            },
            IoOptions(timeoutMillis = RECOVERY_TIMEOUT_MILLIS, maxResultBytes = RECOVERY_RESULT_BYTES),
        )
    }

    private fun recoverSequential(
        api: SearchWithdrawCoreApi,
        target: CallbackTarget,
        context: ApplicationPluginContext,
        attempts: List<AttemptQuery>,
        index: Int,
        recovered: Int,
    ) {
        if (index >= attempts.size) {
            recoveryRunning = false
            if (recovered > 0) context.logger.info("搜打撤自动恢复完成：$recovered 个结算")
            return
        }
        api.recoverAttempt(
            attempts[index],
            target.sink { result ->
                val nextRecovered = if (result is CoreResult.Success) recovered + 1 else {
                    val rejection = result as CoreResult.Rejected
                    context.logger.warning(
                        "搜打撤恢复保留待处理：${attempts[index].matchKey}#${attempts[index].attemptNo} " +
                            "${rejection.code} ${rejection.detail.orEmpty()}",
                    )
                    recovered
                }
                recoverSequential(api, target, context, attempts, index + 1, nextRecovered)
            },
            IoOptions(timeoutMillis = RECOVERY_TIMEOUT_MILLIS, maxResultBytes = RECOVERY_RESULT_BYTES),
        )
    }

    private companion object {
        const val RECOVERY_INTERVAL_MILLIS = 30_000L
        const val RECOVERY_TIMEOUT_MILLIS = 15_000L
        const val RECOVERY_RESULT_BYTES = 32 * 1024
    }
}
