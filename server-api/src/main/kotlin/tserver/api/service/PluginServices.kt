package tserver.api.service

import tserver.api.Registration
import tserver.api.io.CancellationSignal
import tserver.api.io.CompletionSink
import tserver.api.io.IoOptions
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue

/**
 * 官方宿主中介服务的稳定标识。
 *
 * [apiVersion] 参与发现匹配；不兼容契约必须提升版本，不能复用旧版本的 DTO 解释。
 */
data class PluginServiceId(val value: String, val apiVersion: Int) {
    init {
        require(value.length in 1..128 && value.matches(SERVICE_ID)) { "插件服务 ID 无效" }
        require(apiVersion in 1..1024) { "插件服务 API 版本无效" }
    }

    private companion object {
        val SERVICE_ID = Regex("[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*")
    }
}

/**
 * 跨插件边界的请求 DTO。
 *
 * [payload] 只接受宿主共享 API 中的 [IoValue]。宿主在受理时深拷贝并计量，
 * 不接受插件自定义实现、实现对象、引擎对象、连接、事务句柄或异常。
 */
data class PluginServiceCall(
    val service: PluginServiceId,
    val method: String,
    val payload: IoValue = IoValue.Null,
) {
    init {
        require(method.length in 1..64 && method.matches(METHOD)) { "插件服务方法名无效" }
    }

    private companion object {
        val METHOD = Regex("[A-Za-z][A-Za-z0-9_.-]*")
    }
}

/**
 * 宿主线程上的异步完成句柄。handler 可先提交宿主异步事务，再在事务完成后调用
 * [complete] 或 [fail]。重复、迟到或租约失效后的完成返回 false。
 */
interface PluginServiceCompletion {
    /** 超过请求 deadline 后返回 false，调用方收到 OutcomeUnknown。 */
    fun complete(value: IoValue): Boolean
    /**
     * handler 已开始执行时，失败不能证明没有副作用；宿主向调用方返回 OutcomeUnknown。
     * 返回 false 表示 completion 已失效或调用线程不合法。
     */
    fun fail(reason: tserver.api.io.IoFailure): Boolean
}

/** handler 本次调用的上下文；[cancellation] 可转交给已提交的宿主异步任务。 */
interface PluginServiceCallContext : PluginServiceCompletion {
    /** Broker 从调用方插件租约注入，不能由 request payload 伪造。 */
    val callerId: String
    val cancellation: CancellationSignal
}

/**
 * provider 侧处理器。它由宿主保存并在宿主线程的有界 drain 中调用，不得阻塞等待
 * 文件、网络、数据库或 Future。宿主无法抢占已进入 handler 的普通插件代码；
 * 因此 handler 必须立即提交现有宿主 IO 并返回，之后通过上下文完成。
 */
fun interface PluginServiceHandler {
    fun handle(call: PluginServiceCall, context: PluginServiceCallContext)
}

/**
 * 一次服务发现得到的宿主代理。代理只绑定该次发现的 provider 发布，
 * provider 撤销后不会自动改连到同 ID 的新发布。
 */
interface PluginService {
    /**
     * 可在 HTTP/IO 工作线程调用。只做有界复制和线程安全入队，不等于已执行；
     * [sink] 必须源自同一启用租约在宿主线程捕获的 target。结果回调只在宿主线程投递。
     */
    fun request(
        call: PluginServiceCall,
        sink: CompletionSink<IoResult>,
        options: IoOptions = IoOptions(),
    ): IoSubmission
}

/** 所有插件生命周期都可使用的只读发现入口。 */
interface PluginServiceLookup {
    fun find(id: PluginServiceId): PluginService?

    object Unsupported : PluginServiceLookup {
        override fun find(id: PluginServiceId): PluginService? = null
    }
}

/**
 * 应用级插件租约内的服务注册入口。关闭注册只撤销对应的发布；
 * 租约关闭时宿主必须撤销该租约创建的全部发布。
 */
interface PluginServiceRegistry : PluginServiceLookup {
    fun publish(id: PluginServiceId, handler: PluginServiceHandler): Registration

    object Unsupported : PluginServiceRegistry {
        override fun find(id: PluginServiceId): PluginService? = null
        override fun publish(id: PluginServiceId, handler: PluginServiceHandler): Registration =
            throw IllegalStateException("宿主未提供插件服务注册能力")
    }
}
