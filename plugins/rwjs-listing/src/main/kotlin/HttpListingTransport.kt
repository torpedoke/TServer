package tserver.plugins.extraction.listing

import java.math.BigDecimal
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.nio.ByteBuffer

internal class HttpListingTransport(private val config: ListingConfiguration) : ListingTransport {
    override fun heartbeat(): ListingOutcome {
        val room = URLEncoder.encode(config.roomId, Charsets.UTF_8).replace("+", "%20")
        var http: HttpURLConnection? = null
        return try {
            http = config.platform.resolve("/api/v1/rooms/$room/heartbeat").toURL().openConnection() as HttpURLConnection
            http.instanceFollowRedirects = false
            http.connectTimeout = 3000
            http.readTimeout = 5000
            http.requestMethod = "POST"
            http.doOutput = true
            http.setFixedLengthStreamingMode(2)
            http.setRequestProperty("X-App-Key", config.appKey)
            http.setRequestProperty("Authorization", "Bearer "+config.appSecret)
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("Cache-Control", "no-store")
            http.outputStream.use { it.write("{}".toByteArray(Charsets.US_ASCII)) }
            val status = http.responseCode
            if (status !in 200..299) {
                val retry = if (status == 429) http.getHeaderField("Retry-After")?.trim()?.takeIf {
                    it.isNotEmpty() && it.all { c -> c in '0'..'9' }
                }?.let { it.trimStart('0').ifEmpty { "0" }.toLongOrNull() ?: Long.MAX_VALUE } else null
                ListingOutcome.HttpStatus(status, retry)
            } else {
                val bytes = http.inputStream.use { it.readNBytes(65_537) }
                try {
                    require(bytes.size <= 65_536)
                    val root = StrictJson.parse(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()) as JsonObject
                    require((root.values["code"] as? JsonText)?.value == "ok")
                    val data = root.values["data"] as JsonObject
                    require(data.values.size <= 32)
                    val interval = (data.values["heartbeat_interval_seconds"] as? JsonNumber)?.value
                    ListingOutcome.Ok(interval?.takeIf { it >= BigDecimal.ONE && it <= BigDecimal.valueOf(120) && it.stripTrailingZeros().scale() <= 0 }?.toLong())
                } finally { bytes.fill(0) }
            }
        } catch (_: Exception) { ListingOutcome.Unavailable }
        finally { http?.disconnect() }
    }
}

private sealed interface JsonValue
private data class JsonText(val value: String) : JsonValue
private data class JsonBool(val value: Boolean) : JsonValue
private data class JsonNumber(val value: BigDecimal) : JsonValue
private data class JsonArray(val values: List<JsonValue>) : JsonValue
private data class JsonObject(val values: Map<String, JsonValue>) : JsonValue
private object JsonNull : JsonValue

/** Small strict RFC 8259 subset: duplicate keys, non-finite numbers and trailing input are rejected. */
private object StrictJson {
    fun parse(text: String): JsonValue = Reader(text).document()

    private class Reader(val text: String) {
        private var index = 0
        fun document(): JsonValue { space(); val result = value(0); space(); if (index != text.length) error("Trailing JSON"); return result }
        private fun value(depth: Int): JsonValue {
            if (depth > 16 || text.length > 65_536 || index >= text.length) error("Invalid JSON")
            return when (text[index]) {
                '"' -> JsonText(string())
                '{' -> objectValue(depth + 1)
                '[' -> array(depth + 1)
                't' -> literal("true", JsonBool(true))
                'f' -> literal("false", JsonBool(false))
                'n' -> literal("null", JsonNull)
                else -> number()
            }
        }
        private fun literal(word: String, result: JsonValue): JsonValue {
            if (!text.startsWith(word, index)) error("Invalid JSON literal")
            index += word.length; return result
        }
        private fun objectValue(depth: Int): JsonObject {
            index++; space(); val values = linkedMapOf<String, JsonValue>()
            if (take('}')) return JsonObject(values)
            while (true) {
                space()
                if (index >= text.length || text[index] != '"') error("Invalid JSON key")
                val key = string(); if (key in values) error("Duplicate JSON key")
                space(); if (!take(':')) error("Invalid JSON object"); space()
                values[key] = value(depth); space()
                if (take('}')) return JsonObject(values)
                if (!take(',')) error("Invalid JSON object")
            }
        }
        private fun array(depth: Int): JsonArray {
            index++; space(); val values = mutableListOf<JsonValue>()
            if (take(']')) return JsonArray(values)
            while (true) {
                space()
                values += value(depth); space()
                if (take(']')) return JsonArray(values)
                if (!take(',')) error("Invalid JSON array")
            }
        }
        private fun number(): JsonNumber {
            val start = index
            if (take('-') && index >= text.length) error("Invalid number")
            if (take('0')) { if (index < text.length && text[index] in '0'..'9') error("Leading zero") }
            else { if (!take('1'..'9')) error("Invalid number"); while (index < text.length && text[index] in '0'..'9') index++ }
            if (take('.')) { if (!digit()) error("Invalid fraction"); while (digit()) Unit }
            if (take('e') || take('E')) { if (!take('+') && !take('-')) Unit; if (!digit()) error("Invalid exponent"); while (digit()) Unit }
            val number = BigDecimal(text.substring(start, index))
            require(number.toDouble().isFinite())
            return JsonNumber(number)
        }
        private fun string(): String {
            index++; val result = StringBuilder()
            while (index < text.length) {
                val char = text[index++]
                when {
                    char == '"' -> return result.toString()
                    char == '\\' -> if (index >= text.length) error("Invalid escape") else when (val escaped = text[index++]) {
                        '"', '\\', '/' -> result.append(escaped)
                        'b' -> result.append('\b'); 'f' -> result.append('\u000C'); 'n' -> result.append('\n'); 'r' -> result.append('\r'); 't' -> result.append('\t')
                        'u' -> {
                            val end = index + 4
                            if (end > text.length) error("Invalid unicode")
                            val hex = text.substring(index, end)
                            if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) error("Invalid unicode")
                            result.append(hex.toInt(16).toChar()); index = end
                        }
                        else -> error("Invalid escape")
                    }
                    char < ' ' -> error("Control character")
                    else -> result.append(char)
                }
            }
            error("Unterminated string")
        }
        private fun space() { while (index < text.length && text[index] in " \n\r\t") index++ }
        private fun take(char: Char): Boolean { if (index < text.length && text[index] == char) { index++; return true }; return false }
        private fun take(range: CharRange): Boolean { if (index < text.length && text[index] in range) { index++; return true }; return false }
        private fun digit(): Boolean = take('0'..'9')
    }
}
