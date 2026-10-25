package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Official115ListenPortsTest {
    @Test
    fun `default stays the official 5123 and range is strictly enforced`() {
        assertEquals(5123, Official115ListenPorts.DEFAULT)
        listOf(1, 5123, 5124, 65535).forEach(Official115ListenPorts::requireValid)
        listOf(0, -1, 65536, Int.MIN_VALUE, Int.MAX_VALUE).forEach { port ->
            assertThrows(IllegalArgumentException::class.java) { Official115ListenPorts.requireValid(port) }
        }
    }

    @Test
    fun `tcp and udp must both report the configured port`() {
        assertTrue(Official115ListenPorts.allMatch(6010, 6010, 6010))
        // 任一协议落在别的端口（例如 dev 占用的 5123）都不算绑定成功。
        assertFalse(Official115ListenPorts.allMatch(6010, 6010, 5123))
        assertFalse(Official115ListenPorts.allMatch(6010, 5123, 6010))
        assertFalse(Official115ListenPorts.allMatch(6010, -1, 6010))
    }
}
