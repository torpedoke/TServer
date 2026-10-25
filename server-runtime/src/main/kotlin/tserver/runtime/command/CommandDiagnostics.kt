package tserver.runtime.command

import tserver.game.EnginePhase

/**
 * 集中生成命令诊断。只读命令定义和已扫描的输入，不执行命令、不查询游戏状态。
 *
 * 玩家的命令回执会经过消息分段，分段时每行的前导空白会被去掉；因此箭头前置的
 * 对齐填充使用 ASCII 句点而不是空格，保证在聊天里仍能指向原始输入列。
 */
internal object CommandDiagnostics {
    private const val INPUT_LABEL = "输入（不含聊天前缀）："
    /** 回显窗口按显示列计算，给宽字符留出双倍空间。 */
    private const val MAX_ECHO_WIDTH = 64
    /** 单行显示宽度；同时保证 UTF-16 长度低于消息分段的 180。 */
    private const val MAX_LINE_WIDTH = 150
    private const val MAX_LISTED = 5
    /** 消息服务单个请求最多 12 帧；预留一帧余量。 */
    private const val MAX_MESSAGE_LINES = 11

    fun lexical(text: String, error: CommandTextException): CommandMessage {
        val reason = error.message ?: "输入无效"
        val marker = when {
            reason.startsWith("引号未闭合") -> "↑ 这里的引号没有结束"
            reason.startsWith("无效转义") || reason.startsWith("转义未完成") -> "↑ 此处转义无效"
            else -> "↑ 此处输入无效"
        }
        return CommandMessage(CommandStatus.INVALID_ARGUMENT, render(
            headline = "输入有误：$reason",
            details = listOf("位置：第 ${codePointColumn(text, error.offset)} 个字符"),
            text = text,
            offset = error.offset,
            marker = marker,
        ))
    }

    fun emptyCommand(visible: List<CommandDefinition>): CommandMessage {
        val helpVisible = visible.any { it.name == "help" }
        return CommandMessage(CommandStatus.INVALID_ARGUMENT, render(
            headline = "命令为空",
            details = listOf(if (helpVisible) "输入 help 查看可用命令。" else "没有可显示的命令。"),
        ))
    }

    fun missingArgument(
        text: String,
        definition: CommandDefinition,
        argumentIndex: Int,
        argument: CommandArgument<*>,
    ): CommandMessage {
        val details = mutableListOf("需：<${argument.name}:${argument.typeLabel}>")
        argument.purpose?.let { details += "用途：$it" }
        argument.sample?.let { details += "示例值：${clip(it)}" }
        return CommandMessage(CommandStatus.INVALID_ARGUMENT, render(
            headline = "缺少参数：第 ${argumentIndex + 1} 个参数「${argument.name}」",
            details = details,
            text = text,
            offset = text.length,
            marker = "↑ 此处需要参数",
            usage = definition.usage(),
            example = exampleFor(definition),
        ))
    }

    fun invalidArgument(
        text: String,
        definition: CommandDefinition,
        argumentIndex: Int,
        argument: CommandArgument<*>,
        raw: String,
        reason: String,
        offset: Int,
    ): CommandMessage {
        val details = mutableListOf("需：${requirement(reason)}")
        argument.purpose?.let { details += "用途：$it" }
        argument.sample?.let { details += "示例值：${clip(it)}" }
        return CommandMessage(CommandStatus.INVALID_ARGUMENT, render(
            headline = "参数 ${argumentIndex + 1}「${argument.name}」的值「${clip(raw)}」无效",
            details = details,
            text = text,
            offset = offset,
            marker = "↑ 此处需要${clip(argument.typeLabel, 24)}",
            usage = definition.usage(),
            example = exampleFor(definition),
        ))
    }

    fun extraArgument(
        text: String,
        definition: CommandDefinition,
        tokenIndex: Int,
        raw: String,
        offset: Int,
    ): CommandMessage {
        val details = if (definition.arguments.isEmpty()) listOf("此命令不接受参数。")
        else listOf("此命令最多接受 ${definition.arguments.size} 个参数。")
        return CommandMessage(CommandStatus.INVALID_ARGUMENT, render(
            headline = "参数过多：第 ${tokenIndex + 1} 个词「${clip(raw)}」多余",
            details = details,
            text = text,
            offset = offset,
            marker = "↑ 此处起为多余参数",
            usage = definition.usage(),
            example = exampleFor(definition),
        ))
    }

    fun unknownSubcommand(
        text: String,
        group: String,
        offending: String?,
        offset: Int,
        candidates: List<CommandDefinition>,
    ): CommandMessage {
        val lines = mutableListOf<String>()
        if (candidates.isEmpty()) {
            lines += "没有可用的子命令。"
        } else {
            lines += "可用子命令："
            lines += candidates.take(MAX_LISTED).map { "  ${it.usage()}：${summary(it)}${phaseNote(it)}" }
        }
        val example = candidates.firstOrNull()?.let(::exampleFor)
        val headline = if (offending == null) "缺少子命令：$group"
        else "未知子命令「${clip(offending)}」：$group"
        return CommandMessage(
            if (offending == null) CommandStatus.INVALID_ARGUMENT else CommandStatus.UNKNOWN_COMMAND,
            render(
                headline = headline,
                details = lines,
                text = text,
                offset = offset,
                marker = if (offending == null) "↑ 此处需要子命令" else "↑ 此处子命令无效",
                example = example,
            ),
        )
    }

    fun unknownCommand(
        text: String,
        raw: String,
        offset: Int,
        visible: List<CommandDefinition>,
    ): CommandMessage {
        val lines = mutableListOf<String>()
        if (visible.isEmpty()) {
            lines += "没有可显示的命令。"
        } else {
            lines += "可用命令："
            lines += visible.take(MAX_LISTED).map { "  ${it.usage()}：${summary(it)}${phaseNote(it)}" }
            if (visible.size > MAX_LISTED) lines += "  …"
            if (visible.any { it.name == "help" }) lines += "输入 help 查看全部命令。"
        }
        return CommandMessage(CommandStatus.UNKNOWN_COMMAND, render(
            headline = "未知命令「${clip(raw)}」",
            details = lines,
            text = text,
            offset = offset,
            marker = "↑ 此处命令名无效",
        ))
    }

    private fun summary(definition: CommandDefinition): String =
        definition.description.ifBlank { definition.text.ifBlank { definition.name } }

    /** 零参数或全可选参数的命令用命令名本身作为可用示例，兼容未声明 examples 的宿主命令。 */
    private fun exampleFor(definition: CommandDefinition): String? =
        definition.examples.firstOrNull()
            ?: definition.name.takeIf { definition.arguments.all { argument -> argument.optional } }

    private fun phaseNote(definition: CommandDefinition): String {
        if (definition.phases.isEmpty()) return ""
        val phases = definition.phases.joinToString("、") {
            if (it == EnginePhase.IN_MATCH) "对局内" else "战役室"
        }
        return "（阶段：$phases）"
    }

    private fun requirement(reason: String): String {
        val text = reason.removePrefix("需要").trim()
        return text.ifEmpty { "有效值" }
    }

    private fun render(
        headline: String,
        details: List<String> = emptyList(),
        text: String? = null,
        offset: Int = 0,
        marker: String? = null,
        usage: String? = null,
        example: String? = null,
    ): String {
        val lines = mutableListOf<String>()
        lines += fit(headline)
        details.filter { it.isNotBlank() }.forEach { lines += fit(it) }
        if (text != null && marker != null) {
            val echo = echo(text, offset)
            lines += INPUT_LABEL + echo.line
            lines += ".".repeat(displayWidth(INPUT_LABEL) + displayWidth(echo.beforeCaret)) + marker
        }
        if (!usage.isNullOrBlank()) lines += fit("用法：$usage")
        if (!example.isNullOrBlank()) lines += fit("例：$example")
        return lines.take(MAX_MESSAGE_LINES).joinToString("\n")
    }

    private data class Echo(val line: String, val beforeCaret: String)

    /**
     * 去首尾空白并保留列偏移；过长时按显示列截取错误位置附近的窗口。
     * 不能按 UTF-16 长度截断：一个汉字占两列，按长度截取会让一行显示宽度超过聊天帧。
     */
    private fun echo(text: String, offset: Int): Echo {
        val first = text.indexOfFirst { !it.isWhitespace() }
        val last = text.indexOfLast { !it.isWhitespace() }
        if (first < 0 || last < first) return Echo("", "")
        val visible = text.substring(first, last + 1).replace('\t', ' ')
        val position = (offset - first).coerceIn(0, visible.length)
        if (displayWidth(visible) <= MAX_ECHO_WIDTH) {
            return Echo(visible, visible.substring(0, position))
        }
        val budget = MAX_ECHO_WIDTH - 2
        var start = position
        var before = 0
        while (start > 0) {
            val codePoint = visible.codePointBefore(start)
            val width = codePointWidth(codePoint)
            if (before + width > budget / 2) break
            start -= Character.charCount(codePoint)
            before += width
        }
        var end = position
        var after = 0
        while (end < visible.length) {
            val codePoint = visible.codePointAt(end)
            val width = codePointWidth(codePoint)
            if (before + after + width > budget) break
            end += Character.charCount(codePoint)
            after += width
        }
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < visible.length) "…" else ""
        return Echo(
            prefix + visible.substring(start, end) + suffix,
            prefix + visible.substring(start, position),
        )
    }

    private fun codePointColumn(text: String, offset: Int): Int =
        text.codePointCount(0, offset.coerceIn(0, text.length)) + 1

    private fun clip(value: String, maxCodePoints: Int = 40): String {
        val count = value.codePointCount(0, value.length)
        if (count <= maxCodePoints) return value
        return value.substring(0, value.offsetByCodePoints(0, maxCodePoints)) + "…"
    }

    private fun fit(line: String): String {
        val single = line.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
        if (displayWidth(single) <= MAX_LINE_WIDTH) return single
        var width = 0
        var index = 0
        while (index < single.length) {
            val codePoint = single.codePointAt(index)
            val next = width + codePointWidth(codePoint)
            if (next > MAX_LINE_WIDTH - 1) break
            width = next
            index += Character.charCount(codePoint)
        }
        return single.substring(0, index) + "…"
    }

    /** 终端/聊天中的近似列宽；宽字符占两列，制表符已在回显中换成空格。 */
    internal fun displayWidth(text: String): Int {
        var width = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            width += codePointWidth(codePoint)
            index += Character.charCount(codePoint)
        }
        return width
    }

    private fun codePointWidth(codePoint: Int): Int = if (isWide(codePoint)) 2 else 1

    private fun isWide(codePoint: Int): Boolean =
        codePoint in 0x1100..0x115F ||
            codePoint == 0x2329 || codePoint == 0x232A ||
            codePoint in 0x2E80..0x303E ||
            codePoint in 0x3041..0x33FF ||
            codePoint in 0x3400..0x4DBF ||
            codePoint in 0x4E00..0x9FFF ||
            codePoint in 0xA000..0xA4CF ||
            codePoint in 0xA960..0xA97F ||
            codePoint in 0xAC00..0xD7A3 ||
            codePoint in 0xF900..0xFAFF ||
            codePoint in 0xFE10..0xFE19 ||
            codePoint in 0xFE30..0xFE6F ||
            codePoint in 0xFF00..0xFF60 ||
            codePoint in 0xFFE0..0xFFE6 ||
            codePoint in 0x1F300..0x1FAFF ||
            codePoint in 0x20000..0x3FFFD
}
