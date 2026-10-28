package example.plugin

import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetResult
import tserver.api.io.IoSubmission
import tserver.api.storage.MutationKey
import tserver.api.storage.QuerySpec
import tserver.api.storage.SqlCommand

class StorageLifecycleFixturePlugin : ApplicationPlugin {
    private var pluginId = ""
    private var retainedStorage: tserver.api.storage.PluginStorage? = null
    private var retainedTarget: CallbackTarget? = null

    override fun onEnable(context: ApplicationPluginContext) {
        pluginId = context.pluginId
        retainedStorage = context.storage
        retainedTarget = (context.io.targets.application() as CallbackTargetResult.Captured).target
        val submission = context.storage.write(
            MutationKey("enable-${context.pluginId}"),
            listOf(SqlCommand("UPDATE probe SET value = 1")),
            retainedTarget!!.sink { record("enable-result", it.state.name) },
        )
        record("enable-submission", submissionName(submission))
        check(context.pluginId != CORE || System.getProperty(FAIL) != "true") { "测试 core owner 启用失败" }
    }

    override fun onDisable() {
        recordDisableOrder()
        val storage = retainedStorage ?: return
        val target = retainedTarget ?: return
        val submission = storage.read(
            QuerySpec("SELECT value FROM probe"),
            target.sink { },
        )
        record("disable-submission", submissionName(submission))
    }

    private fun submissionName(submission: IoSubmission): String = when (submission) {
        is IoSubmission.Accepted -> "ACCEPTED"
        is IoSubmission.Rejected -> submission.reason.name
    }

    private fun record(kind: String, value: String) {
        if (pluginId.isNotEmpty()) System.setProperty("$PREFIX.$pluginId.$kind", value)
    }

    private fun recordDisableOrder() {
        if (pluginId.isEmpty()) return
        val prior = System.getProperty(DISABLE_ORDER).orEmpty()
        System.setProperty(DISABLE_ORDER, listOf(prior, pluginId).filter { it.isNotEmpty() }.joinToString(","))
    }

    companion object {
        const val PREFIX = "tserver.test.storage-lifecycle"
        const val FAIL = "$PREFIX.fail"
        const val DISABLE_ORDER = "$PREFIX.disable-order"
        const val CORE = "tserver-search-withdraw-core"
        const val WEB = "tserver-search-withdraw-web"
        fun property(id: String, kind: String) = "$PREFIX.$id.$kind"
    }
}
