package tserver.web.registry

import tserver.api.web.WebAccess
import tserver.api.web.WebHandler
import tserver.api.web.WebMethod
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 单个登记项的生命周期标记；租约关闭或登记关闭后为 false。 */
internal class RegistrationState {
    private val active = AtomicBoolean(true)

    val isActive: Boolean get() = active.get()

    /** 幂等撤销；返回本次调用是否真正改变了状态。 */
    fun deactivate(): Boolean = active.compareAndSet(true, false)
}

internal class RouteEntry(
    val id: Long,
    val method: WebMethod,
    val pattern: RoutePattern,
    val access: WebAccess,
    val handler: WebHandler,
    val lease: WebOwnerLease,
    val state: RegistrationState,
)

internal class RouteMatchResult(
    val entry: RouteEntry,
    pathParameters: Map<String, String>,
) {
    val pathParameters: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(pathParameters))
}

/**
 * 单个方法的路由树：文字边优先于参数边，参数名不同但位置相同会落到同一个终点。
 *
 * 树在发布后不再修改；每次登记/撤销都会重建受影响的树，因此解析无需加锁。
 * 匹配用记忆化回溯，保证解析代价受节点数和段数约束。
 *
 * 参数边被多条路由共享，因此树中不保存参数名：匹配成功后按最终命中的
 * [RoutePattern] 与完整请求段做位置抽取，避免共享边残留首条路由的名字。
 */
internal class RouteTree {
    private val root = RouteNode()

    val isEmpty: Boolean get() = root.isEmptyNode

    fun add(pattern: RoutePattern, entry: RouteEntry) {
        var node = root
        for (segment in pattern.segments) {
            node = when (segment) {
                is RouteSegment.Literal -> node.literals.getOrPut(segment.value) { RouteNode() }
                is RouteSegment.Parameter -> node.parameter ?: RouteNode().also { node.parameter = it }
            }
        }
        if (node.entry != null) {
            throw WebRouteConflictException("路由冲突: ${entry.method.name} ${pattern.canonicalPath}")
        }
        node.entry = entry
    }

    fun match(segments: List<String>): RouteMatchResult? {
        val matcher = Matcher(segments)
        return if (matcher.walk(root, 0)) matcher.result else null
    }

    private class Matcher(private val segments: List<String>) {
        private val failed = HashSet<Long>()
        var result: RouteMatchResult? = null
            private set

        fun walk(node: RouteNode, position: Int): Boolean {
            if (position == segments.size) {
                val entry = node.entry ?: return false
                result = RouteMatchResult(entry, extractParameters(entry.pattern, segments))
                return true
            }
            // 失败状态只取决于节点和位置。
            val key = node.id.toLong() * (WebPathRules.MAX_SEGMENTS + 1L) + position
            if (!failed.add(key)) return false

            val segment = segments[position]
            val literal = node.literals[segment]
            if (literal != null && walk(literal, position + 1)) return true

            val parameter = node.parameter
            if (parameter != null && walk(parameter, position + 1)) return true
            return false
        }
    }
}

/** 按最终命中的模式做位置抽取；共享参数边上不保存任何名字。 */
private fun extractParameters(pattern: RoutePattern, segments: List<String>): Map<String, String> {
    val parameters = LinkedHashMap<String, String>()
    val patternSegments = pattern.segments
    for (index in patternSegments.indices) {
        val segment = patternSegments[index]
        if (segment is RouteSegment.Parameter) parameters[segment.name] = segments[index]
    }
    return parameters
}

internal class RouteNode {
    val literals = LinkedHashMap<String, RouteNode>()
    var parameter: RouteNode? = null
    var entry: RouteEntry? = null

    val id: Int = NEXT_ID.getAndIncrement()

    val isEmptyNode: Boolean
        get() = entry == null && literals.isEmpty() && parameter == null

    private companion object {
        private val NEXT_ID = AtomicInteger()
    }
}
