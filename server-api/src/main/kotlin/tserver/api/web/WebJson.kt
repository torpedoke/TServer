package tserver.api.web

import java.math.BigDecimal
import java.util.Collections

/** 框架无关的 JSON 值；编码、解析与大小限制由 Web 实现负责，不反射插件 DTO。 */
sealed interface WebJson {
    class Object(fields: Map<kotlin.String, WebJson>) : WebJson {
        val fields: Map<kotlin.String, WebJson> = Collections.unmodifiableMap(LinkedHashMap(fields))
    }

    class Array(values: List<WebJson>) : WebJson {
        val values: List<WebJson> = Collections.unmodifiableList(ArrayList(values))
    }

    data class String(val value: kotlin.String) : WebJson
    data class Number(val value: BigDecimal) : WebJson
    data class Boolean(val value: kotlin.Boolean) : WebJson
    data object Null : WebJson
}
