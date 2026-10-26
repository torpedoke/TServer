package tserver.plugins.extraction.shared

import java.util.Locale

/**
 * 军衔档位。
 *
 * [capacity] 是账号金币**余额上限**，与每局投入上限（全员统一 [ExtractionConfig.maxSpend]）无关。
 * 档位顺序即晋升顺序，索引越小军衔越低。
 */
data class Rank(val name: String, val capacity: Long)

object Ranks {
    /** 与设计文档一致的默认档位；配置文件 `ranks=` 可覆盖。 */
    val defaults: List<Rank> = listOf(
        Rank("游民", 3),
        Rank("士兵", 10),
        Rank("队长", 15),
        Rank("排长", 20),
        Rank("营长", 30),
        Rank("连长", 40),
        Rank("旅长", 50),
        Rank("师长", 64),
        Rank("将军", 100),
        Rank("铁锈元帅", 200),
    )

    /** 未设密码的匿名账号。 */
    const val GUEST_INDEX = 0

    /** 在游戏内设置密码后自动晋升到的档位。 */
    const val MEMBER_INDEX = 1

    private val NAME_PATTERN = Regex("[^,:\\s]{1,16}")

    fun parse(text: String): List<Rank> {
        val ranks = text.split(',').map(String::trim).filter(String::isNotEmpty).map { entry ->
            val separator = entry.lastIndexOf(':')
            require(separator in 1 until entry.length - 1) { "军衔档位必须写成 名称:容量：$entry" }
            val name = entry.substring(0, separator).trim()
            val capacity = entry.substring(separator + 1).trim().toLongOrNull()
                ?: error("军衔容量必须是整数：$entry")
            require(name.matches(NAME_PATTERN)) { "军衔名称无效：$name" }
            require(capacity in 0..ExtractionConfig.MAX_COINS) { "军衔容量越界：$entry" }
            Rank(name, capacity)
        }
        require(ranks.size in 2..16) { "军衔档位数量必须在 2..16" }
        require(ranks.zipWithNext().all { (low, high) -> high.capacity >= low.capacity }) {
            "军衔容量必须随档位单调不减"
        }
        require(ranks.map { it.name.lowercase(Locale.ROOT) }.toSet().size == ranks.size) { "军衔名称重复" }
        return ranks
    }

    fun format(ranks: List<Rank>): String = ranks.joinToString(",") { "${it.name}:${it.capacity}" }
}
