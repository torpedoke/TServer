package tserver.launcher

import java.io.StringReader
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.MatchGeneration
import tserver.game.SessionId
import tserver.runtime.command.CommandScope

class ConsoleCommandInputTest {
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
