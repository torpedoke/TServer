package tserver.runtime.plugin

/** 隔离插件的普通失败与断言；JVM 致命错误及线程终止仍向上传播。 */
@Suppress("DEPRECATION")
internal fun rethrowFatalPluginError(error: Throwable) {
    if (error is VirtualMachineError || error is ThreadDeath) throw error
}
