package tserver.plugins.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import java.nio.file.Path
import java.util.logging.Logger

class RoomCommandsPluginTest {
    private class Context : PluginContext {
        lateinit var definition: PluginCommand
        lateinit var handler: PluginCommandHandler
        override val dataDirectory = Path.of("unused")
        override val logger = Logger.getLogger("room-command-test")
        override val commands = object : PluginCommands {
            override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration {
                definition = command
                this@Context.handler = handler
                return Registration {}
            }
        }
    }

    @Test
    fun `default explicit seconds and immediate forms pass typed delay to room action`() {
        val context = Context().also { RoomCommandsPlugin().onEnable(it) }
        assertEquals("return", context.definition.name)
        assertTrue("returnRoom" in context.definition.aliases)
        assertEquals(listOf("延迟"), context.definition.arguments.map { it.name })
        val delay = context.definition.arguments.single()
        assertEquals(TextArgumentType.INTEGER_SECONDS, delay.type)
        assertEquals("15s", delay.defaultValue)
        assertEquals("15s", delay.example)
        assertNotNull(delay.purpose)
        assertEquals(listOf("return 15s"), context.definition.examples)
        for ((text, expected) in listOf(null to 15, "0" to 0, "0s" to 0, "5" to 5, "12s" to 12, "3S" to 3, "3600s" to 3600)) {
            var received: Int? = null
            val response = context.handler.execute(object : CommandCall {
                override fun argument(name: String) = text
                override val room = object : RoomActions {
                    override fun requestReturnToLobby(delaySeconds: Int): RoomReturnResult {
                        received = delaySeconds
                        return RoomReturnResult.ACCEPTED
                    }
                }
            })
            assertEquals(expected, received, text)
            assertEquals(ReplyStatus.ACCEPTED, response.status)
        }
    }

    @Test
    fun `removed room argument invalid values and overflow do not submit return`() {
        val context = Context().also { RoomCommandsPlugin().onEnable(it) }
        for (text in listOf("room", "-1", "1.5", "NaN", "Infinity", "3601s", "99999999999999999", "s", "1ms", "+1", "")) {
            val response = context.handler.execute(object : CommandCall {
                override fun argument(name: String) = text
                override val room = object : RoomActions {
                    override fun requestReturnToLobby(delaySeconds: Int): RoomReturnResult = error("非法延迟不能进入 runtime")
                }
            })
            assertEquals(ReplyStatus.REJECTED, response.status, text)
        }
    }
}
