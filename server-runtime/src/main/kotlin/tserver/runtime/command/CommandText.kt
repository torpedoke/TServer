package tserver.runtime.command

/** 一个参数词及其在原始输入中的 UTF-16 区间，供错误提示定位。 */
internal data class CommandToken(val text: String, val start: Int, val end: Int)

/** 分词失败时保留出错位置；消息面向用户，不带内部路径。 */
class CommandTextException(message: String, val offset: Int) : IllegalArgumentException(message)

/** 严格分词，不执行 shell 语法。空引号代表一个空参数。 */
internal object CommandText {
    fun tokens(text: String, maxTokens: Int): List<String> = scan(text, maxTokens).map { it.text }

    fun scan(text: String, maxTokens: Int): List<CommandToken> {
        val result = mutableListOf<CommandToken>()
        val word = StringBuilder()
        var quote: Char? = null
        var quoteStart = -1
        var started = false
        var wordStart = -1
        var wordEnd = 0
        var index = 0
        fun flush() {
            if (started) {
                if (result.size >= maxTokens) throw CommandTextException("参数数量过多（最多 $maxTokens 个）", wordStart)
                result += CommandToken(word.toString(), wordStart, wordEnd)
                word.setLength(0)
                started = false
                wordStart = -1
                wordEnd = 0
            }
        }
        while (index < text.length) {
            val ch = text[index++]
            when {
                quote != null && ch == '\\' -> {
                    val escapeStart = index - 1
                    if (index >= text.length) throw CommandTextException("转义未完成：反斜杠后缺少字符", escapeStart)
                    val next = text[index++]
                    if (next != quote && next != '\\') {
                        throw CommandTextException("无效转义：\\$next（引号内只支持 \\$quote 和 \\\\）", escapeStart)
                    }
                    word.append(next)
                    wordEnd = index
                }
                quote != null && ch == quote -> { quote = null; wordEnd = index }
                quote != null -> { word.append(ch); wordEnd = index }
                ch == '\'' || ch == '"' -> {
                    if (!started) { started = true; wordStart = index - 1 }
                    quote = ch
                    quoteStart = index - 1
                    wordEnd = index
                }
                ch.isWhitespace() -> flush()
                else -> {
                    if (!started) { started = true; wordStart = index - 1 }
                    word.append(ch)
                    wordEnd = index
                }
            }
        }
        if (quote != null) throw CommandTextException("引号未闭合：$quote 从这里开始，缺少对应的结束引号", quoteStart)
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
