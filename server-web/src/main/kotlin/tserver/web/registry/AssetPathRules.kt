package tserver.web.registry

/**
 * 资源挂载路径与 jar 内资源根的校验。只记录元数据，不读取任何文件或 jar 条目。
 */
internal object AssetPathRules {
    const val MAX_RESOURCE_ROOT_LENGTH = 256

    /** 挂载路径相对 UI 前缀，只能是文字段（参数段对文件定位没有意义）。 */
    fun parseMountPath(path: String): RoutePattern {
        val pattern = RoutePathRules.parse(path)
        if (pattern.segments.any { it is RouteSegment.Parameter }) {
            throw WebPathException(WebPathError.INVALID_PARAMETER, "资源挂载路径不能包含参数: $path")
        }
        return pattern
    }

    /** 资源根必须是 jar 内相对目录：无前导 `/`、无点段、无反斜线，规范化后不带尾斜杠。 */
    fun normalizeResourceRoot(value: String): String {
        if (value.isEmpty()) fail(WebPathError.ILLEGAL_CHARACTER, "资源根不能为空")
        if (value.length > MAX_RESOURCE_ROOT_LENGTH) {
            fail(WebPathError.TOO_LONG, "资源根长度超过 $MAX_RESOURCE_ROOT_LENGTH")
        }
        WebPathRules.requireWellFormedUnicode(value)
        if (value.startsWith('/')) fail(WebPathError.ILLEGAL_CHARACTER, "资源根必须是 jar 内相对路径: $value")

        val parts = ArrayList(value.split('/'))
        if (parts.isNotEmpty() && parts[parts.size - 1].isEmpty()) parts.removeAt(parts.size - 1)
        if (parts.isEmpty()) fail(WebPathError.ILLEGAL_CHARACTER, "资源根不能为空")

        for (part in parts) {
            if (part.isEmpty()) fail(WebPathError.EMPTY_SEGMENT, "资源根包含空段: $value")
            if (part == "." || part == "..") fail(WebPathError.DOT_SEGMENT, "资源根不能包含点段: $value")
            for (char in part) {
                when {
                    char == '\\' -> fail(WebPathError.BACKSLASH, "资源根不能包含反斜线: $value")
                    char == '%' -> fail(WebPathError.AMBIGUOUS_ENCODING, "资源根不能包含百分号转义: $value")
                    char == '?' || char == '#' -> fail(WebPathError.QUERY_IN_PATH, "资源根不能包含查询串或片段: $value")
                    Character.isISOControl(char) -> fail(WebPathError.CONTROL_CHARACTER, "资源根不能包含控制字符")
                    char == ' ' -> fail(WebPathError.ILLEGAL_CHARACTER, "资源根不能包含原始空格: $value")
                    else -> Unit
                }
            }
        }
        return parts.joinToString("/")
    }

    private fun fail(reason: WebPathError, message: String): Nothing = throw WebPathException(reason, message)
}
