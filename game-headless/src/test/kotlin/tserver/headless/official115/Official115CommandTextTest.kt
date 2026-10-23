package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class Official115CommandTextTest {
    @Test
    fun `every vanilla start form normalizes to the same command name`() {
        val forms = listOf("-qc -start", "-qc start", "-start", "[COMMAND]  -start", "  -start  ", "-QC -START")
        for (raw in forms) {
            assertEquals("start", Official115CommandText.name(raw), "raw=[$raw]")
            assertEquals("", Official115CommandText.argument(raw), "raw=[$raw]")
        }
    }

    @Test
    fun `add ai keeps the same prefix rules`() {
        assertEquals("addai", Official115CommandText.name("-qc -addai"))
        assertEquals("addai", Official115CommandText.name("[COMMAND]  -addai"))
    }

    @Test
    fun `ordinary chat never yields the start command`() {
        for (raw in listOf("hello", "start", "addai", "gg -start", "say start", ".start", "/start")) {
            assertEquals("", Official115CommandText.name(raw), "普通聊天或自定义入口不得触发原版命令")
        }
        assertEquals("qcstart", Official115CommandText.name("-qcstart"))
        // 只有前缀、没有命令体时规范化为空串。
        for (raw in listOf(null, "", "   ", "-qc", "[COMMAND]")) {
            assertEquals("", Official115CommandText.name(raw), "raw=[$raw]")
        }
    }

    @Test
    fun `start with a trailing argument is rejected by the caller`() {
        assertEquals("start", Official115CommandText.name("-qc -start 2"))
        assertEquals("2", Official115CommandText.argument("-qc -start 2"))
    }

    @Test
    fun `vanilla map browser null placeholder is not a map selection`() {
        for (raw in listOf("", "null", "['null']", "[ null ]", "[\"null\"]")) {
            assertEquals(true, Official115CommandText.isMapBrowserProbe(raw), "raw=[$raw]")
        }
        assertEquals(false, Official115CommandText.isMapBrowserProbe("Custom Trial"))
    }
}
