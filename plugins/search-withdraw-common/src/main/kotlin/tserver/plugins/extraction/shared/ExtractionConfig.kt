package tserver.plugins.extraction.shared

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.logging.Logger

/**
 * Web JAR 与房间 JAR 共用的测试模式配置。
 *
 * 两个插件使用各自的数据目录，但实际账号和配置放在插件目录旁的隐藏目录，
 * 由 [sharedDirectory] 唯一决定。插件是宿主信任的同 JVM 扩展，文件访问仍限定该目录。
 */
data class ExtractionConfig(
    val startingCoins: Long,
    val maxSpend: Int,
    val mineRewardCoins: Long,
    /** 新账号默认投入；0..maxSpend，且不超过开局资金。 */
    val defaultSpend: Int,
    val extractorTypes: Set<String>,
    val deployTypeKey: String,
    val actionPrefix: String,
    val bindingCodeMinutes: Int,
    val sessionMinutes: Int,
    val maxAccounts: Int,
    val passwordIterations: Int,
    /** 军衔档位，索引即晋升顺序；容量是余额上限。 */
    val ranks: List<Rank> = Ranks.defaults,
    /** 溢出池上限；0 表示不设上限。超过军衔容量或暂时无法吸收的收益保留在此。 */
    val pendingCap: Long = 0,
    /** 对局时长（分钟）；0 表示不按时间结算，只靠最后一人结算。 */
    val matchMinutes: Int = 30,
    /** 剩余时间播报点（分钟），默认开局 30 分钟后剩 10 分钟、5 分钟各播一次。 */
    val warnMinutes: List<Int> = listOf(10, 5),
    /** 最后 N 秒逐秒读秒；0 表示关闭读秒。 */
    val countdownSeconds: Int = 60,
    /** 结算完成后请求返回战役室的延迟秒数；0 表示立即返厅。 */
    val returnDelaySeconds: Int = 10,
) {
    init {
        require(startingCoins in 0..MAX_COINS) { "startingCoins 越界" }
        require(maxSpend in 0..HARD_MAX_SPEND) { "maxSpend 必须为 0..$HARD_MAX_SPEND" }
        require(mineRewardCoins in 0..MAX_COINS) { "mineRewardCoins 越界" }
        require(defaultSpend in 0..maxSpend) { "defaultSpend 必须为 0..maxSpend" }
        require(extractorTypes.isNotEmpty() && extractorTypes.size <= 32) { "extractorTypes 数量无效" }
        require(extractorTypes.all { it.isNotBlank() && it.length <= 128 }) { "extractorTypes 含无效类型" }
        require(deployTypeKey.isNotBlank() && deployTypeKey.length <= 128) { "deployTypeKey 无效" }
        require(actionPrefix.matches(Regex("[A-Za-z0-9_.:-]{1,32}"))) { "actionPrefix 无效" }
        require(bindingCodeMinutes in 1..120) { "bindingCodeMinutes 必须在 1..120" }
        require(sessionMinutes in 1..10_080) { "sessionMinutes 必须在 1..10080" }
        require(maxAccounts in 1..50_000) { "maxAccounts 必须在 1..50000" }
        require(passwordIterations in 1_000..2_000_000) { "passwordIterations 必须在 1000..2000000" }
        require(ranks.size in 2..16) { "军衔档位数量必须在 2..16" }
        require(pendingCap in 0..MAX_COINS) { "pendingCap 越界" }
        require(matchMinutes in 0..MAX_MATCH_MINUTES) { "matchMinutes 必须在 0..$MAX_MATCH_MINUTES" }
        require(warnMinutes.size <= 8) { "warnMinutes 最多 8 个播报点" }
        require(warnMinutes.all { it in 1..MAX_MATCH_MINUTES }) { "warnMinutes 含无效分钟数" }
        require(countdownSeconds in 0..MAX_COUNTDOWN_SECONDS) {
            "countdownSeconds 必须在 0..$MAX_COUNTDOWN_SECONDS"
        }
        require(returnDelaySeconds in 0..MAX_RETURN_DELAY_SECONDS) {
            "returnDelaySeconds 必须在 0..$MAX_RETURN_DELAY_SECONDS"
        }
    }

    val guestRank: Rank get() = ranks[Ranks.GUEST_INDEX]

    val memberRank: Rank get() = ranks[Ranks.MEMBER_INDEX]

    fun rankAt(index: Int): Rank = ranks[index.coerceIn(0, ranks.lastIndex)]

    fun rankNamed(name: String): Rank? =
        ranks.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

    fun indexOf(rank: Rank): Int = ranks.indexOfFirst { it.name == rank.name }.coerceAtLeast(0)

    /** 某个军衔索引对应的余额上限。 */
    fun capacityOf(rankIndex: Int): Long = rankAt(rankIndex).capacity

    companion object {
        const val HARD_MAX_SPEND = 10
        const val DEFAULT_SPEND = 3
        const val MAX_MATCH_MINUTES = 600
        const val MAX_COUNTDOWN_SECONDS = 600
        const val MAX_RETURN_DELAY_SECONDS = 3600
        const val MAX_COINS = 1_000_000_000_000L
        private const val FILE_NAME = "search-withdraw.properties"

        /** 单个隐藏目录，不能使用任一插件自己的 dataDirectory，否则两 JAR 不共享。 */
        fun sharedDirectory(dataDirectory: Path): Path =
            dataDirectory.toAbsolutePath().normalize().parent.resolve(".tserver-search-withdraw")

        fun load(dataDirectory: Path, logger: Logger): ExtractionConfig {
            val directory = sharedDirectory(dataDirectory)
            Files.createDirectories(directory)
            val file = directory.resolve(FILE_NAME)
            if (Files.notExists(file)) writeDefaults(file)
            val properties = Properties()
            Files.newBufferedReader(file, StandardCharsets.UTF_8).use(properties::load)
            fun text(key: String, default: String): String =
                properties.getProperty(key, default).trim().ifEmpty { default }
            fun long(key: String, default: Long): Long =
                text(key, default.toString()).toLongOrNull()
                    ?: error("$FILE_NAME 的 $key 必须是整数")
            fun int(key: String, default: Int): Int =
                text(key, default.toString()).toIntOrNull()
                    ?: error("$FILE_NAME 的 $key 必须是整数")
            val maxSpend = int("maxSpend", HARD_MAX_SPEND).coerceAtMost(HARD_MAX_SPEND)
            val configuredRanks = text("ranks", Ranks.format(Ranks.defaults))
            val migratedRanks = Ranks.migratedLegacyDefault(configuredRanks)
            if (migratedRanks != null) {
                replacePropertyValue(file, "ranks", migratedRanks)
                logger.info("搜打撤配置：旧版默认军衔容量已迁移为 10/12/16/.../44")
            }
            val config = ExtractionConfig(
                startingCoins = long("startingCoins", 10),
                maxSpend = maxSpend,
                mineRewardCoins = long("mineRewardCoins", 1),
                defaultSpend = int("defaultSpend", DEFAULT_SPEND).coerceIn(0, maxSpend),
                extractorTypes = text(
                    "extractorTypes",
                    // 原版基础采矿建筑的 INI 是 units/extractor/extractor.ini，但 [core] name 是 extractorT1，
                    // 引擎上报的 typeKey 用 [core] name，所以必须列 extractorT1 才数得到最低级矿井。
                    "extractor,extractorT1,extractorT2,extractorT3,extractorT3_overclocked,extractorT3_reinforced",
                ).split(',').map(String::trim).filter(String::isNotEmpty).toSet(),
                deployTypeKey = text("deployTypeKey", "swDeployHelper"),
                actionPrefix = text("actionPrefix", "csw"),
                bindingCodeMinutes = int("bindingCodeMinutes", 10),
                sessionMinutes = int("sessionMinutes", 720),
                maxAccounts = int("maxAccounts", 5_000),
                passwordIterations = int("passwordIterations", 210_000),
                ranks = Ranks.parse(migratedRanks ?: configuredRanks),
                pendingCap = long("pendingCap", 0),
                matchMinutes = int("matchMinutes", 30).coerceIn(0, MAX_MATCH_MINUTES),
                warnMinutes = text("warnMinutes", "10,5")
                    .split(',')
                    .mapNotNull { it.trim().toIntOrNull() }
                    .filter { it in 1..MAX_MATCH_MINUTES }
                    .distinct()
                    .sortedDescending(),
                countdownSeconds = int("countdownSeconds", 60).coerceIn(0, MAX_COUNTDOWN_SECONDS),
                returnDelaySeconds = int("returnDelaySeconds", 10).coerceIn(0, MAX_RETURN_DELAY_SECONDS),
            )
            logger.info(
                "搜打撤配置：共享目录=$directory，初始金币=${config.startingCoins}，单局上限=${config.maxSpend}" +
                    "，军衔档位=${config.ranks.size}，待结算上限=${config.pendingCap}" +
                    "，对局时长=${config.matchMinutes} 分钟，播报=${config.warnMinutes.joinToString("/")} 分钟" +
                    "，读秒=${config.countdownSeconds} 秒，结算后返厅=${config.returnDelaySeconds} 秒",
            )
            return config
        }

        private fun writeDefaults(file: Path) {
            val defaults = """
                # 搜打撤测试插件。两个 JAR 都读取此文件；修改后重启 worker。
                startingCoins=10
                maxSpend=10
                mineRewardCoins=1
                # 新账号默认投入；0..maxSpend，且不超过开局资金
                defaultSpend=3
                extractorTypes=extractor,extractorT1,extractorT2,extractorT3,extractorT3_overclocked,extractorT3_reinforced
                deployTypeKey=swDeployHelper
                actionPrefix=csw
                bindingCodeMinutes=10
                sessionMinutes=720
                maxAccounts=5000
                passwordIterations=210000
                ranks=游民:10:3,士兵:12:5,队长:16:7,排长:20:10,营长:24:13,连长:28:17,旅长:32:22,师长:36:28,将军:40:35,铁锈元帅:44:0
                pendingCap=0
                # 对局时长（分钟）；0 表示不限时，只靠最后一人结算
                matchMinutes=30
                # 剩余时间播报点（分钟，逗号分隔）
                warnMinutes=10,5
                # 最后 N 秒逐秒读秒；0 表示关闭
                countdownSeconds=60
                # 结算完成后等待多少秒返回战役室；0 表示立即返厅
                returnDelaySeconds=10
            """.trimIndent() + "\n"
            val temporary = file.resolveSibling("${file.fileName}.tmp-${System.nanoTime()}")
            Files.writeString(temporary, defaults, StandardCharsets.UTF_8)
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }

        /** 精确迁移单个默认配置值，保留文件中的注释、顺序和其它自定义项。 */
        private fun replacePropertyValue(file: Path, key: String, value: String) {
            val original = Files.readString(file, StandardCharsets.UTF_8)
            val pattern = Regex("(?m)^([ \\t]*${Regex.escape(key)}[ \\t]*=).*$")
            val updated = pattern.replace(original) { match -> match.groupValues[1] + value }
            require(updated != original) { "$FILE_NAME 缺少 $key" }
            val temporary = file.resolveSibling("${file.fileName}.tmp-${System.nanoTime()}")
            Files.writeString(temporary, updated, StandardCharsets.UTF_8)
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }
}
