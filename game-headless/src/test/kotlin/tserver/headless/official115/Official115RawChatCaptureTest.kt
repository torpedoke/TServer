package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class Official115RawChatCaptureTest {
    private fun packet(text: String)=ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { it.writeUTF(text);it.writeByte(0) } }.toByteArray()
    @Test fun rawTabsAndWhitespaceCannotTurnIntoAConfirmationAfterOfficialSanitizing() {
        val connection=Any()
        for(raw in listOf(".y\t",".y "," ","", ".是\r", ".y")) {
            Official115RawChatCapture.capture(connection,packet(raw))
            val value=Official115RawChatCapture.take(connection,raw.trim())
            assertEquals(raw,value.text);assertTrue(value.complete)
            assertEquals("fallback",Official115RawChatCapture.take(connection,"fallback").text)
        }
    }
    @Test fun connectionMismatchMalformedAndOversizedPacketsCannotSupplyTrustedRawText() {
        val connection=Any();Official115RawChatCapture.capture(connection,packet(".y"))
        assertEquals("other",Official115RawChatCapture.take(Any(),"other").text)
        Official115RawChatCapture.capture(connection,byteArrayOf(1));assertFalse(Official115RawChatCapture.take(connection,".y").complete)
        Official115RawChatCapture.capture(connection,packet("x".repeat(1025)));assertFalse(Official115RawChatCapture.take(connection,".y").complete)
    }
}
