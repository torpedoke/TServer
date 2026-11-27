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
 * 欢迎消息按发送者标签切成消息块，每块在启用阶段按合成后的最坏预算校验。
 *
 * 逐段合法、合成超限的配置必须让 enable 失败，不能留到玩家进场时被整块丢弃；
 * 反过来，标签不同就会分成两块，各自合法即可。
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
        // 同名标签合块：personal 1 行 + rules 12 行 = 13 行 > 12 行；12 行 rules 单独正好合法。
        write(
            dir,
            "welcome.personal.label=规则\n" +
                "welcome.start.enabled=false\n" +
                "welcome.rules.label=规则\n" +
                "welcome.rules.text=${lines("规则", 12)}\n" +
                "welcome.support.enabled=false\n",
        )

        val message = loadFailure(dir)

        assertTrue(message.contains("welcome.personal.text/welcome.rules.text"), message)
        assertTrue(message.contains("合成一个消息块后"), message)
        assertTrue(message.contains("13 行"), message)
        assertFalse(message.contains("welcome.rules.text：最坏替换后"), "逐段校验本身应通过：$message")
    }

    @Test
    fun `different labels split the same text into separate blocks that each fit`(@TempDir dir: Path) {
        // 同样 13 行，改成三个各不相同的标签就分成三块，每块都合法。
        write(
            dir,
            "welcome.start.label=怎么开始\n" +
                "welcome.start.text=${lines("开局", 11)}\n" +
                "welcome.rules.label=基本规则\n" +
                "welcome.support.enabled=false\n",
        )

        val catalog = MessageCatalog.load(dir, logger)

        assertEquals(
            listOf("SERVER" to 1, "怎么开始" to 11, "基本规则" to 1),
            catalog.labelBlocks(MessageCatalog.WELCOME_PARTS).map { block ->
                val text = block.parts.joinToString("\n") { part ->
                    catalog.render(part, mapOf(MessageVariable.NAME to "示例玩家")).orEmpty()
                }
                block.label to text.lines().size
            },
        )
    }

    @Test
    fun `composed block exactly at the frame limit still loads`(@TempDir dir: Path) {
        // personal 1 行 + rules 11 行 = 12 行，正好等于上限。
        write(
            dir,
            "welcome.personal.label=规则\n" +
                "welcome.start.enabled=false\n" +
                "welcome.rules.label=规则\n" +
                "welcome.rules.text=${lines("规则", 11)}\n" +
                "welcome.support.enabled=false\n",
        )

        val catalog = MessageCatalog.load(dir, logger)

        assertTrue(catalog.isEnabled(TemplateText.WELCOME_RULES))
        val rendered = catalog.render(TemplateText.WELCOME_RULES, mapOf(MessageVariable.NAME to "示例玩家"))
        assertEquals(lines("规则", 11).replace("\\n", "\n"), rendered)
    }

    @Test
    fun `disabled welcome part does not count against the composed budget`(@TempDir dir: Path) {
        // 四段同名：personal 1 + rules 10 = 11 行；notice 开启后 14 行超限。
        write(
            dir,
            "welcome.personal.label=规则\n" +
                "welcome.start.enabled=false\n" +
                "welcome.rules.label=规则\n" +
                "welcome.rules.text=${lines("规则", 10)}\n" +
                "welcome.notice.enabled=false\n" +
                "welcome.notice.label=规则\n" +
                "welcome.notice.text=${lines("公告", 3)}\n" +
                "welcome.support.enabled=false\n",
        )
        MessageCatalog.load(dir, logger)

        write(
            dir,
            "welcome.personal.label=规则\n" +
                "welcome.start.enabled=false\n" +
                "welcome.rules.label=规则\n" +
                "welcome.rules.text=${lines("规则", 10)}\n" +
                "welcome.notice.enabled=true\n" +
                "welcome.notice.label=规则\n" +
                "welcome.notice.text=${lines("公告", 3)}\n" +
                "welcome.support.enabled=false\n",
        )
        val message = loadFailure(dir)

        assertTrue(message.contains("welcome.notice.text"), message)
        assertTrue(message.contains("合成一个消息块后"), message)
        assertFalse(message.contains("welcome.notice.text：最坏替换后"), "3 行公告单独应通过：$message")
    }

    @Test
    fun `every enabled part participates in the composed worst case`(@TempDir dir: Path) {
        // leaderboard 默认关闭；同名开启后 personal 1 + rules 1 + leaderboard 12 = 14 行超限。
        write(
            dir,
            "welcome.personal.label=规则\n" +
                "welcome.start.enabled=false\n" +
                "welcome.rules.label=规则\n" +
                "welcome.leaderboard.enabled=true\n" +
                "welcome.leaderboard.label=规则\n" +
                "welcome.leaderboard.text=${lines("排行", 12)}\n" +
                "welcome.support.enabled=false\n",
        )
        val message = loadFailure(dir)

        assertTrue(message.contains("welcome.leaderboard.text"), message)
        assertTrue(message.contains("合成一个消息块后"), message)
    }

    @Test
    fun `labels and server constants keep their own defaults when the file predates them`(@TempDir dir: Path) {
        // 老配置没有新键：缺失项按代码里的默认值补齐，不会因为文件里没有 label 行就发送失败。
        write(dir, "welcome.personal.text=欢迎 {name}\nwelcome.rules.enabled=false\n")

        val catalog = MessageCatalog.load(dir, logger)

        assertEquals("SERVER", catalog.label(TemplateText.WELCOME_PERSONAL))
        assertEquals("SERVER", catalog.label(TemplateText.WELCOME_SUPPORT))
        assertEquals(
            listOf("SERVER"),
            catalog.labelBlocks(MessageCatalog.WELCOME_PARTS).map { block -> block.label },
        )
        assertEquals(
            "欢迎 小明\n开始规则：准备就绪后，房主可以开始对局。\n技术支持：此服以 TServer 框架开发，由 TKZH 提供技术支持。",
            catalog.labelBlocks(MessageCatalog.WELCOME_PARTS)
                .joinToString("\n") { block ->
                    block.parts.joinToString("\n") { catalog.render(it, mapOf(MessageVariable.NAME to "小明")).orEmpty() }
                },
        )
    }
}
