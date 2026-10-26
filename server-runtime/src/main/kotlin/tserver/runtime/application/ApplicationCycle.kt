package tserver.runtime.application

import tserver.runtime.CallbackTiming
import java.util.logging.Logger

/**
 * 一轮应用编排的阶段顺序。入口注入控制台/传输/房间操作，runtime 决定刷新上下文的边界。
 * 所有回调保持在创建线程串行执行；适配器负责各阶段的错误恢复，本类不吞异常。
 *
 * [advanceRuntimeLifecycle] 与 [drainIoCallbacks] 是后台 IO 的注入点：
 * 前者推进超时与关闭状态，后者只执行已就绪回投的固定批量。默认实现为空，
 * 未装配 IO 的宿主行为与之前完全一致。
 */
class ApplicationCycle(
    private val updateScope: () -> Unit,
    private val drainOperations: () -> Unit,
    private val acceptInput: () -> Unit,
    private val drainControls: () -> Unit,
    private val stepRoom: () -> Unit,
    private val publish: () -> Unit,
    private val advanceRuntimeLifecycle: (() -> Unit)? = null,
    private val drainIoCallbacks: (() -> Unit)? = null,
    private val timing: CallbackTiming = CallbackTiming(Logger.getLogger(ApplicationCycle::class.java.name)),
) {
    private val ownerThread = Thread.currentThread()
    private var stepping = false

    fun step() {
        check(Thread.currentThread() === ownerThread) { "应用循环只能在创建它的编排线程执行" }
        check(!stepping) { "应用循环不能递归执行" }
        stepping = true
        try {
            timing.measure("application cycle") {
                updateScope()
                drainOperations()
                updateScope()
                acceptInput()
                drainControls()
                updateScope()
                advanceRuntimeLifecycle?.let {
                    it()
                    updateScope()
                }
                drainIoCallbacks?.let {
                    it()
                    updateScope()
                }
                stepRoom()
                publish()
            }
        } finally {
            stepping = false
        }
    }
}
