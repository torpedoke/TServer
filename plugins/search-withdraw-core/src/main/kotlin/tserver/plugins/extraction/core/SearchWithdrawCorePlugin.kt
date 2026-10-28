package tserver.plugins.extraction.core

import tserver.api.Registration
import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.io.CallbackTargetResult

class SearchWithdrawCorePlugin : ApplicationPlugin {
    private var registration: Registration? = null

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
    }

    override fun onDisable() {
        registration?.close()
        registration = null
    }
}
