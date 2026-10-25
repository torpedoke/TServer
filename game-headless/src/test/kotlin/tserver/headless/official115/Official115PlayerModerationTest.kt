package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException

internal class ModerationFixtureConnection(
    private val events: MutableList<String>,
    private val failDisconnect: Boolean = false,
) {
    fun a(reason: String) {
        events += "111:$reason"
        if (failDisconnect) throw IllegalStateException("disconnect failed")
    }

    @Suppress("unused")
    fun a(first: Boolean, second: Boolean, reason: String) {
        events += "boolean-overload:$first:$second:$reason"
    }
}

internal class ModerationFixtureNetwork(
    private val events: MutableList<String>,
    private val failSend: Boolean = false,
) {
    fun a(connection: ModerationFixtureConnection, reason: String) {
        events += "150:$reason"
        if (failSend) throw IllegalStateException("send failed")
    }
}

class Official115PlayerModerationTest {
    @Test
    fun `official kick is sent before disconnect with utf reason`() {
        val events = mutableListOf<String>()
        val network = ModerationFixtureNetwork(events)
        val connection = ModerationFixtureConnection(events)
        val reason = "管理员踢出：测试 UTF-8 ✓"

        Official115PlayerModeration(
            ModerationFixtureNetwork::class.java,
            ModerationFixtureConnection::class.java,
        ).kick(network, connection, reason)

        assertEquals(listOf("150:$reason", "111:$reason"), events)
    }

    @Test
    fun `send exception does not request disconnect or report a successful call`() {
        val events = mutableListOf<String>()
        val network = ModerationFixtureNetwork(events, failSend = true)
        val connection = ModerationFixtureConnection(events)

        val failure = assertThrows(InvocationTargetException::class.java) {
            Official115PlayerModeration(
                ModerationFixtureNetwork::class.java,
                ModerationFixtureConnection::class.java,
            ).kick(network, connection, "测试发送失败")
        }

        assertEquals(IllegalStateException::class.java, failure.cause?.javaClass)
        assertEquals(listOf("150:测试发送失败"), events)
    }

    @Test
    fun `disconnect exception after successful kick does not report a successful call`() {
        val events = mutableListOf<String>()
        val network = ModerationFixtureNetwork(events)
        val connection = ModerationFixtureConnection(events, failDisconnect = true)
        val reason = "测试断开发送失败"

        val failure = assertThrows(InvocationTargetException::class.java) {
            Official115PlayerModeration(
                ModerationFixtureNetwork::class.java,
                ModerationFixtureConnection::class.java,
            ).kick(network, connection, reason)
        }

        assertEquals(IllegalStateException::class.java, failure.cause?.javaClass)
        assertEquals("disconnect failed", failure.cause?.message)
        assertEquals(listOf("150:$reason", "111:$reason"), events)
    }
}
