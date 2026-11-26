package tserver.plugins.extraction.identity

import tserver.api.io.IoValue

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.net.HttpURLConnection
import java.net.URLEncoder

/** Platform boundary. Implementations are blocking and run only inside host PluginIo work. */
interface IdentityTransport {
    fun create(room: String, connection: String, nonce: String): PlatformResponse
    fun consume(challenge: String, ticket: String): PlatformResponse
    fun revoke(room: String, connection: String)
    fun heartbeat(available: Boolean, players: Int, expansionSha256: String?): PlatformResponse
    fun publish(room: String, revision: Long, members: List<PlatformMember>)
    fun close() {}
}

data class PlatformMember(val connectionId: String, val slot: Int, val name: String)
data class PlatformResponse(val data: Map<String, IoValue>)

class HttpIdentityTransport(private val config: IdentityConfiguration) : IdentityTransport {
    override fun create(room: String, connection: String, nonce: String) = request("POST", "/api/v1/identity/challenges", JsonObject(buildMap {
        put("room_instance_id", JsonText(room)); put("connection_id", JsonText(connection)); put("client_nonce", JsonText(nonce)) }))

    override fun consume(challenge: String, ticket: String) = request("POST", "/api/v1/identity/consume",
        JsonObject(mapOf("challenge_id" to JsonText(challenge), "ticket" to JsonText(ticket))))

    override fun revoke(room: String, connection: String) {
        request("DELETE", "/api/v1/identity/connections/${encoded(connection)}?room_instance_id=${encoded(room)}", null)
    }

    override fun heartbeat(available: Boolean, players: Int, expansionSha256: String?) = request("POST",
        "/api/v1/games/${config.gameAppId}/servers/${encoded(config.serverId)}/heartbeat",
        JsonObject(buildMap {
            put("available", JsonBool(available))
            put("current_players", JsonNumber(BigDecimal.valueOf(players.toLong())))
            // Only an actually observed digest is reported; anything else omits the field.
            if (expansionSha256 != null && expansionSha256.matches(Regex("[0-9a-f]{64}"))) {
                put("loaded_expansion_sha256", JsonText(expansionSha256))
            }
        }))

    override fun publish(room: String, revision: Long, members: List<PlatformMember>) {
        request("PUT", "/api/v1/identity/rooms/${encoded(room)}/members", JsonObject(mapOf(
            "revision" to JsonNumber(BigDecimal.valueOf(revision)),
            "members" to JsonArray(members.map { JsonObject(mapOf(
                "connection_id" to JsonText(it.connectionId), "slot" to JsonNumber(BigDecimal.valueOf(it.slot.toLong())), "name" to JsonText(it.name))) }),
        )))
    }

    private fun request(method: String, path: String, values: JsonValue?): PlatformResponse {
        val body = values?.let { StrictJson.encode(it).toByteArray(Charsets.UTF_8) }
        var connection: HttpURLConnection? = null
        try {
            connection = config.platform.resolve(path).toURL().openConnection() as HttpURLConnection
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 3000
            connection.readTimeout = 5000
            connection.doOutput = values != null
            connection.setRequestProperty("X-Identity-Server", config.serverId)
            connection.setRequestProperty("X-Identity-Secret", config.serverSecret)
            connection.setRequestProperty("X-Game-App-Id", config.gameAppId)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Cache-Control", "no-store")
            if (body != null) connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status !in 200..299) error("Identity platform rejected request")
            val bytes = connection.inputStream.use { it.readNBytes(65_537) }
            return try {
                require(bytes.size <= 65_536) { "Identity response too large" }
                val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                val root = StrictJson.parse(text) as? JsonObject ?: error("Invalid identity envelope")
                if ((root.values["code"] as? JsonText)?.value != "ok") error("Identity platform returned non-ok")
                val data = root.values["data"] as? JsonObject ?: error("Identity response data missing")
                if (data.values.size > 32) error("Identity response fields too large")
                PlatformResponse(data.values.mapValues { convert(it.value) })
            } finally { bytes.fill(0) }
        } finally {
            body?.fill(0)
            connection?.disconnect()
        }
    }

    private fun convert(value: JsonValue): IoValue = when (value) {
        is JsonText -> IoValue.Text(value.value)
        is JsonBool -> IoValue.Bool(value.value)
        is JsonNumber -> { val number = value.value.toDouble(); if (!number.isFinite()) error("Invalid identity number"); IoValue.Number(number) }
        is JsonArray -> IoValue.Array(value.values.map(::convert))
        is JsonObject -> IoValue.Record(value.values.mapValues { convert(it.value) })
        JsonNull -> IoValue.Null
    }
    private fun encoded(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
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
    fun encode(value: JsonValue): String = when (value) {
        JsonNull -> "null"
        is JsonText -> buildString { quote(value.value) }
        is JsonBool -> value.value.toString()
        is JsonNumber -> value.value.toPlainString()
        is JsonArray -> value.values.joinToString(",", "[", "]") { encode(it) }
        is JsonObject -> value.values.entries.joinToString(",", "{", "}") { (key, item) -> buildString { quote(key); append(':'); append(encode(item)) } }
    }
    fun parse(text: String): JsonValue = Reader(text).document()

    private fun StringBuilder.quote(value: String) {
        append('"')
        value.forEach { char -> when (char) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
            else -> if (char < ' ') append("\\u%04x".format(char.code)) else append(char)
        } }
        append('"')
    }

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
            return JsonNumber(BigDecimal(text.substring(start, index)))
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
