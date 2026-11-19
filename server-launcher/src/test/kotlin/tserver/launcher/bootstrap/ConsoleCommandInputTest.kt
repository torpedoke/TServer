package tserver.launcher.bootstrap

import java.io.StringReader
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.MatchGeneration
import tserver.game.SessionId
import tserver.runtime.command.CommandScope

class ConsoleCommandInputTest {
    @Test
    fun `console accepts one optional prefix without rewriting arguments`() {
        assertEquals("room", consoleCommandText(".room"))
        assertEquals("room help ", consoleCommandText(" \t/room help "))
        assertEquals("room open", consoleCommandText("room open"))
        assertEquals("", consoleCommandText("."))
        assertEquals(".room", consoleCommandText("..room"))
        assertEquals("map set custom \"/a.tmx\"", consoleCommandText(".map set custom \"/a.tmx\""))
        assertEquals("room help\u0007", consoleCommandText(".room help\u0007"))
        assertEquals(".room", consoleCommandText(".room", emptyList()))
        assertEquals("room help", consoleCommandText("!room help", listOf("!")))
        assertEquals("room help", consoleCommandText("!!room help", listOf("!", "!!")))
    }

    @Test
    fun `bounded reader discards long lines and preserves next utf8 command and captured scope`() {
        val scope = CommandScope(SessionId("test"), MatchGeneration(1))
        val warnings = mutableListOf<String>()
        val input = ConsoleCommandInput(StringReader("xxxxxxxxxxxx\n状态\r\nhelp\n"), { scope },
            maxLength = 8, capacity = 1, warn = { warnings += it })
        input.readLines()
        assertEquals(ConsoleLine("状态", scope), input.poll())
        assertNull(input.poll())
        assertEquals(2, warnings.size)
        input.close()
    }
}
