package tserver.headless.official115

import java.io.ByteArrayInputStream
import java.io.DataInputStream

/** Preserves packet140 input before the official sanitizer; never bypasses that sanitizer or invokes plugins. */
internal object Official115RawChatCapture {
    data class Value(val text: String?,val complete: Boolean)
    private data class Captured(val connection: Any,val value: Value)
    private val current=ThreadLocal<Captured>()
    fun clear()=current.remove()
    fun capture(connection: Any,payload: ByteArray) {
        val value=try {
            require(payload.size in 3..10_000)
            DataInputStream(ByteArrayInputStream(payload)).use { input ->
                val text=input.readUTF();input.readByte();require(input.available()==0)
                if(text.length<=1024) Value(text,true) else Value("",false)
            }
        } catch (_: Exception) { Value("",false) }
        current.set(Captured(connection,value))
    }
    fun take(connection: Any?,sanitized: String?): Value {
        val value=current.get();current.remove()
        return if(value!=null && value.connection===connection) value.value else Value(sanitized,true)
    }
}
