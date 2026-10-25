package tserver.plugins.messages

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger

/**
 * 欢迎消息块（personal/rules/notice/leaderboard）在启用阶段按整组合成后的最坏预算校验。
 *
 * 逐段合法、合成超限的配置必须让 enable 失败，不能留到玩家进场时被整块丢弃。
 */
class WelcomeGroupValidationTest {
    private val logger = Logger.getLogger("tserver.plugins.messages.test.welcome-group")

    private fun write(dir: Path, text: String) {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve(MessageCatalog.FILE_NAME), text, StandardCharsets.UTF_8)
    }

    /** 生成 Properties 单行值里的换行转义（`\n` 两个字符），由 Properties.load 还原为多行。 */
    private fun lines(prefix: String, count: Int): String =
        (1..count).joinToString("\\n") { "$prefix$it" }

    private fun loadFailure(dir: Path): String =
        assertThrows(IllegalStateException::class.java) { MessageCatalog.load(dir, logger) }
            .message
            .orEmpty()

    @Test
    fun `parts that each fit still fail when the composed block exceeds the frame budget`(@TempDir dir: Path) {
        // personal 默认 2 行 + rules 11 行 = 13 行 > 12 行；11 行 rules 单独完全合法。
        write(dir, "welcome.rules.text=${lines("规则", 11)}\n")

        val message = loadFailure(dir)

        assertTrue(message.contains("welcome.personal.text/welcome.rules.text"), message)
        assertTrue(message.contains("合成一个消息块后"), message)
        assertTrue(message.contains("13 行"), message)
        assertFalse(message.contains("welcome.rules.text：最坏替换后"), "逐段校验本身应通过：$message")
    }

    @Test
    fun `composed block exactly at the frame limit still loads`(@TempDir dir: Path) {
        // personal 2 行 + rules 10 行 = 12 行，正好等于上限。
        write(dir, "welcome.rules.text=${lines("规则", 10)}\n")

        val catalog = MessageCatalog.load(dir, logger)

        assertTrue(catalog.isEnabled(TemplateText.WELCOME_RULES))
        val rendered = catalog.render(TemplateText.WELCOME_RULES, mapOf(MessageVariable.NAME to "示例玩家"))
        assertEquals(lines("规则", 10).replace("\\n", "\n"), rendered)
    }

    @Test
    fun `disabled welcome part does not count against the composed budget`(@TempDir dir: Path) {
        // personal 2 + rules 9 = 11 行：notice 关闭时整组合法；开启后 14 行超限。
        write(
            dir,
            "welcome.rules.text=${lines("规则", 9)}\n" +
                "welcome.notice.enabled=false\n" +
                "welcome.notice.text=${lines("公告", 3)}\n",
        )
        MessageCatalog.load(dir, logger)

        write(
            dir,
            "welcome.rules.text=${lines("规则", 9)}\n" +
                "welcome.notice.enabled=true\n" +
                "welcome.notice.text=${lines("公告", 3)}\n",
        )
        val message = loadFailure(dir)

        assertTrue(message.contains("welcome.notice.text"), message)
        assertTrue(message.contains("合成一个消息块后"), message)
        assertFalse(message.contains("welcome.notice.text：最坏替换后"), "3 行公告单独应通过：$message")
    }

    @Test
    fun `every enabled part participates in the composed worst case`(@TempDir dir: Path) {
        // leaderboard 默认关闭；开启后 personal 2 + rules 1 + leaderboard 10 = 13 行超限。
        write(
            dir,
            "welcome.leaderboard.enabled=true\n" +
                "welcome.leaderboard.text=${lines("排行", 10)}\n",
        )
        val message = loadFailure(dir)

        assertTrue(message.contains("welcome.leaderboard.text"), message)
        assertTrue(message.contains("合成一个消息块后"), message)
    }
}
