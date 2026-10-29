package tserver.plugins.extraction.shared

import java.util.Locale

/**
 * 军衔档位。
 *
 * [capacity] 是账号金币**余额上限**，与每局投入上限（全员统一 [ExtractionConfig.maxSpend]）无关。
 * [wins] 是在本军衔内积累多少场胜利后可以晋升到下一档；最高档为 0（不再晋升）。
 * 档位顺序即晋升顺序，索引越小军衔越低。
 */
data class Rank(val name: String, val capacity: Long, val wins: Int = 0)

object Ranks {
    /** 与设计文档一致的默认档位；配置文件 `ranks=` 可覆盖。 */
    /**
     * 默认档位、晋级胜场与资金容量曲线。
     *
     * 胜场按「每档内累计」计，晋级清零。前两档 3 / 5 胜，之后逐档变陡，
     * 满级累计 140 胜。资金容量从游民 10 起步，士兵增加到 12，之后每档 +4；
     * 余额超过容量时不会丢弃，始终保留在待结算池，晋级扩容后自动吸收。
     */
    val defaults: List<Rank> = listOf(
        Rank("游民", 10, 3),
        Rank("士兵", 12, 5),
        Rank("队长", 16, 7),
        Rank("排长", 20, 10),
        Rank("营长", 24, 13),
        Rank("连长", 28, 17),
        Rank("旅长", 32, 22),
        Rank("师长", 36, 28),
        Rank("将军", 40, 35),
        Rank("铁锈元帅", 44, 0),
    )

    private val legacyDefaults: List<Rank> = listOf(
        Rank("游民", 3, 3),
        Rank("士兵", 10, 5),
        Rank("队长", 15, 7),
        Rank("排长", 20, 10),
        Rank("营长", 30, 13),
        Rank("连长", 40, 17),
        Rank("旅长", 50, 22),
        Rank("师长", 64, 28),
        Rank("将军", 100, 35),
        Rank("铁锈元帅", 200, 0),
    )

    /** 未设密码的匿名账号。 */
    const val GUEST_INDEX = 0

    /** TSW1 迁移账号使用的基础成员档位。 */
    const val MEMBER_INDEX = 1

    private val NAME_PATTERN = Regex("[^,:\\s]{1,16}")

    fun parse(text: String): List<Rank> {
        val ranks = text.split(',').map(String::trim).filter(String::isNotEmpty).map { entry ->
            val parts = entry.split(':').map(String::trim)
            require(parts.size in 2..3) { "军衔档位必须写成 名称:容量[:胜场]：$entry" }
            val name = parts[0]
            val capacity = parts[1].toLongOrNull()
                ?: error("军衔容量必须是整数：$entry")
            val wins = if (parts.size == 3) {
                parts[2].toIntOrNull() ?: error("军衔胜场必须是整数：$entry")
            } else {
                0
            }
            require(name.matches(NAME_PATTERN)) { "军衔名称无效：$name" }
            require(capacity in 0..ExtractionConfig.MAX_COINS) { "军衔容量越界：$entry" }
            require(wins in 0..1_000) { "军衔胜场必须在 0..1000：$entry" }
            Rank(name, capacity, wins)
        }
        require(ranks.size in 2..16) { "军衔档位数量必须在 2..16" }
        require(ranks.zipWithNext().all { (low, high) -> high.capacity >= low.capacity }) {
            "军衔容量必须随档位单调不减"
        }
        require(ranks.dropLast(1).all { it.wins > 0 }) { "除最高档外，每档的晋升胜场必须大于 0" }
        require(ranks.map { it.name.lowercase(Locale.ROOT) }.toSet().size == ranks.size) { "军衔名称重复" }
        return ranks
    }

    fun format(ranks: List<Rank>): String =
        ranks.joinToString(",") { "${it.name}:${it.capacity}:${it.wins}" }

    /** 只迁移仍完整等于上一版默认值的配置；任何自定义档位都原样保留。 */
    fun migratedLegacyDefault(text: String): String? {
        val normalized = text.split(',').map(String::trim).filter(String::isNotEmpty).joinToString(",")
        return format(defaults).takeIf { normalized == format(legacyDefaults) }
    }
}
