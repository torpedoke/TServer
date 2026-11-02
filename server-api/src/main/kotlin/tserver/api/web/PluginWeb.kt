package tserver.api.web

import tserver.api.Registration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

sealed interface WebAccess {
    data object Public : WebAccess
    data class Permission(val name: String) : WebAccess {
        init { require(name.isNotBlank()) { "权限名不能为空" } }
    }
}

/** path 是插件 API 命名空间内的路径；完整路径、规范化和冲突由宿主决定。 */
data class WebRoute(val method: WebMethod, val path: String, val access: WebAccess)

fun interface WebHandler {
    /** HTTP 工作线程调用；耗时工作返回异步结果，不得阻塞会话线程。 */
    fun handle(call: WebCall): CompletionStage<WebResponse>
}

/** 绑定一个插件启用租约的注册器；关闭注册、启用失败或停用时撤销，不提供监听器对象。 */
interface PluginWeb {
    fun register(route: WebRoute, handler: WebHandler): Registration

    /** 仅挂载本插件 jar 的资源，位于宿主编排的独立短路径下，不提供任意文件系统目录映射。 */
    fun assets(path: String, resourceRoot: String, access: WebAccess): Registration

    /** 宿主未提供 HTTP 接入时的安全占位：读不抛，注册一律按稳定能力 ID 拒绝。 */
    object Unsupported : PluginWeb {
        override fun register(route: WebRoute, handler: WebHandler): Registration =
            throw tserver.api.UnsupportedCapabilityException(tserver.api.HostCapability.WEB)

        override fun assets(path: String, resourceRoot: String, access: WebAccess): Registration =
            throw tserver.api.UnsupportedCapabilityException(tserver.api.HostCapability.WEB)
    }
}

fun PluginWeb.get(path: String, access: WebAccess, handler: (WebCall) -> WebResponse): Registration =
    register(WebRoute(WebMethod.GET, path, access)) { call ->
        handlerStage { CompletableFuture.completedFuture(handler(call)) }
    }

fun PluginWeb.post(path: String, access: WebAccess, handler: (WebCall) -> WebResponse): Registration =
    register(WebRoute(WebMethod.POST, path, access)) { call ->
        handlerStage { CompletableFuture.completedFuture(handler(call)) }
    }

fun PluginWeb.getAsync(path: String, access: WebAccess, handler: WebHandler): Registration =
    register(WebRoute(WebMethod.GET, path, access)) { call -> handlerStage { handler.handle(call) } }

fun PluginWeb.postAsync(path: String, access: WebAccess, handler: WebHandler): Registration =
    register(WebRoute(WebMethod.POST, path, access)) { call -> handlerStage { handler.handle(call) } }

private fun handlerStage(action: () -> CompletionStage<WebResponse>): CompletionStage<WebResponse> =
    try { action() } catch (error: Exception) { CompletableFuture.failedFuture(error) }
