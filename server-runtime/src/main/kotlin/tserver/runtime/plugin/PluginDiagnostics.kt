package tserver.runtime.plugin

import tserver.api.application.PluginHealth
import tserver.api.application.PluginState
import tserver.runtime.command.CommandConflictException
import java.nio.file.Path
import java.util.Collections

/** 一次目录扫描共享一份状态；读侧不运行插件代码，也不采样引擎。 */
class PluginDiagnostics {
    private val statuses = linkedMapOf<String, PluginHealth>()

    @Synchronized
    fun record(file: Path, id: String?, lifecycle: String?, state: PluginState, code: String, detail: String) {
        val name = file.fileName.toString()
        statuses[name] = PluginHealth(id, name, lifecycle, state, code, detail.take(512))
    }

    fun record(descriptor: PluginDescriptor, state: PluginState, code: String, detail: String) =
        record(descriptor.file, descriptor.id, descriptor.lifecycle.name, state, code, detail)

    fun enabled(descriptor: PluginDescriptor) = record(descriptor, PluginState.ENABLED, "READY", "插件已启用")

    @Synchronized
    fun closing(descriptor: PluginDescriptor, complete: Boolean = false) {
        if (statuses[descriptor.file.fileName.toString()]?.state == PluginState.FAILED) return
        record(descriptor, if (complete) PluginState.CLOSED else PluginState.DRAINING,
            if (complete) "CLOSED" else "DRAINING", if (complete) "插件已关闭" else "插件已撤销，正在清理")
    }

    fun failed(descriptor: PluginDescriptor, error: Throwable) {
        val cause = pluginFailureCause(error)
        when (cause) {
            is CommandConflictException -> record(descriptor, PluginState.FAILED, "COMMAND_CONFLICT", cause.message.orEmpty())
            is tserver.api.UnsupportedCapabilityException -> record(descriptor, PluginState.FAILED,
                "CAPABILITY_UNSUPPORTED", "宿主未提供插件能力：${cause.capabilityId}")
            is LinkageError -> record(descriptor, PluginState.FAILED, "API_MISMATCH",
                "插件链接不兼容，请使用当前 SDK 重新编译；完整原因见服务端日志")
            else -> record(descriptor, PluginState.FAILED, "ENABLE_FAILED", "插件启用失败；完整原因见服务端日志")
        }
    }

    @Synchronized
    fun snapshot(): List<PluginHealth> = Collections.unmodifiableList(statuses.values.toList())

    fun requireEnabled(ids: Set<String>, enabled: Set<String>) {
        val missing = ids - enabled
        check(missing.isEmpty()) { "必要插件未启用：" + missing.sorted().joinToString(",") }
    }
}
