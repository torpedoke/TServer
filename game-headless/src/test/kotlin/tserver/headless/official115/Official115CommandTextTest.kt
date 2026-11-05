package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class Official115CommandTextTest {
    @Test
    fun `map subcommand recognition keeps quoted titles distinct and leaves arguments for the host`() {
        for (text in listOf(
            "map list", "map list custom", "map list \"custom\" 2", "map set",
            "map set custom 中文/峡谷.tmx", "map set custom \"中文/峡谷 空格.tmx\"",
            "map set custom '中文/峡谷 空格.tmx'", "MAP\tSET custom 中文/峡谷.tmx",
        )) assertEquals(true, Official115CommandText.isMapSubcommand(text), text)
        for (text in listOf(
            "map 'list'", "map \"set\"", "map 'list custom'", "map \"set custom 中文/峡谷.tmx\"",
            "map 峡谷", "map list.tmx", "map setter", "map list'custom'", "maps list custom",
            "-map list custom", "_map set custom 中文/峡谷.tmx", "qc -map list custom",
        )) assertEquals(false, Official115CommandText.isMapSubcommand(text), text)
    }

    @Test
    fun `every vanilla start form normalizes to the same command name`() {
        val forms = listOf("-qc -start", "-qc start", "-start", "[COMMAND]  -start", "  -start  ", "-QC -START", ".start", "_start", "-qc.start", "-qc_start")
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
        for (raw in listOf("hello", "start", "addai", "gg -start", "say start", "/start")) {
            assertEquals("", Official115CommandText.name(raw), "普通聊天或自定义入口不得触发原版命令")
        }
        assertEquals("start", Official115CommandText.name("-qcstart"))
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

    @Test fun `all official lobby prefix aliases including compact qc retain arguments`() {
        for (prefix in listOf("-", ".", "_", "-qc -", "-qc .", "-qc _", "-qc_", "-qc.", "[COMMAND] -")) {
            for (body in listOf("self_move 2 -1", "self_team 2", "teamlock false")) {
                val raw = prefix + body
                assertEquals(body.substringBefore(' '), Official115CommandText.name(raw), raw)
                assertEquals(body.substringAfter(' '), Official115CommandText.argument(raw), raw)
            }
        }
    }
}
