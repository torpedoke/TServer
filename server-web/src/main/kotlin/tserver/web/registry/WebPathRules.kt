package tserver.web.registry

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Collections

/**
 * 请求路径规范化失败的原因。传输层可以据此映射为 400，而不必解析异常文本。
 */
enum class WebPathError {
    EMPTY,
    NOT_ABSOLUTE,
    TOO_LONG,
    TOO_MANY_SEGMENTS,
    EMPTY_SEGMENT,
    CONTROL_CHARACTER,
    ILLEGAL_CHARACTER,
    INVALID_PERCENT_ESCAPE,
    INVALID_UTF8,
    ENCODED_SEPARATOR,
    BACKSLASH,
    DOT_SEGMENT,
    QUERY_IN_PATH,
    AMBIGUOUS_ENCODING,
    INVALID_PARAMETER,
    DUPLICATE_PARAMETER,
}

class WebPathException(val reason: WebPathError, message: String) : IllegalArgumentException(message)

/** 规范化的请求路径：段已按唯一一套规则解码，[canonicalPath] 是重新拼出的唯一形式。 */
class NormalizedPath(segments: List<String>, val canonicalPath: String) {
    val segments: List<String> = Collections.unmodifiableList(ArrayList(segments))

    val depth: Int get() = segments.size

    override fun equals(other: Any?): Boolean =
        other is NormalizedPath && other.segments == segments && other.canonicalPath == canonicalPath

    override fun hashCode(): Int = 31 * segments.hashCode() + canonicalPath.hashCode()

    override fun toString(): String = "NormalizedPath($canonicalPath)"
}

/**
 * 路径规范化的唯一规则来源：路由匹配和资源定位共用同一个结果，不做第二次解码。
 *
 * 规则：
 * - 只接受绝对路径（前导 `/`），拒绝 `?`/`#`，HTTP 查询串不属于路径。
 * - 逐段解码一次百分号转义；`+` 保持为加号，不当作空格。
 * - 拒绝编码后的 `/`、`\`、`%`（避免分隔符歧义与双重解码）。
 * - 拒绝 `.`、`..` 段、空段、控制字符、原始空格与原始反斜线。
 * - 原始非 ASCII 字符按 UTF-8 重新编码后与转义字节一起严格解码，非法 UTF-8 一律拒绝。
 * - 至多一个尾斜杠，规范化时移除；`/` 是根路径（零段）。
 * - 长度与段数有界，保证注册和解析预算可控。
 */
object WebPathRules {
    const val MAX_PATH_LENGTH = 2048
    const val MAX_SEGMENTS = 32

    private val ROOT = NormalizedPath(emptyList(), "/")

    fun normalize(encodedPath: String): NormalizedPath {
        if (encodedPath.isEmpty()) fail(WebPathError.EMPTY, "路径不能为空")
        if (encodedPath.length > MAX_PATH_LENGTH) {
            fail(WebPathError.TOO_LONG, "路径长度超过 $MAX_PATH_LENGTH")
        }
        if (encodedPath[0] != '/') fail(WebPathError.NOT_ABSOLUTE, "路径必须以 / 开头")
        if (encodedPath.length == 1) return ROOT

        val rawSegments = ArrayList<String>()
        var start = 1
        var index = 1
        while (index <= encodedPath.length) {
            if (index == encodedPath.length || encodedPath[index] == '/') {
                rawSegments += encodedPath.substring(start, index)
                start = index + 1
            }
            index++
        }
        // 只允许一个尾斜杠；第二个尾斜杠会留下空段并被拒绝。
        if (rawSegments.isNotEmpty() && rawSegments[rawSegments.size - 1].isEmpty()) {
            rawSegments.removeAt(rawSegments.size - 1)
        }
        if (rawSegments.isEmpty()) fail(WebPathError.EMPTY_SEGMENT, "路径包含空段")
        if (rawSegments.size > MAX_SEGMENTS) {
            fail(WebPathError.TOO_MANY_SEGMENTS, "路径段数超过 $MAX_SEGMENTS")
        }

        val decoded = ArrayList<String>(rawSegments.size)
        for (raw in rawSegments) {
            if (raw.isEmpty()) fail(WebPathError.EMPTY_SEGMENT, "路径包含空段")
            decoded += decodeSegment(raw)
        }
        return NormalizedPath(decoded, "/" + decoded.joinToString("/"))
    }

    fun normalizeOrNull(encodedPath: String): NormalizedPath? = try {
        normalize(encodedPath)
    } catch (error: WebPathException) {
        null
    }

    /**
     * 校验已经是原始文本（未转义）的声明片段：拒绝孤立代理项，其余 Unicode 保持可用。
     *
     * 路由声明和 jar 资源根都不是请求路径，不经过 [normalize]，因此必须共用这里的检查，
     * 否则会登记出所有请求路径都拒绝、永远无法命中的条目。
     */
    fun requireWellFormedUnicode(value: String) {
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                Character.isHighSurrogate(char) -> {
                    if (index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])) {
                        fail(WebPathError.INVALID_UTF8, "包含孤立代理项")
                    }
                    index += 2
                }

                Character.isLowSurrogate(char) -> fail(WebPathError.INVALID_UTF8, "包含孤立代理项")
                else -> index++
            }
        }
    }

    private fun decodeSegment(raw: String): String {
        val bytes = ByteArrayOutputStream(raw.length)
        var index = 0
        while (index < raw.length) {
            val char = raw[index]
            when {
                char == '%' -> {
                    if (index + 2 >= raw.length) {
                        fail(WebPathError.INVALID_PERCENT_ESCAPE, "百分号转义不完整")
                    }
                    val high = hexValue(raw[index + 1])
                    val low = hexValue(raw[index + 2])
                    if (high < 0 || low < 0) fail(WebPathError.INVALID_PERCENT_ESCAPE, "百分号转义不是十六进制")
                    bytes.write((high shl 4) or low)
                    index += 3
                }

                char == '\\' -> fail(WebPathError.BACKSLASH, "路径不能包含反斜线")
                char == '?' -> fail(WebPathError.QUERY_IN_PATH, "路径不能包含查询串")
                char == '#' -> fail(WebPathError.ILLEGAL_CHARACTER, "路径不能包含片段标识")
                Character.isISOControl(char) -> fail(WebPathError.CONTROL_CHARACTER, "路径不能包含控制字符")
                char == ' ' -> fail(WebPathError.ILLEGAL_CHARACTER, "路径不能包含原始空格")
                char.code < 0x80 -> {
                    bytes.write(char.code)
                    index++
                }

                else -> {
                    val codePoint: Int
                    if (Character.isHighSurrogate(char)) {
                        if (index + 1 >= raw.length || !Character.isLowSurrogate(raw[index + 1])) {
                            fail(WebPathError.INVALID_UTF8, "路径包含孤立代理项")
                        }
                        codePoint = Character.toCodePoint(char, raw[index + 1])
                        index += 2
                    } else if (Character.isLowSurrogate(char)) {
                        fail(WebPathError.INVALID_UTF8, "路径包含孤立代理项")
                    } else {
                        codePoint = char.code
                        index++
                    }
                    writeCodePoint(bytes, codePoint)
                }
            }
        }
        val decoded = decodeUtf8(bytes.toByteArray())
        validateDecodedSegment(decoded)
        return decoded
    }

    private fun decodeUtf8(bytes: ByteArray): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (error: CharacterCodingException) {
            fail(WebPathError.INVALID_UTF8, "路径包含非法 UTF-8 字节")
        }
    }

    private fun hexValue(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> -1
    }

    private fun validateDecodedSegment(value: String) {
        if (value.isEmpty()) fail(WebPathError.EMPTY_SEGMENT, "路径包含空段")
        if (value == "." || value == "..") fail(WebPathError.DOT_SEGMENT, "路径不能包含点段")
        for (char in value) {
            when {
                char == '/' -> fail(WebPathError.ENCODED_SEPARATOR, "路径段不能包含编码后的斜杠")
                char == '\\' -> fail(WebPathError.BACKSLASH, "路径段不能包含编码后的反斜线")
                char == '%' -> fail(WebPathError.AMBIGUOUS_ENCODING, "路径段不能包含编码后的百分号")
                char == '?' || char == '#' -> fail(WebPathError.ILLEGAL_CHARACTER, "路径段包含保留字符")
                Character.isISOControl(char) -> fail(WebPathError.CONTROL_CHARACTER, "路径段包含控制字符")
                else -> Unit
            }
        }
    }

    private fun writeCodePoint(target: ByteArrayOutputStream, codePoint: Int) {
        when {
            codePoint < 0x80 -> target.write(codePoint)
            codePoint < 0x800 -> {
                target.write(0xC0 or (codePoint shr 6))
                target.write(0x80 or (codePoint and 0x3F))
            }

            codePoint < 0x10000 -> {
                target.write(0xE0 or (codePoint shr 12))
                target.write(0x80 or ((codePoint shr 6) and 0x3F))
                target.write(0x80 or (codePoint and 0x3F))
            }

            else -> {
                target.write(0xF0 or (codePoint shr 18))
                target.write(0x80 or ((codePoint shr 12) and 0x3F))
                target.write(0x80 or ((codePoint shr 6) and 0x3F))
                target.write(0x80 or (codePoint and 0x3F))
            }
        }
    }

    private fun fail(reason: WebPathError, message: String): Nothing = throw WebPathException(reason, message)
}
