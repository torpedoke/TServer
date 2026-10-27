package tserver.runtime.io

import tserver.api.io.IoValue
import java.nio.charset.StandardCharsets.UTF_8

internal class IoValueLimit : IllegalArgumentException()
/** 整体拒绝，不截断；拒绝非法 UTF-16、非有限数、过深值与超大结果。 */
internal object IoValues {
    fun copy(value: IoValue, maxBytes: Int): IoValue {
        var bytes = 0L
        var elements = 0
        fun text(value: String): String {
            if (value.length.toLong() + bytes > maxBytes) throw IoValueLimit()
            if (!UTF_8.newEncoder().canEncode(value)) throw IoValueLimit()
            bytes += value.toByteArray(UTF_8).size
            if (bytes > maxBytes) throw IoValueLimit()
            return value
        }
        fun visit(value: IoValue, depth: Int): IoValue {
            if (depth > 16 || ++elements > 4096) throw IoValueLimit()
            bytes += 8
            if (bytes > maxBytes) throw IoValueLimit()
            return when (value) {
                IoValue.Null -> value
                is IoValue.Bool -> value
                is IoValue.Number -> value.also { if (!it.value.isFinite()) throw IoValueLimit() }
                is IoValue.Text -> IoValue.Text(text(value.value))
                is IoValue.Bytes -> {
                    if (value.size.toLong() + bytes > maxBytes) throw IoValueLimit()
                    val data = value.value
                    bytes += data.size
                    if (bytes > maxBytes) throw IoValueLimit()
                    IoValue.Bytes(data)
                }
                is IoValue.Array -> {
                    if (value.values.size + elements > 4096) throw IoValueLimit()
                    IoValue.Array(value.values.map { visit(it, depth + 1) })
                }
                is IoValue.Record -> {
                    if (value.values.size + elements > 4096) throw IoValueLimit()
                    IoValue.Record(value.values.mapKeys { text(it.key) }.mapValues { visit(it.value, depth + 1) })
                }
            }
        }
        return visit(value, 0)
    }
}
