package tserver.web.registry

import java.util.Collections

/** 插件声明路径中的一段：文字段或单段参数。首版不支持跨段 catch-all 与正则。 */
sealed interface RouteSegment {
    data class Literal(val value: String) : RouteSegment
    data class Parameter(val name: String) : RouteSegment
}

/**
 * 已解析的插件路由模式。
 *
 * [signature] 用文字值/null 表示参数位置，参数名不同但签名相同即视为同一模式（冲突）。
 */
class RoutePattern internal constructor(segments: List<RouteSegment>) {
    val segments: List<RouteSegment> = Collections.unmodifiableList(ArrayList(segments))

    val canonicalPath: String =
        if (segments.isEmpty()) "/" else "/" + segments.joinToString("/") { segment ->
            when (segment) {
                is RouteSegment.Literal -> segment.value
                is RouteSegment.Parameter -> "{${segment.name}}"
            }
        }

    val signature: List<String?> = segments.map { segment ->
        when (segment) {
            is RouteSegment.Literal -> segment.value
            is RouteSegment.Parameter -> null
        }
    }

    val parameterNames: List<String> =
        segments.mapNotNull { (it as? RouteSegment.Parameter)?.name }

    override fun toString(): String = canonicalPath
}

/**
 * 路由声明路径的校验规则（插件提供的相对路径，不含宿主前缀）。
 *
 * 声明必须是文字：不接受百分号转义、查询串、反斜线、控制字符和原始空格，
 * 参数只能以 `{name}` 独占整段。尾斜杠规则与请求路径一致（至多一个，规范化时移除）。
 */
object RoutePathRules {
    const val MAX_ROUTE_PATH_LENGTH = 512
    const val MAX_ROUTE_SEGMENTS = WebPathRules.MAX_SEGMENTS

    private val PARAMETER_NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")

    fun parse(path: String): RoutePattern {
        if (path.isEmpty()) fail(WebPathError.EMPTY, "路由路径不能为空")
        if (path.length > MAX_ROUTE_PATH_LENGTH) {
            fail(WebPathError.TOO_LONG, "路由路径长度超过 $MAX_ROUTE_PATH_LENGTH")
        }
        if (path[0] != '/') fail(WebPathError.NOT_ABSOLUTE, "路由路径必须以 / 开头")
        if (path.length == 1) return RoutePattern(emptyList())

        val parts = ArrayList(path.substring(1).split('/'))
        if (parts.isNotEmpty() && parts[parts.size - 1].isEmpty()) parts.removeAt(parts.size - 1)
        if (parts.isEmpty()) fail(WebPathError.EMPTY_SEGMENT, "路由路径包含空段")
        if (parts.size > MAX_ROUTE_SEGMENTS) {
            fail(WebPathError.TOO_MANY_SEGMENTS, "路由段数超过 $MAX_ROUTE_SEGMENTS")
        }

        val names = LinkedHashSet<String>()
        val segments = ArrayList<RouteSegment>(parts.size)
        for (part in parts) {
            if (part.isEmpty()) fail(WebPathError.EMPTY_SEGMENT, "路由路径包含空段: $path")
            segments += parseSegment(part, names)
        }
        return RoutePattern(segments)
    }

    private fun parseSegment(raw: String, names: MutableSet<String>): RouteSegment {
        if (raw.indexOf('{') >= 0 || raw.indexOf('}') >= 0) {
            if (raw.length < 3 || raw[0] != '{' || raw[raw.length - 1] != '}') {
                fail(WebPathError.INVALID_PARAMETER, "参数必须独占整段: $raw")
            }
            val name = raw.substring(1, raw.length - 1)
            if (!PARAMETER_NAME.matches(name)) {
                fail(WebPathError.INVALID_PARAMETER, "参数名非法: $raw")
            }
            if (!names.add(name)) fail(WebPathError.DUPLICATE_PARAMETER, "同一路由内参数名重复: $name")
            return RouteSegment.Parameter(name)
        }
        validateLiteral(raw)
        return RouteSegment.Literal(raw)
    }

    private fun validateLiteral(raw: String) {
        WebPathRules.requireWellFormedUnicode(raw)
        if (raw == "." || raw == "..") fail(WebPathError.DOT_SEGMENT, "路由路径不能包含点段")
        for (char in raw) {
            when {
                char == '%' -> fail(WebPathError.AMBIGUOUS_ENCODING, "路由声明不能包含百分号转义: $raw")
                char == '\\' -> fail(WebPathError.BACKSLASH, "路由声明不能包含反斜线: $raw")
                char == '?' || char == '#' -> fail(WebPathError.QUERY_IN_PATH, "路由声明不能包含查询串或片段: $raw")
                Character.isISOControl(char) -> fail(WebPathError.CONTROL_CHARACTER, "路由声明不能包含控制字符")
                char == ' ' -> fail(WebPathError.ILLEGAL_CHARACTER, "路由声明不能包含原始空格: $raw")
                else -> Unit
            }
        }
    }

    private fun fail(reason: WebPathError, message: String): Nothing = throw WebPathException(reason, message)
}
