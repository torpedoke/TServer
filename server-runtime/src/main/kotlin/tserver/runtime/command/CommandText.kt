package tserver.runtime.command

/** 严格分词，不执行 shell 语法。空引号代表一个空参数。 */
internal object CommandText {
    fun tokens(text: String, maxTokens: Int): List<String> {
        val result = mutableListOf<String>()
        val word = StringBuilder()
        var quote: Char? = null
        var started = false
        var index = 0
        fun flush() {
            if (started) {
                require(result.size < maxTokens) { "参数数量过多" }
                result += word.toString()
                word.setLength(0)
                started = false
            }
        }
        while (index < text.length) {
            val ch = text[index++]
            when {
                quote != null && ch == '\\' -> {
                    require(index < text.length) { "转义未完成" }
                    val next = text[index++]
                    require(next == quote || next == '\\') { "无效转义" }
                    word.append(next)
                }
                quote != null && ch == quote -> quote = null
                quote != null -> word.append(ch)
                ch == '\'' || ch == '"' -> { quote = ch; started = true }
                ch.isWhitespace() -> flush()
                else -> { word.append(ch); started = true }
            }
        }
        require(quote == null) { "引号未闭合" }
        flush()
        return result
    }
}

/** 普通聊天返回 null；匹配到前缀但命令为空仍属于命令输入。 */
class CommandPrefixes(prefixes: List<String>) {
    private val prefixes = prefixes.distinct().sortedByDescending { it.length }
    init { require(this.prefixes.all { it.isNotBlank() && it.none { c -> c.isWhitespace() || c.isISOControl() } }) }
    fun extract(message: String): String? = prefixes.firstOrNull { message.startsWith(it) }
        ?.let { message.substring(it.length).trim() }
}
