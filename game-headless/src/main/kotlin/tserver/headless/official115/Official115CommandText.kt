package tserver.headless.official115

/**
 * 原版聊天框里的快捷命令文本规范化。
 *
 * 客户端点 Start / +New AI 发的是 `-qc -start` / `-qc -addai`；官方自己的日志把 `-qc` 重写成
 * `[COMMAND] ` 后才打印，所以那行日志里是两个空格。回调收到的是**清洗前**的原文（官方在
 * `ad` 里只做了截断与控制字符清理），因此这里同时兼容两种前缀，避免同一消息在两端解释不同。
 */
internal object Official115CommandText {
    private const val LOG_PREFIX = "[COMMAND]"

    /** 去掉日志标记、`-qc` 与所有前导 `-`/`.`/`_`，得到不带前缀的命令文本。 */
    fun normalize(raw: String?): String {
        var value = raw?.trim() ?: return ""
        if (value.regionMatches(0, LOG_PREFIX, 0, LOG_PREFIX.length, ignoreCase = true)) {
            value = value.substring(LOG_PREFIX.length).trim()
        }
        if (value.startsWith("-qc", ignoreCase = true)) value = value.substring(3).trim()
        while (value.isNotEmpty() && value[0] in "-._") value = value.substring(1).trim()
        return value
    }

    /** 命令名（小写）。空文本返回空串，调用方据此判定"不是命令"。 */
    fun name(raw: String?): String = normalize(raw).substringBefore(' ').lowercase()

    /** 命令参数（未做解析）；无参命令用它判定是否带了多余后缀。 */
    fun argument(raw: String?): String {
        val normalized = normalize(raw)
        val space = normalized.indexOf(' ')
        return if (space < 0) "" else normalized.substring(space + 1).trim()
    }

    /**
     * 原版代理房主切换地图类型时会清空地图名，发送 null 占位。
     * 占位不携带目标类型，不能推断为自定义地图，也不能作为真实地图选择。
     */
    fun isMapBrowserProbe(argument: String): Boolean {
        val value = argument.trim()
        if (value.isEmpty()) return true
        val unwrapped = value.removePrefix("[").removeSuffix("]").trim()
            .removeSurrounding("'", "'").removeSurrounding("\"", "\"").trim()
        return unwrapped.equals("null", ignoreCase = true)
    }
}
