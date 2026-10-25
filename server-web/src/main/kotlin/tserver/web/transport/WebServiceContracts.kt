package tserver.web.transport

import tserver.api.application.ServerRequestAccess
import tserver.api.web.WebAccess
import tserver.api.web.WebPrincipal
import tserver.web.registry.WebOwnerLease
import tserver.web.registry.WebResolution
import java.time.Duration

/** 普通 class 避免 data class 的 toString 自动输出 token。0 端口用于独立测试。 */
class WebServerConfig(
    val bindAddress: String = "127.0.0.1",
    val port: Int = 5124,
    val token: String,
    val requestTimeout: Duration = Duration.ofSeconds(15),
    val maxRequestBytes: Int = 64 * 1024,
    val maxResponseBytes: Int = 1024 * 1024,
    val maxJsonDepth: Int = 32,
    val maxJsonNodes: Int = 10000,
    val workerThreads: Int = 16,
    val queuedRequests: Int = 64,
    val maxConcurrentPerOwner: Int = 16,
) {
    init {
        require(bindAddress.isNotBlank() && port in 0..65535)
        require(token.length in 16..4096 && token.none { it.isWhitespace() || Character.isISOControl(it) })
        require(!requestTimeout.isNegative && !requestTimeout.isZero)
        require(maxRequestBytes > 0 && maxResponseBytes > 0 && maxJsonDepth in 1..128 && maxJsonNodes > 0)
        require(workerThreads in 1..256 && queuedRequests in 1..4096 && maxConcurrentPerOwner > 0)
    }
}

/** 仅由 HTTP 认证入口调用；取消/完成后 requestActive=false 禁止再次投递。 */
fun interface WebRequestAccessFactory {
    fun create(owner: WebOwnerLease, principal: WebPrincipal?, access: WebAccess,
        requestActive: () -> Boolean): ServerRequestAccess
}

class WebAsset(val bytes: ByteArray, val contentType: String)

/** 按真实租约绑定插件 jar，不能仅凭可复用插件 ID 找另一轮启用的资源。 */
fun interface WebAssetResolver {
    fun read(match: WebResolution.AssetMatch, maxBytes: Int): WebAsset?
}
