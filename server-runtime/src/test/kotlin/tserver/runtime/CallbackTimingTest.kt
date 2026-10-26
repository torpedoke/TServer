package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

class CallbackTimingTest {
    @Test
    fun `slow failures preserve the original exception and warnings are bounded across clock rollover`() {
        val records = mutableListOf<LogRecord>()
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) { records += record }
                override fun flush() {}
                override fun close() {}
            })
        }
        var clock = Long.MAX_VALUE - 10
        val timing = CallbackTiming(logger, { clock }, thresholdNanos = 5, warningIntervalNanos = 30)
        val original = AssertionError("original")
        assertSame(original, assertThrows(AssertionError::class.java) {
            timing.measure("first") { clock += 20; throw original }
        })
        assertEquals(7, timing.measure("second") { clock += 6; 7 })
        assertEquals(1, records.size)
        timing.measure("third") { clock += 30 }
        assertEquals(2, records.size)
        assertTrue(records.first().message.contains("first"))
    }
}
