package example.plugin

import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.web.WebAccess
import tserver.api.web.WebResponse
import tserver.api.web.get

private fun recordCleanupStep(step: String) {
    val current = System.getProperty(ApplicationFixturePlugin.CLEANUP_ORDER)
    System.setProperty(
        ApplicationFixturePlugin.CLEANUP_ORDER,
        if (current.isNullOrEmpty()) step else "$current,$step",
    )
}

/**
 * 打包进独立测试 jar 的应用插件 fixture。
 *
 * 跨加载器只能用系统属性把观察结果交回测试；`FAIL` 让启用在中途失败，
 * `FAIL_RESOURCE` 让登记资源首次关闭失败，用于验证回滚与可重试清理。
 */
class ApplicationFixturePlugin : ApplicationPlugin {
    private var retainedContext: ApplicationPluginContext? = null

    override fun onEnable(context: ApplicationPluginContext) {
        retainedContext = context
        System.setProperty(ENABLED, context.pluginId)
        System.setProperty(DATA_DIR, context.dataDirectory.fileName.toString())
        System.setProperty(SNAPSHOT_STATE, context.server.snapshot().state.name)
        context.web.get("/status", WebAccess.Permission("server.read")) { WebResponse.text("ok") }
        context.resources.own(ProbeResource())
        check(System.getProperty(FAIL) != "true") { "测试应用插件启用失败" }
    }

    override fun onDisable() {
        recordCleanupStep("disable")
        val count = System.getProperty(DISABLED_COUNT)?.toIntOrNull() ?: 0
        System.setProperty(DISABLED_COUNT, (count + 1).toString())
        // 撤销后的上下文仍可被插件持有；此时再登记资源必须被拒绝，且不能关闭调用方资源。
        val retained = retainedContext ?: return
        val probe = RetainedResource()
        val outcome = try {
            retained.resources.own(probe)
            "accepted"
        } catch (error: IllegalStateException) {
            "rejected"
        }
        System.setProperty(OWN_AFTER_DISABLE, outcome)
        if (probe.closed) System.setProperty(OWN_AFTER_DISABLE_CLOSED, "true")
    }

    private class ProbeResource : AutoCloseable {
        private var attempts = 0

        override fun close() {
            recordCleanupStep("resource")
            attempts += 1
            System.setProperty(RESOURCE_ATTEMPTS, attempts.toString())
            val failUntil = System.getProperty(FAIL_RESOURCE_ATTEMPTS)?.toIntOrNull()
                ?: if (System.getProperty(FAIL_RESOURCE) == "true") 1 else 0
            if (attempts <= failUntil) {
                throw IllegalStateException("测试资源首次关闭失败")
            }
            System.setProperty(RESOURCE_CLOSED, "true")
        }
    }

    private class RetainedResource : AutoCloseable {
        var closed = false

        override fun close() {
            closed = true
        }
    }

    companion object {
        const val ENABLED = "tserver.test.app.enabled"
        const val DATA_DIR = "tserver.test.app.dataDir"
        const val SNAPSHOT_STATE = "tserver.test.app.snapshotState"
        const val DISABLED_COUNT = "tserver.test.app.disabledCount"
        const val RESOURCE_ATTEMPTS = "tserver.test.app.resourceAttempts"
        const val RESOURCE_CLOSED = "tserver.test.app.resourceClosed"
        const val FAIL = "tserver.test.app.failEnable"
        const val FAIL_RESOURCE = "tserver.test.app.failResourceClose"
        const val FAIL_RESOURCE_ATTEMPTS = "tserver.test.app.failResourceAttempts"
        const val CLEANUP_ORDER = "tserver.test.app.cleanupOrder"
        const val OWN_AFTER_DISABLE = "tserver.test.app.ownAfterDisable"
        const val OWN_AFTER_DISABLE_CLOSED = "tserver.test.app.ownAfterDisableClosed"
    }
}
