package tserver.web.transport

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import tserver.api.web.WebInputException
import tserver.api.web.WebInputFailure
import tserver.api.web.WebJson
import java.io.IOException
import java.io.StringReader
import java.math.BigDecimal

/**
 * 响应正文无法在宿主预算内编码。只用于 500 映射，不向客户端暴露细节。
 */
class WebResponseEncodingException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * [WebJson] 的流式编解码，不反射插件 DTO。
 *
 * 解析：
 * - 先按严格 UTF-8 解码，非法字节序列直接 [WebInputFailure.INVALID_UTF8]。
 * - Gson [Strictness.STRICT]：拒绝单引号、未加引号的键、尾逗号、NaN/Infinity、前导零等宽松语法。
 * - 宿主自己再拒绝重复键、尾随内容、孤立代理项、超深/超节点和超大数字指数。
 *
 * 编码：
 * - 以 UTF-8 字节数为预算，超限即失败，不先构造完整字符串。
 * - 数字直接用 [BigDecimal.toString]，避免 [BigDecimal.toPlainString] 在大指数下膨胀。
 */
class WebJsonCodec(
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
    val maxNodes: Int = DEFAULT_MAX_NODES,
) {
    init {
        require(maxDepth in 1..128) { "maxDepth 必须在 1..128" }
        require(maxNodes > 0) { "maxNodes 必须为正数" }
    }

    /** @throws WebInputException INVALID_JSON / INVALID_UTF8 */
    fun parse(bytes: ByteArray): WebJson {
        val text = StrictUtf8.decode(bytes)
        val reader = JsonReader(StringReader(text))
        reader.setStrictness(Strictness.STRICT)
        // 让 Gson 也有一层容器深度保护；宿主自己的 maxDepth 会先触发。
        reader.setNestingLimit(maxDepth + 1)
        return try {
            if (reader.peek() == JsonToken.END_DOCUMENT) throw invalidJson("正文为空")
            val value = readValue(reader, 1, NodeBudget(maxNodes))
            if (reader.peek() != JsonToken.END_DOCUMENT) throw invalidJson("存在尾随内容")
            value
        } catch (error: WebInputException) {
            throw error
        } catch (error: IOException) {
            throw invalidJson("JSON 格式非法", error)
        } catch (error: IllegalStateException) {
            throw invalidJson("JSON 结构非法", error)
        } catch (error: NumberFormatException) {
            throw invalidJson("JSON 数字非法", error)
        }
    }

    /** @throws WebResponseEncodingException 超出字节、深度、节点或数字预算 */
    fun encode(value: WebJson, maxBytes: Int): ByteArray {
        require(maxBytes > 0) { "maxBytes 必须为正数" }
        val sink = BoundedUtf8Writer(maxBytes)
        val writer = JsonWriter(sink)
        writer.setStrictness(Strictness.STRICT)
        writer.setSerializeNulls(true)
        try {
            writeValue(writer, value, 1, NodeBudget(maxNodes))
            writer.flush()
        } catch (error: WebResponseEncodingException) {
            throw error
        } catch (error: IOException) {
            throw WebResponseEncodingException("响应 JSON 编码失败", error)
        } catch (error: IllegalStateException) {
            throw WebResponseEncodingException("响应 JSON 结构非法", error)
        } catch (error: IllegalArgumentException) {
            throw WebResponseEncodingException("响应 JSON 值非法", error)
        }
        return sink.toByteArray()
    }

    private fun readValue(reader: JsonReader, depth: Int, budget: NodeBudget): WebJson {
        if (depth > maxDepth) throw invalidJson("JSON 深度超过 $maxDepth")
        budget.consume()
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                val fields = LinkedHashMap<String, WebJson>()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    StrictUtf8.requireWellFormed(name)
                    if (fields.containsKey(name)) throw invalidJson("重复的对象键")
                    fields[name] = readValue(reader, depth + 1, budget)
                }
                reader.endObject()
                WebJson.Object(fields)
            }

            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                val values = ArrayList<WebJson>()
                while (reader.hasNext()) values += readValue(reader, depth + 1, budget)
                reader.endArray()
                WebJson.Array(values)
            }

            JsonToken.STRING -> {
                val text = reader.nextString()
                StrictUtf8.requireWellFormed(text)
                WebJson.String(text)
            }

            JsonToken.NUMBER -> WebJson.Number(parseNumber(reader.nextString()))
            JsonToken.BOOLEAN -> WebJson.Boolean(reader.nextBoolean())
            JsonToken.NULL -> {
                reader.nextNull()
                WebJson.Null
            }

            else -> throw invalidJson("不支持的 JSON 标记")
        }
    }

    private fun writeValue(writer: JsonWriter, value: WebJson, depth: Int, budget: NodeBudget) {
        if (depth > maxDepth) throw WebResponseEncodingException("响应 JSON 深度超过 $maxDepth")
        budget.consumeResponse()
        when (value) {
            is WebJson.Object -> {
                writer.beginObject()
                for ((name, child) in value.fields) {
                    requireEncodable(name)
                    writer.name(name)
                    writeValue(writer, child, depth + 1, budget)
                }
                writer.endObject()
            }

            is WebJson.Array -> {
                writer.beginArray()
                for (child in value.values) writeValue(writer, child, depth + 1, budget)
                writer.endArray()
            }

            is WebJson.String -> {
                requireEncodable(value.value)
                writer.value(value.value)
            }

            // 显式用 BigDecimal.toString()：大指数保持科学计数法，绝不调用 toPlainString 展开。
            is WebJson.Number -> writer.jsonValue(checkedNumber(value.value).toString())
            is WebJson.Boolean -> writer.value(value.value)
            WebJson.Null -> writer.nullValue()
        }
    }

    private fun parseNumber(literal: String): BigDecimal {
        if (literal.length > MAX_NUMBER_CHARACTERS) throw invalidJson("JSON 数字过长")
        val value = try {
            BigDecimal(literal)
        } catch (error: NumberFormatException) {
            throw invalidJson("JSON 数字非法", error)
        }
        if (value.precision() > MAX_NUMBER_DIGITS) throw invalidJson("JSON 数字精度超过上限")
        val scale = value.scale()
        if (scale > MAX_NUMBER_SCALE || scale < -MAX_NUMBER_SCALE) {
            throw invalidJson("JSON 数字指数超过上限")
        }
        return value
    }

    private fun checkedNumber(value: BigDecimal): BigDecimal {
        if (value.precision() > MAX_NUMBER_DIGITS) {
            throw WebResponseEncodingException("响应 JSON 数字精度超过上限")
        }
        val scale = value.scale()
        if (scale > MAX_NUMBER_SCALE || scale < -MAX_NUMBER_SCALE) {
            throw WebResponseEncodingException("响应 JSON 数字指数超过上限")
        }
        return value
    }

    /**
     * 编码方向的孤立代理项是**宿主/插件产生的坏响应**，不是客户端输入错误：
     * 必须转成 [WebResponseEncodingException]（映射 500），不能误报 400。
     */
    private fun requireEncodable(value: String) {
        try {
            StrictUtf8.requireWellFormed(value, WebInputFailure.INVALID_JSON)
        } catch (error: WebInputException) {
            throw WebResponseEncodingException("响应 JSON 含孤立代理项", error)
        }
    }

    private fun invalidJson(message: String, cause: Throwable? = null): WebInputException {
        val exception = WebInputException(WebInputFailure.INVALID_JSON)
        if (cause != null) exception.initCause(cause)
        return exception
    }

    private class NodeBudget(private val limit: Int) {
        private var used = 0

        fun consume() {
            used++
            if (used > limit) throw WebInputException(WebInputFailure.INVALID_JSON)
        }

        fun consumeResponse() {
            used++
            if (used > limit) throw WebResponseEncodingException("响应 JSON 节点数超过 $limit")
        }
    }

    companion object {
        const val DEFAULT_MAX_DEPTH = 32
        const val DEFAULT_MAX_NODES = 10_000

        private const val MAX_NUMBER_CHARACTERS = 2048
        private const val MAX_NUMBER_DIGITS = 1024
        private const val MAX_NUMBER_SCALE = 1024
    }
}
