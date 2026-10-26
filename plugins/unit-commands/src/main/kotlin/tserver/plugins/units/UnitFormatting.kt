package tserver.plugins.units

import tserver.api.gameplay.UnitMemoryValue

/** 命令文本面向聊天窗口：压成单行、去除控制字符，并限制单行长度。 */
internal object UnitFormatting {
    const val PAGE_SIZE = 5
    const val MAX_LINE_CODE_POINTS = 150

    fun displayWidth(text: String): Int {
        var width = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            width += if (codePoint in 0x1100..0x115F || codePoint in 0x2E80..0xA4CF || codePoint in 0xAC00..0xD7A3 ||
                codePoint in 0xF900..0xFAFF || codePoint in 0xFE30..0xFE4F || codePoint in 0xFF00..0xFF60 ||
                codePoint in 0xFFE0..0xFFE6 || codePoint in 0x1F300..0x1FAFF) 2 else 1
            index += Character.charCount(codePoint)
        }
        return width
    }

    /** HTML 实体会在聊天帧数量上被宿主当作字符；这里统一按显示宽度截断。 */
    private fun clipToDisplayWidth(text: String, maxWidth: Int): String {
        if (displayWidth(text) <= maxWidth) return text
        var width = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val next = width + if (codePoint in 0x1100..0x115F || codePoint in 0x2E80..0xA4CF ||
                codePoint in 0xAC00..0xD7A3 || codePoint in 0xF900..0xFAFF ||
                codePoint in 0xFE30..0xFE4F || codePoint in 0xFF00..0xFF60 ||
                codePoint in 0xFFE0..0xFFE6 || codePoint in 0x1F300..0x1FAFF) 2 else 1
            if (next > maxWidth - 1) break
            width = next
            index += Character.charCount(codePoint)
        }
        return text.substring(0, index) + "…"
    }

    fun line(text: String): String = clip(singleLine(text))

    fun singleLine(text: String): String = buildString(text.length) {
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            index += Character.charCount(codePoint)
            if (codePoint == '\n'.code || codePoint == '\r'.code || codePoint == '\t'.code ||
                codePoint == 0x2028 || codePoint == 0x2029 || Character.isISOControl(codePoint)
            ) {
                append(' ')
            } else {
                appendCodePoint(codePoint)
            }
        }
    }

    fun clip(text: String, maxCodePoints: Int = MAX_LINE_CODE_POINTS): String {
        if (text.codePointCount(0, text.length) <= maxCodePoints) return text
        // 省略号本身占一位，调用方传入的是含省略号的总预算。
        val end = text.offsetByCodePoints(0, (maxCodePoints - 1).coerceAtLeast(1))
        return text.substring(0, end) + "…"
    }

    fun number(value: Double): String = when {
        value.isNaN() -> "NaN"
        value == Double.POSITIVE_INFINITY -> "+Inf"
        value == Double.NEGATIVE_INFINITY -> "-Inf"
        else -> value.toString().removeSuffix(".0")
    }

    fun memory(value: UnitMemoryValue): String = when (value) {
        is UnitMemoryValue.Number -> "Number(${number(value.value)})"
        is UnitMemoryValue.Bool -> "Bool(${value.value})"
        is UnitMemoryValue.Text -> if (value.value == null) "Text(null)" else "Text(\"${value.value}\")"
        is UnitMemoryValue.Unit -> value.value?.let { "Unit(#${it.id})" } ?: "Unit(null)"
        UnitMemoryValue.Missing -> "Missing"
        is UnitMemoryValue.Unsupported -> "Unsupported(${value.type})"
    }

    fun values(values: Collection<String>?): String = when {
        values == null -> "未提供"
        values.isEmpty() -> "无"
        else -> values.sorted().joinToString(", ")
    }

    fun slot(value: Int?): String = value?.let { (it + 1).toString() } ?: "-"

    fun team(value: Int?): String = value?.toString() ?: "-"

    /** 最多 maxLines 行明细，加一条精确的省略说明；插件读取接口支持按字段投影。 */
    fun memoryLines(
        prefix: String,
        entries: List<Pair<String, String>>,
        maxLines: Int = 3,
        maxFields: Int = Int.MAX_VALUE,
    ): List<String> {
        if (entries.isEmpty()) return listOf(prefix + "无")
        val lines = mutableListOf<String>()
        var current = StringBuilder(prefix)
        var included = 0
        for (entry in entries) {
            if (lines.size == maxLines || included >= maxFields) {
                break
            }
            val token = entry.first + "=" + entry.second
            val separator = if (included == 0) "" else ", "
            if (current.length > prefix.length && current.length + separator.length + token.length > 145) {
                lines += line(current.toString())
                current = StringBuilder()
                if (lines.size == maxLines) {
                    break
                }
            }
            if (current.isNotEmpty()) current.append(separator)
            current.append(token)
            included += 1
        }
        if (current.isNotEmpty()) lines += line(current.toString())
        val omitted = entries.size - included
        if (omitted > 0) {
            if (lines.size == maxLines) {
                val marker = " …另有 $omitted 项未展开"
                val room = (MAX_LINE_CODE_POINTS - displayWidth(marker) - 1).coerceAtLeast(1)
                lines[lines.lastIndex] = clipToDisplayWidth(lines.last(), room) + marker
            } else {
                lines += "…另有 $omitted 项未展开"
            }
        }
        return lines.take(maxLines)
    }

}
