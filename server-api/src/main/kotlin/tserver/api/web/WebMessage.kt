package tserver.api.web

import tserver.api.application.ServerRequestAccess
import java.util.Collections
import java.util.Locale

enum class WebMethod { GET, POST, PUT, PATCH, DELETE, HEAD }

/** 仅为宿主认证结果的只读展示，不是可以转交给其他入口的授权凭证。 */
interface WebPrincipal {
    val subject: String
    val permissions: Set<String>
}

/**
 * 宿主须发布不可变参数/头部集合，所有正文访问均受已验证的请求预算约束。
 * 宿主认证使用 `Authorization`；该敏感请求头不得暴露给插件处理器。
 */
interface WebRequest {
    val requestId: String
    val method: WebMethod
    val path: String
    val pathParameters: Map<String, String>
    val query: Map<String, List<String>>
    val headers: Map<String, List<String>>
    val body: WebRequestBody
}

interface WebRequestBody {
    val size: Long
    /** 返回副本；不暴露网络流或可变共享缓冲区。 */
    fun bytes(): ByteArray
    fun text(): String
    fun json(): WebJson
}

enum class WebInputFailure { INVALID_ARGUMENT, INVALID_UTF8, INVALID_JSON, UNSUPPORTED_MEDIA_TYPE }
class WebInputException(val reason: WebInputFailure) : IllegalArgumentException(reason.name)

interface WebCall {
    val request: WebRequest
    val principal: WebPrincipal?
    /** 注册时的宿主声明，仅供查看；不是调用者可变更的授权依据。 */
    val access: WebAccess
    val server: ServerRequestAccess
}

sealed interface WebBody {
    data object Empty : WebBody
    data class Text(val value: String) : WebBody
    data class Json(val value: WebJson) : WebBody
}

/** 返回值仅描述响应；是否仍可发送还须由宿主检查请求、租约及响应预算。 */
class WebResponse(
    val status: Int = 200,
    val body: WebBody = WebBody.Empty,
    headers: Map<String, List<String>> = emptyMap(),
) {
    val headers: Map<String, List<String>>

    init {
        require(status in 200..599) { "只支持最终 HTTP 响应状态" }
        val copy = LinkedHashMap<String, List<String>>()
        headers.forEach { (name, values) ->
            require(name.isNotEmpty() && name.all {
                it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "!#$%&'*+-.^_`|~"
            }) { "响应头名称无效" }
            require(name.lowercase(Locale.ROOT) !in TRANSPORT_HEADERS) { "此响应头由宿主控制" }
            require(copy.keys.none { it.equals(name, ignoreCase = true) }) { "响应头名称大小写重复" }
            require(values.all { value -> value.none { Character.isISOControl(it) && it != '\t' } }) {
                "响应头包含控制字符"
            }
            copy[name] = Collections.unmodifiableList(ArrayList(values))
        }
        this.headers = Collections.unmodifiableMap(copy)
    }

    companion object {
        private val TRANSPORT_HEADERS = setOf(
            "connection", "content-length", "transfer-encoding", "keep-alive", "proxy-authenticate",
            "proxy-authorization", "te", "trailer", "upgrade", "content-type",
        )
        fun text(value: String, status: Int = 200) = WebResponse(status, WebBody.Text(value))
        fun json(value: WebJson, status: Int = 200) = WebResponse(status, WebBody.Json(value))
    }
}
