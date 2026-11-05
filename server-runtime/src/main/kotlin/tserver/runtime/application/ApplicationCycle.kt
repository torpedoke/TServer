package tserver.runtime.application

import tserver.runtime.CallbackTiming
import java.util.logging.Logger

/**
 * 一轮应用编排的阶段顺序。入口注入控制台/传输/房间操作，runtime 决定刷新上下文的边界。
 * 所有回调保持在创建线程串行执行；适配器负责各阶段的错误恢复，本类不吞异常。
 */
class ApplicationCycle(
    private val updateScope: () -> Unit,
    private val drainOperations: () -> Unit,
    private val acceptInput: () -> Unit,
    private val drainControls: () -> Unit,
    private val stepRoom: () -> Unit,
    private val publish: () -> Unit,
    private val timing: CallbackTiming = CallbackTiming(Logger.getLogger(ApplicationCycle::class.java.name)),
    private val advanceRuntimeLifecycle: () -> Unit = {},
    private val drainIoCallbacks: () -> Unit = {},
) {
    private val ownerThread = Thread.currentThread()
    private var stepping = false
    private val stageTimings = mutableMapOf<String, CallbackTiming>()

    private fun stage(name: String, action: () -> Unit) {
        stageTimings.getOrPut(name) { CallbackTiming(Logger.getLogger(ApplicationCycle::class.java.name + ".phase")) }
            .measure("application phase: $name", action)
    }

    fun step() {
        check(Thread.currentThread() === ownerThread) { "应用循环只能在创建它的编排线程执行" }
        check(!stepping) { "应用循环不能递归执行" }
        stepping = true
        try {
            timing.measure("application cycle") {
                stage("updateScope") { updateScope() }
                stage("drainOperations") { drainOperations() }
                stage("updateScope") { updateScope() }
                stage("acceptInput") { acceptInput() }
                stage("drainControls") { drainControls() }
                stage("updateScope") { updateScope() }
                stage("advanceRuntimeLifecycle") { advanceRuntimeLifecycle() }
                stage("updateScope") { updateScope() }
                stage("drainIoCallbacks") { drainIoCallbacks() }
                stage("updateScope") { updateScope() }
                stage("stepRoom") { stepRoom() }
                stage("publish") { publish() }
            }
        } finally {
            stepping = false
        }
    }
}
