package tserver.web.transport

import tserver.api.web.WebInputException
import tserver.api.web.WebInputFailure
import tserver.web.registry.WebOwnerLease
import java.io.ByteArrayOutputStream
import java.io.Writer
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 传输层内部错误：只携带公开状态码与固定错误码，不携带插件异常文本或堆栈。
 * 该类型不进入插件 API，插件无法用构造它来伪造宿主状态码。
 */
internal class TransportError(
    val status: Int,
    val code: String,
    cause: Throwable? = null,
    val allow: String? = null,
) : RuntimeException(code, cause)

/** 请求正文超过宿主预算；映射 413，而不是把整个正文读完再判断。 */
internal class WebPayloadTooLargeException(message: String) : RuntimeException(message)

/** 客户端已断开或请求已超时；不再尝试写响应。 */
internal class WebClientAbortException : RuntimeException()

/**
 * 资源提供方明确表示暂时不可用（区别于“资源不存在”或读取失败）。
 *
 * 资源实现方可以抛它让传输层返回 503；返回 null 仍表示 404，IO 失败仍表示 500。
 * 这是同包辅助类型，只给 launcher/资源实现使用，不进入插件公共 API。
 */
class WebAssetUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** 严格 UTF-8：非法字节序列不会被替换成 U+FFFD。 */
internal object StrictUtf8 {
    fun decode(bytes: ByteArray): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (error: CharacterCodingException) {
            throw WebInputException(WebInputFailure.INVALID_UTF8)
        }
    }

    /** 拒绝孤立代理项：这类字符串无法编码成合法 UTF-8。 */
    fun requireWellFormed(value: String, failure: WebInputFailure = WebInputFailure.INVALID_JSON) {
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                Character.isHighSurrogate(char) -> {
                    if (index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])) {
                        throw WebInputException(failure)
                    }
                    index += 2
                }

                Character.isLowSurrogate(char) -> throw WebInputException(failure)
                else -> index++
            }
        }
    }
}

/**
 * 查询串解码：`+` 按表单规则解释为空格，百分号转义严格解码为 UTF-8。
 * 任何不完整转义或非法 UTF-8 都抛 [IllegalArgumentException]，由传输层映射 400。
 */
internal object FormEncoding {
    fun decodeComponent(raw: String): String {
        val needsDecoding = raw.indexOf('%') >= 0 || raw.indexOf('+') >= 0
        if (!needsDecoding) return raw
        val bytes = ByteArrayOutputStream(raw.length)
        var index = 0
        while (index < raw.length) {
            val char = raw[index]
            when {
                char == '+' -> {
                    bytes.write(' '.code)
                    index++
                }

                char == '%' -> {
                    if (index + 2 >= raw.length) throw IllegalArgumentException("百分号转义不完整")
                    val high = hexValue(raw[index + 1])
                    val low = hexValue(raw[index + 2])
                    if (high < 0 || low < 0) throw IllegalArgumentException("百分号转义非法")
                    bytes.write((high shl 4) or low)
                    index += 3
                }

                char.code < 0x80 -> {
                    bytes.write(char.code)
                    index++
                }

                else -> {
                    val codePoint: Int
                    if (Character.isHighSurrogate(char)) {
                        if (index + 1 >= raw.length || !Character.isLowSurrogate(raw[index + 1])) {
                            throw IllegalArgumentException("孤立代理项")
                        }
                        codePoint = Character.toCodePoint(char, raw[index + 1])
                        index += 2
                    } else if (Character.isLowSurrogate(char)) {
                        throw IllegalArgumentException("孤立代理项")
                    } else {
                        codePoint = char.code
                        index++
                    }
                    writeCodePoint(bytes, codePoint)
                }
            }
        }
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (error: CharacterCodingException) {
            throw IllegalArgumentException("查询串不是合法 UTF-8", error)
        }
    }

    private fun hexValue(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> -1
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
}

/**
 * 同源判断。默认不开放跨域，也不反射 Origin。
 *
 * 目标主机来自**实际监听地址**，不是客户端可任意伪造的 Host 头：即使请求同时带上
 * `Origin: http://evil.example:<port>` 和 `Host: evil.example:<port>`，只要 evil.example
 * 不是本机监听目标就拒绝。loopback 监听额外允许 `localhost` 别名。
 *
 * 本批只接受明文 `http`；反向代理的外部域名允许列表留到后续有类型配置，
 * 现在不能靠任意 Host 头扩大同源范围。这里不做 DNS 解析。
 */
internal class OriginPolicy private constructor(
    private val allowedHosts: Set<String>,
    private val port: Int,
) {
    fun isSameOrigin(origin: String): Boolean {
        val parsed = parseOrigin(origin) ?: return false
        if (parsed.scheme != "http") return false
        if (parsed.port != port) return false
        return allowedHosts.contains(normalizeHost(parsed.host))
    }

    private class ParsedOrigin(val scheme: String, val host: String, val port: Int)

    private fun parseOrigin(origin: String): ParsedOrigin? {
        val raw = origin.trim()
        if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) return null
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = raw.substring(0, schemeEnd).lowercase(Locale.ROOT)
        val authorityText = raw.substring(schemeEnd + 3)
        if (authorityText.isEmpty()) return null
        // Origin 只能是 scheme://host[:port]，带路径、查询或片段的都不是合法 Origin。
        if (authorityText.any { it == '/' || it == '?' || it == '#' }) return null

        val host: String
        val port: Int?
        if (authorityText.startsWith("[")) {
            val end = authorityText.indexOf(']')
            if (end < 0) return null
            host = authorityText.substring(1, end)
            val rest = authorityText.substring(end + 1)
            port = when {
                rest.isEmpty() -> null
                !rest.startsWith(":") || rest.length == 1 -> return null
                else -> rest.substring(1).toIntOrNull() ?: return null
            }
        } else {
            val colon = authorityText.lastIndexOf(':')
            if (colon >= 0) {
                if (authorityText.indexOf(':') != colon) return null
                host = authorityText.substring(0, colon)
                port = authorityText.substring(colon + 1).toIntOrNull() ?: return null
            } else {
                host = authorityText
                port = null
            }
        }
        if (host.isEmpty()) return null
        if (host.any { it.isWhitespace() || Character.isISOControl(it) || it == '@' || it == '/' || it == '\\' }) {
            return null
        }
        val effectivePort = port ?: if (scheme == "https") 443 else 80
        if (effectivePort !in 1..65535) return null
        return ParsedOrigin(scheme, host, effectivePort)
    }

    companion object {
        fun forAddress(address: InetSocketAddress): OriginPolicy {
            val hosts = LinkedHashSet<String>()
            val local: InetAddress = address.address
            val wildcard = local.isAnyLocalAddress
            if (!wildcard) hosts += normalizeHost(local.hostAddress)
            if (wildcard) localInterfaceHosts().forEach { hosts += it }
            if (wildcard || local.isLoopbackAddress) {
                hosts += "localhost"
                hosts += "127.0.0.1"
                hosts += "::1"
                hosts += "0:0:0:0:0:0:0:1"
            }
            return OriginPolicy(Collections.unmodifiableSet(hosts), address.port)
        }

        private fun normalizeHost(value: String): String {
            var host = value.trim().lowercase(Locale.ROOT)
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length - 1)
            return host
        }

        /** 只枚举本机接口的字面地址，不做 DNS 解析；失败时退化为空集合。 */
        private fun localInterfaceHosts(): Set<String> {
            val hosts = LinkedHashSet<String>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return hosts
                for (networkInterface in Collections.list(interfaces)) {
                    if (!networkInterface.isUp) continue
                    for (inetAddress in Collections.list(networkInterface.inetAddresses)) {
                        hosts += normalizeHost(inetAddress.hostAddress)
                    }
                }
            } catch (_: SocketException) {
                // 枚举失败时不扩大允许范围。
            }
            return hosts
        }
    }
}

/** 媒体类型解析与校验；宿主自己决定响应的 Content-Type，插件的值只做校验。 */
internal object MediaTypes {
    const val JSON = "application/json; charset=utf-8"
    const val TEXT = "text/plain; charset=utf-8"

    private const val MAX_LENGTH = 256
    private val TOKEN_CHARS: Set<Char> = "!#$%&'*+-.^_`|~".toSet() + ('a'..'z') + ('A'..'Z') + ('0'..'9')

    /** 缺省 Content-Type 时按调用方请求的语义解析；显式给出时必须是 JSON 且 charset 为 UTF-8。 */
    fun isJson(value: String?): Boolean {
        if (value == null) return true
        val parsed = parse(value) ?: return false
        if (parsed.type != "application/json" && !parsed.type.endsWith("+json")) return false
        val charset = parsed.parameters["charset"]
        return charset == null || charset.equals("utf-8", ignoreCase = true)
    }

    /** 静态资源响应的 Content-Type：必须是单个合法媒体类型，且不含控制字符。 */
    fun isValid(value: String): Boolean = parse(value) != null

    private class Parsed(val type: String, val parameters: Map<String, String>)

    private fun parse(value: String): Parsed? {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_LENGTH) return null
        if (trimmed.any { Character.isISOControl(it) }) return null
        val parts = trimmed.split(';')
        val type = parts[0].trim().lowercase(Locale.ROOT)
        if (!isToken(type, allowSlash = true)) return null
        val parameters = LinkedHashMap<String, String>()
        for (index in 1 until parts.size) {
            val part = parts[index].trim()
            if (part.isEmpty()) continue
            val equals = part.indexOf('=')
            if (equals <= 0) return null
            val name = part.substring(0, equals).trim().lowercase(Locale.ROOT)
            if (!isToken(name, allowSlash = false)) return null
            var parameterValue = part.substring(equals + 1).trim()
            if (parameterValue.length >= 2 && parameterValue.startsWith('"') && parameterValue.endsWith('"')) {
                parameterValue = parameterValue.substring(1, parameterValue.length - 1)
            }
            if (parameterValue.any { Character.isISOControl(it) || it == '"' }) return null
            parameters[name] = parameterValue
        }
        return Parsed(type, parameters)
    }

    private fun isToken(value: String, allowSlash: Boolean): Boolean {
        if (value.isEmpty()) return false
        if (!allowSlash) return value.all { it in TOKEN_CHARS }
        val slash = value.indexOf('/')
        if (slash <= 0 || slash == value.length - 1) return false
        if (value.indexOf('/', slash + 1) >= 0) return false
        return value.all { it in TOKEN_CHARS || it == '/' }
    }
}

/**
 * 每个插件租约的并发处理上限；超限由传输层映射 429，而不是无限排队。
 *
 * key 是 [WebOwnerLease] 的实例身份（`WebOwnerLease` 不重写 equals/hashCode），
 * 因此旧租约仍在途的请求不会占用重新启用后的新租约配额。
 *
 * 计数用 [ConcurrentHashMap.compute] 原子增减：不能先 decrement 再 remove，
 * 否则「释放者删除旧计数」与「新请求从旧计数递增」交错时会凭空多出配额。
 */
internal class OwnerLimiter(private val maxPerOwner: Int) {
    private val counts = ConcurrentHashMap<WebOwnerLease, Int>()

    init {
        require(maxPerOwner > 0) { "maxPerOwner 必须为正数" }
    }

    fun tryAcquire(owner: WebOwnerLease): Boolean {
        var acquired = false
        counts.compute(owner) { _, current ->
            val value = current ?: 0
            if (value >= maxPerOwner) {
                value
            } else {
                acquired = true
                value + 1
            }
        }
        return acquired
    }

    fun release(owner: WebOwnerLease) {
        counts.compute(owner) { _, current ->
            when {
                current == null -> null
                current <= 1 -> null
                else -> current - 1
            }
        }
    }

    /** 仅用于测试/诊断：当前仍有在途请求的租约数量。 */
    internal fun trackedOwners(): Int = counts.size
}

/**
 * 以 UTF-8 字节数为预算的 Writer；超限立即失败，不先构造完整字符串。
 *
 * Writer 的 [write] 调用边界不受控制，可能在代理对中间切开；这里按码点编码并暂存
 * 落单的高位代理项，保证 emoji 等增补平面字符不会变成两个 `?`。真正的孤立代理项
 * （不是切分造成）仍按编码失败处理。
 */
internal class BoundedUtf8Writer(private val maxBytes: Int) : Writer() {
    private val buffer = ByteArrayOutputStream(minOf(maxBytes, 8192))
    private var pendingHighSurrogate: Char? = null

    init {
        require(maxBytes > 0) { "maxBytes 必须为正数" }
    }

    override fun write(charBuffer: CharArray, offset: Int, length: Int) {
        if (length <= 0) return
        var index = offset
        val end = offset + length

        val pending = pendingHighSurrogate
        if (pending != null) {
            pendingHighSurrogate = null
            if (index < end && Character.isLowSurrogate(charBuffer[index])) {
                appendCodePoint(Character.toCodePoint(pending, charBuffer[index]))
                index++
            } else {
                throw WebResponseEncodingException("响应 JSON 含孤立代理项")
            }
        }

        while (index < end) {
            val char = charBuffer[index]
            when {
                Character.isHighSurrogate(char) -> {
                    if (index + 1 >= end) {
                        pendingHighSurrogate = char
                        index++
                    } else if (Character.isLowSurrogate(charBuffer[index + 1])) {
                        appendCodePoint(Character.toCodePoint(char, charBuffer[index + 1]))
                        index += 2
                    } else {
                        throw WebResponseEncodingException("响应 JSON 含孤立代理项")
                    }
                }

                Character.isLowSurrogate(char) -> throw WebResponseEncodingException("响应 JSON 含孤立代理项")
                else -> {
                    appendCodePoint(char.code)
                    index++
                }
            }
        }
    }

    override fun write(char: Int) {
        write(charArrayOf(char.toChar()), 0, 1)
    }

    override fun flush() {
        if (pendingHighSurrogate != null) throw WebResponseEncodingException("响应 JSON 含孤立代理项")
    }

    override fun close() {
        // 无外部资源
    }

    fun toByteArray(): ByteArray = buffer.toByteArray()

    private fun appendCodePoint(codePoint: Int) {
        when {
            codePoint < 0x80 -> appendByte(codePoint)
            codePoint < 0x800 -> {
                appendByte(0xC0 or (codePoint shr 6))
                appendByte(0x80 or (codePoint and 0x3F))
            }

            codePoint < 0x10000 -> {
                appendByte(0xE0 or (codePoint shr 12))
                appendByte(0x80 or ((codePoint shr 6) and 0x3F))
                appendByte(0x80 or (codePoint and 0x3F))
            }

            else -> {
                appendByte(0xF0 or (codePoint shr 18))
                appendByte(0x80 or ((codePoint shr 12) and 0x3F))
                appendByte(0x80 or ((codePoint shr 6) and 0x3F))
                appendByte(0x80 or (codePoint and 0x3F))
            }
        }
    }

    private fun appendByte(value: Int) {
        if (buffer.size().toLong() + 1 > maxBytes) {
            throw WebResponseEncodingException("响应正文超过 $maxBytes 字节")
        }
        buffer.write(value)
    }
}
