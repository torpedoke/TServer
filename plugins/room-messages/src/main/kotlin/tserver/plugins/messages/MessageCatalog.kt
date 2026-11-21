package tserver.plugins.messages

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.logging.Logger

/**
 * 宿主消息服务的公开预算（maxFramesPerMessage / maxFrameLength / maxTextLength）。
 * 插件发送前自行校验：超限就明确拒绝并记录，不依赖宿主截断。
 */
internal object MessageBudget {
    const val MAX_TEXT_LENGTH = 4096
    const val MAX_FRAMES = 12
    const val MAX_FRAME_LENGTH = 180
}

internal fun budgetProblem(text: String): String? {
    val lines = text.split('\n')
    if (lines.size > MessageBudget.MAX_FRAMES) {
        return "共 ${lines.size} 行，超过 ${MessageBudget.MAX_FRAMES} 行上限"
    }
    if (text.length > MessageBudget.MAX_TEXT_LENGTH) {
        return "共 ${text.length} 个字符，超过 ${MessageBudget.MAX_TEXT_LENGTH} 字符上限"
    }
    lines.forEachIndexed { index, line ->
        if (line.length > MessageBudget.MAX_FRAME_LENGTH) {
            return "第 ${index + 1} 行 ${line.length} 个字符，超过每行 ${MessageBudget.MAX_FRAME_LENGTH} 字符上限"
        }
    }
    return null
}

/**
 * 文本本身必须能安全交给官方聊天通道：允许换行，拒绝其余控制字符和未配对代理字符。
 * 这些内容会被宿主判 INVALID_CONTENT，因此必需模板必须在启用阶段就失败，而不是运行期静默丢弃。
 */
internal fun unicodeProblem(text: String): String? {
    var index = 0
    while (index < text.length) {
        val char = text[index]
        when {
            char == '\n' -> index++
            Character.isISOControl(char) -> return "包含控制字符 U+%04X".format(char.code)
            Character.isHighSurrogate(char) -> {
                if (index + 1 >= text.length || !Character.isLowSurrogate(text[index + 1])) {
                    return "包含未配对的代理字符 U+%04X".format(char.code)
                }
                index += 2
            }
            Character.isLowSurrogate(char) -> return "包含未配对的代理字符 U+%04X".format(char.code)
            else -> index++
        }
    }
    return null
}

/** 可单独关闭的用途组；返厅倒计时与返回完成不在此列，属于必需模板。 */
internal enum class TemplateSwitch(val key: String) {
    JOIN_ANNOUNCEMENT("join.announcement.enabled"),
    WELCOME_PERSONAL("welcome.personal.enabled"),
    WELCOME_START("welcome.start.enabled"),
    WELCOME_RULES("welcome.rules.enabled"),
    WELCOME_NOTICE("welcome.notice.enabled"),
    WELCOME_LEADERBOARD("welcome.leaderboard.enabled"),
    WELCOME_SUPPORT("welcome.support.enabled"),
    MATCH_JOINED("match.joined.enabled"),
    MATCH_JOINED_PUBLIC("match.joined.public.enabled"),
    MATCH_STARTED("match.started.enabled"),
    MATCH_FINISHED("match.finished.enabled"),
    RETURN_FAILED("return.failed.enabled"),
    LEFT("left.enabled"),
}

/** 模板变量名；每个用途只接受 [TemplateText.variables] 中列出的变量。 */
internal object MessageVariable {
    const val NAME = "name"
    const val NUMBER = "number"
    const val SECONDS = "seconds"
    const val WINNERS = "winners"
    const val LOSERS = "losers"
    const val REASON = "reason"

    /** 来自 `server.name` 的展示名，不是宿主认证身份。 */
    const val SERVER = "server"

    /** 来自 `server.provider` 的技术支持署名。 */
    const val PROVIDER = "provider"
}

/** 官方聊天发送者标签的默认值；宿主按同一上限校验，插件在启用阶段先拒绝不合法配置。 */
internal const val DEFAULT_SENDER_LABEL = "SERVER"

/**
 * 一份文案模板：只声明本用途允许的变量。
 * switch 为 null 表示必需模板，不可关闭，校验不通过时插件启用失败。
 *
 * [defaultLabel] 是这条消息在官方聊天里的发送者显示名（配置键把 `.text` 换成 `.label`）。
 * 它只是展示名，不是认证身份；相邻且标签相同的启用模板会合成同一条消息。
 * 预设让所有欢迎段共用 `SERVER`、把段落名写在正文里，因为每换一个标签就多一次宿主发送；
 * 服主改 [TemplateText.labelKey] 就能把某段拆成独立发送名，代价是占一条发送配额。
 */
internal enum class TemplateText(
    val key: String,
    val variables: Set<String>,
    val switch: TemplateSwitch?,
    val defaultLabel: String = DEFAULT_SENDER_LABEL,
) {
    JOIN_ANNOUNCEMENT(
        "join.announcement.text",
        setOf(MessageVariable.NAME),
        TemplateSwitch.JOIN_ANNOUNCEMENT,
    ),
    WELCOME_PERSONAL(
        "welcome.personal.text",
        setOf(MessageVariable.NAME, MessageVariable.SERVER),
        TemplateSwitch.WELCOME_PERSONAL,
    ),
    WELCOME_START(
        "welcome.start.text",
        setOf(MessageVariable.NAME, MessageVariable.SERVER),
        TemplateSwitch.WELCOME_START,
    ),
    WELCOME_RULES(
        "welcome.rules.text",
        setOf(MessageVariable.NAME, MessageVariable.SERVER),
        TemplateSwitch.WELCOME_RULES,
    ),
    WELCOME_NOTICE(
        "welcome.notice.text",
        setOf(MessageVariable.NAME, MessageVariable.SERVER),
        TemplateSwitch.WELCOME_NOTICE,
    ),
    WELCOME_LEADERBOARD(
        "welcome.leaderboard.text",
        setOf(MessageVariable.NAME, MessageVariable.SERVER),
        TemplateSwitch.WELCOME_LEADERBOARD,
    ),
    WELCOME_SUPPORT(
        "welcome.support.text",
        setOf(MessageVariable.NAME, MessageVariable.SERVER, MessageVariable.PROVIDER),
        TemplateSwitch.WELCOME_SUPPORT,
    ),
    MATCH_JOINED("match.joined.text", setOf(MessageVariable.NAME), TemplateSwitch.MATCH_JOINED),
    MATCH_JOINED_PUBLIC(
        "match.joined.public.text",
        setOf(MessageVariable.NAME),
        TemplateSwitch.MATCH_JOINED_PUBLIC,
    ),
    MATCH_STARTED("match.started.text", setOf(MessageVariable.NUMBER), TemplateSwitch.MATCH_STARTED),
    MATCH_FINISHED_OFFICIAL(
        "match.finished.official.text",
        setOf(MessageVariable.WINNERS, MessageVariable.LOSERS),
        TemplateSwitch.MATCH_FINISHED,
    ),
    MATCH_FINISHED_INFERRED(
        "match.finished.inferred.text",
        setOf(MessageVariable.WINNERS, MessageVariable.LOSERS),
        TemplateSwitch.MATCH_FINISHED,
    ),
    MATCH_FINISHED_OFFICIAL_NO_SURVIVOR(
        "match.finished.official.no_survivor.text",
        emptySet(),
        TemplateSwitch.MATCH_FINISHED,
    ),
    MATCH_FINISHED_INFERRED_NO_SURVIVOR(
        "match.finished.inferred.no_survivor.text",
        emptySet(),
        TemplateSwitch.MATCH_FINISHED,
    ),
    RETURN_STARTED("return.started.text", setOf(MessageVariable.SECONDS), null),
    RETURN_STARTED_IMMEDIATE("return.started.immediate.text", emptySet(), null),
    RETURN_COMPLETED("return.completed.text", emptySet(), null),
    RETURN_FAILED("return.failed.text", setOf(MessageVariable.REASON), TemplateSwitch.RETURN_FAILED),
    LEFT_LOBBY("left.lobby.text", setOf(MessageVariable.NAME), TemplateSwitch.LEFT),
    LEFT_MATCH("left.match.text", setOf(MessageVariable.NAME), TemplateSwitch.LEFT),
    ;

    /** 发送者标签的配置键；与文本键同前缀，便于成对阅读。 */
    val labelKey: String get() = key.removeSuffix(".text") + ".label"
}

/**
 * 发送者标签与文案常量的公开约束，与宿主 `validMessageLabel` 同一口径：
 * 非空、不超过 64 个 UTF-16 单元、拒绝控制字符（含换行）、Unicode FORMAT 字符和未配对代理字符。
 * 标签不合法会让整条消息被宿主判 INVALID_CONTENT，因此必须在启用阶段先报错。
 */
internal fun labelProblem(label: String): String? {
    if (label.isBlank()) return "内容为空"
    if (label.length > MAX_LABEL_LENGTH) {
        return "长度 ${label.length} 个字符，超过 $MAX_LABEL_LENGTH 上限"
    }
    var index = 0
    while (index < label.length) {
        val char = label[index]
        if (char.isHighSurrogate()) {
            if (index + 1 >= label.length || !label[index + 1].isLowSurrogate()) {
                return "包含未配对的代理字符 U+%04X".format(char.code)
            }
            if (Character.getType(Character.toCodePoint(char, label[index + 1])) == Character.FORMAT.toInt()) {
                return "包含不可见格式字符 U+%04X".format(Character.toCodePoint(char, label[index + 1]))
            }
            index += 2
        } else {
            if (char.isLowSurrogate()) return "包含未配对的代理字符 U+%04X".format(char.code)
            if (char.isISOControl()) return "包含控制字符 U+%04X".format(char.code)
            if (Character.getType(char) == Character.FORMAT.toInt()) {
                return "包含不可见格式字符 U+%04X".format(char.code)
            }
            index++
        }
    }
    return null
}

private const val MAX_LABEL_LENGTH = 64

/**
 * 插件自己的文案表。
 * 首次启用写入 `dataDirectory/messages.properties`（UTF-8），之后每次启用读取同一文件。
 * 模板只做一次扫描替换，不执行表达式，也不查询任何排行榜或数据库。
 *
 * [labels] 是每个用途的发送者显示名，[constants] 是 `server.name`、`server.provider`
 * 这类由配置提供的变量值；两者都只影响展示，不改变收件人判定。
 */
internal class MessageCatalog private constructor(
    private val texts: Map<TemplateText, String>,
    private val switches: Map<TemplateSwitch, Boolean>,
    private val labels: Map<TemplateText, String>,
    private val constants: Map<String, String>,
    private val logger: Logger,
) {
    fun isEnabled(text: TemplateText): Boolean =
        text.switch?.let { switches.getValue(it) } ?: true

    fun isEnabled(switch: TemplateSwitch): Boolean = switches.getValue(switch)

    /** 该用途在官方聊天里的发送者显示名；宿主还会按同一规则复查。 */
    fun label(text: TemplateText): String = labels.getValue(text)

    /**
     * 按发送者标签把连续的启用模板切成消息块。
     *
     * 标签相同的相邻模板合成一条消息，标签一变就另起一条；因此“只想多一个名字”不会
     * 顺带把整段欢迎拆成多条，反过来也不会让两行不同的规则共用一个名字。
     * 启用期的预算校验用同一个切分口径，不会和运行期漂移。
     */
    fun labelBlocks(parts: List<TemplateText>): List<LabelBlock> = labelBlocksOf(parts, switches, labels)

    /** 一个消息块：同一个发送者标签下按顺序合成的若干模板。 */
    internal data class LabelBlock(val label: String, val parts: List<TemplateText>)

    /** 渲染一条模板；为空或超过宿主消息预算时返回 null 并记录，绝不静默截断。 */
    fun render(text: TemplateText, values: Map<String, String>): String? {
        val rendered = expand(texts.getValue(text), constants + values)
        unicodeProblem(rendered)?.let {
            logger.warning("模板 ${text.key} 替换后${it}，本条消息不发送。")
            return null
        }
        val problem = budgetProblem(rendered)
        if (problem != null) {
            logger.warning("模板 ${text.key} 替换后超出消息限制（$problem），本条消息不发送。")
            return null
        }
        if (rendered.isBlank()) {
            logger.warning("模板 ${text.key} 渲染为空，本条消息不发送。")
            return null
        }
        return rendered
    }

    companion object {
        const val FILE_NAME = "messages.properties"

        /**
         * 大厅欢迎按这个顺序合成消息块；发送端与启用期预算校验共用，避免两处漂移。
         *
         * 逐段校验只能保证每一段单独可用；相邻且标签相同的“启用”项会按顺序 join("\n")
         * 成一个逻辑消息块，因此必须在启用阶段就按最坏替换校验整块预算，否则合法配置会在
         * 玩家进场时被整块拒收（连未超限的段一起丢）。
         */
        val WELCOME_PARTS: List<TemplateText> = listOf(
            TemplateText.WELCOME_PERSONAL,
            TemplateText.WELCOME_START,
            TemplateText.WELCOME_RULES,
            TemplateText.WELCOME_NOTICE,
            TemplateText.WELCOME_LEADERBOARD,
            TemplateText.WELCOME_SUPPORT,
        )

        /** 与运行期同口径的切分：先丢掉未启用模板，再把相邻同标签的合并成一条消息。 */
        private fun labelBlocksOf(
            parts: List<TemplateText>,
            switches: Map<TemplateSwitch, Boolean>,
            labels: Map<TemplateText, String>,
        ): List<LabelBlock> {
            val blocks = mutableListOf<LabelBlock>()
            for (part in parts.filter { text -> text.switch?.let { switches.getValue(it) } ?: true }) {
                val label = labels.getValue(part)
                val last = blocks.lastOrNull()
                if (last != null && last.label == label) {
                    blocks[blocks.lastIndex] = LabelBlock(label, last.parts + part)
                } else {
                    blocks += LabelBlock(label, listOf(part))
                }
            }
            return blocks
        }

        fun load(dataDirectory: Path, logger: Logger): MessageCatalog {
            val file = dataDirectory.resolve(FILE_NAME)
            if (Files.notExists(file)) {
                try {
                    Files.createDirectories(dataDirectory)
                    Files.writeString(file, defaultFileText(), StandardCharsets.UTF_8)
                    logger.info("已创建默认文案配置：${file.toAbsolutePath()}")
                } catch (error: Exception) {
                    throw IllegalStateException("无法创建 room-messages 配置 $file", error)
                }
            }

            val properties = Properties()
            try {
                Files.newBufferedReader(file, StandardCharsets.UTF_8).use { properties.load(it) }
            } catch (error: Exception) {
                throw IllegalStateException("无法按 UTF-8 读取 room-messages 配置 $file", error)
            }

            val problems = mutableListOf<String>()
            // 已经逐段报错的模板不再参与组校验，避免同一处配置错误重复报两遍。
            val invalidTexts = mutableSetOf<String>()
            val switches = TemplateSwitch.entries.associateWith { switch -> parseSwitch(switch, properties, problems) }
            val constants = LinkedHashMap<String, String>()
            for ((key, variable) in CONSTANT_VARIABLES) {
                val fallback = DEFAULT_VALUES.getValue(key).trim()
                val value = (properties.getProperty(key) ?: fallback).trim()
                val problem = constantProblem(value)
                if (problem == null) {
                    constants[variable] = value
                } else {
                    problems += "$key：$problem"
                    constants[variable] = fallback
                }
            }
            val labels = LinkedHashMap<TemplateText, String>()
            for (text in TemplateText.entries) {
                val label = normalize(properties.getProperty(text.labelKey) ?: text.defaultLabel)
                val problem = labelProblem(label)
                val on = text.switch?.let { switches.getValue(it) } ?: true
                when {
                    problem != null && on -> problems += "${text.labelKey}：$problem"
                    problem != null -> logger.warning("标签 ${text.labelKey} 未启用但配置有误：$problem")
                }
                // 标签非法时仍按默认名登记，保证后面合成块时取值不会二次失败。
                labels[text] = if (problem == null) label else text.defaultLabel
            }
            val texts = LinkedHashMap<TemplateText, String>()
            for (text in TemplateText.entries) {
                val raw = normalize(properties.getProperty(text.key) ?: DEFAULT_VALUES.getValue(text.key))
                val on = text.switch?.let { switches.getValue(it) } ?: true
                val problem = templateProblem(raw, text)
                when {
                    problem != null && on -> {
                        problems += "${text.key}：$problem"
                        invalidTexts += text.key
                    }
                    problem != null -> logger.warning("模板 ${text.key} 未启用但配置有误：$problem")
                    on && raw.isBlank() -> {
                        problems += "${text.key}：启用后不能为空"
                        invalidTexts += text.key
                    }
                    on -> budgetProblem(worstCaseRender(raw, text, constants))?.let {
                        problems += "${text.key}：最坏替换后 $it"
                        invalidTexts += text.key
                    }
                }
                texts[text] = raw
            }

            // 合成块预算：同标签块内启用项全部合法时，整块最坏替换后仍必须能作为一条消息发出。
            for (block in labelBlocksOf(WELCOME_PARTS, switches, labels)) {
                if (block.parts.any { it.key in invalidTexts }) continue
                val worstCase = block.parts.joinToString("\n") { text ->
                    worstCaseRender(texts.getValue(text), text, constants)
                }
                budgetProblem(worstCase)?.let { problem ->
                    problems += "${block.parts.joinToString("/") { text -> text.key }} 合成一个消息块后 $problem"
                }
            }

            val known = TemplateSwitch.entries.mapTo(mutableSetOf()) { it.key }
            TemplateText.entries.mapTo(known) { it.key }
            TemplateText.entries.mapTo(known) { it.labelKey }
            known += CONSTANT_VARIABLES.keys
            properties.stringPropertyNames().filterNot { it in known }.sorted()
                .forEach { logger.warning("未知配置项 $it 未被使用") }

            if (problems.isNotEmpty()) {
                throw IllegalStateException("room-messages 配置无效：" + problems.joinToString("；"))
            }
            return MessageCatalog(texts, switches, labels, constants, logger)
        }

        private fun parseSwitch(
            switch: TemplateSwitch,
            properties: Properties,
            problems: MutableList<String>,
        ): Boolean {
            val raw = properties.getProperty(switch.key)?.trim()
            return when {
                raw.isNullOrEmpty() -> DEFAULT_SWITCHES.getValue(switch)
                raw.equals("true", ignoreCase = true) -> true
                raw.equals("false", ignoreCase = true) -> false
                else -> {
                    problems += "${switch.key} 只能是 true 或 false，实际为 \"$raw\""
                    DEFAULT_SWITCHES.getValue(switch)
                }
            }
        }

        private fun normalize(raw: String): String =
            raw.replace("\r\n", "\n").replace('\r', '\n')

        private fun templateProblem(raw: String, text: TemplateText): String? {
            var index = 0
            while (index < raw.length) {
                when (raw[index]) {
                    '{' -> {
                        val close = raw.indexOf('}', index + 1)
                        if (close < 0) return "变量缺少右花括号"
                        val token = raw.substring(index + 1, close)
                        if (token !in text.variables) {
                            val supported = if (text.variables.isEmpty()) {
                                "该模板不接受变量"
                            } else {
                                "只支持 " + text.variables.sorted().joinToString("、") { "{$it}" }
                            }
                            return "未知变量 {$token}，$supported"
                        }
                        index = close + 1
                    }
                    '}' -> return "出现多余的右花括号"
                    else -> index++
                }
            }
            unicodeProblem(raw)?.let { return it }
            return budgetProblem(raw)
        }

        /**
         * 用固定可读样本替换后复查长度与帧数。
         * seconds 按 4 位（3600）、reason 用固定短文，避免启用成功却把必发模板交给宿主判 INVALID_CONTENT。
         */
        private fun worstCaseRender(raw: String, text: TemplateText, constants: Map<String, String>): String =
            expand(raw, text.variables.associateWith { variable -> constants[variable] ?: sampleValue(variable) })

        private fun sampleValue(variable: String): String = when (variable) {
            MessageVariable.NAME -> "示例玩家昵称十六字"
            MessageVariable.NUMBER -> "9999"
            MessageVariable.SECONDS -> "3600"
            MessageVariable.WINNERS -> "获胜玩家甲、获胜玩家乙"
            MessageVariable.LOSERS -> "落败玩家甲、落败玩家乙"
            MessageVariable.REASON -> "未能在期限内确认返厅，请查看服务端日志"
            MessageVariable.SERVER -> "示例服务器名称"
            MessageVariable.PROVIDER -> "示例技术支持"
            else -> "示例"
        }

        /** 展示常量：配置键 → 可写进模板的变量名。值由服主填写，插件不向宿主索取。 */
        private val CONSTANT_VARIABLES: Map<String, String> = linkedMapOf(
            "server.name" to MessageVariable.SERVER,
            "server.provider" to MessageVariable.PROVIDER,
        )

        /** 常量会替换进正文，也会作为发送者名字展示，因此按与标签相同的长度与字符规则校验。 */
        private fun constantProblem(value: String): String? = labelProblem(value)

        /**
         * 单次扫描替换：替换进来的文本不会再被解析，
         * 因此玩家昵称里的 `{number}`、`{seconds}` 等不会被二次展开。
         */
        private fun expand(raw: String, values: Map<String, String>): String {
            val out = StringBuilder(raw.length + 32)
            var index = 0
            while (index < raw.length) {
                val open = raw.indexOf('{', index)
                if (open < 0) {
                    out.append(raw, index, raw.length)
                    break
                }
                out.append(raw, index, open)
                val close = raw.indexOf('}', open + 1)
                if (close < 0) {
                    out.append(raw, open, raw.length)
                    break
                }
                val token = raw.substring(open + 1, close)
                out.append(values[token].orEmpty())
                index = close + 1
            }
            return out.toString()
        }

        private val DEFAULT_SWITCHES: Map<TemplateSwitch, Boolean> = mapOf(
            TemplateSwitch.JOIN_ANNOUNCEMENT to true,
            TemplateSwitch.WELCOME_PERSONAL to true,
            TemplateSwitch.WELCOME_START to true,
            TemplateSwitch.WELCOME_RULES to true,
            TemplateSwitch.WELCOME_NOTICE to false,
            TemplateSwitch.WELCOME_LEADERBOARD to false,
            TemplateSwitch.WELCOME_SUPPORT to true,
            TemplateSwitch.MATCH_JOINED to true,
            TemplateSwitch.MATCH_JOINED_PUBLIC to false,
            TemplateSwitch.MATCH_STARTED to true,
            TemplateSwitch.MATCH_FINISHED to true,
            TemplateSwitch.RETURN_FAILED to true,
            TemplateSwitch.LEFT to true,
        )

        /** 键顺序即默认配置文件的书写顺序。发送者标签的默认值在 [TemplateText.defaultLabel]。 */
        private val DEFAULT_VALUES: Map<String, String> = linkedMapOf(
            "server.name" to "TServer",
            "server.provider" to "TKZH",
            "join.announcement.enabled" to "true",
            "join.announcement.text" to "{name} 加入了房间。",
            "welcome.personal.enabled" to "true",
            "welcome.personal.text" to "欢迎 {name} 加入 {server}。",
            "welcome.start.enabled" to "true",
            "welcome.start.text" to "开始规则：准备就绪后，房主可以开始对局。",
            "welcome.rules.enabled" to "true",
            "welcome.rules.text" to "基本规则：公平游戏，请勿刷屏或恶意退出。",
            "welcome.notice.enabled" to "false",
            "welcome.notice.text" to "服务器公告：暂无。",
            "welcome.leaderboard.enabled" to "false",
            "welcome.leaderboard.text" to "排行榜：当前未接入排行榜数据源。",
            "welcome.support.enabled" to "true",
            "welcome.support.text" to "技术支持：此服以 {server} 框架开发，由 {provider} 提供技术支持。",
            "match.joined.enabled" to "true",
            "match.joined.text" to "你已接入进行中的对局。",
            "match.joined.public.enabled" to "false",
            "match.joined.public.text" to "{name} 接入了进行中的对局。",
            "match.started.enabled" to "true",
            "match.started.text" to "第 {number} 局已开始。",
            "match.finished.enabled" to "true",
            "match.finished.official.text" to "官方结果：{winners} 获胜，{losers} 落败。",
            "match.finished.inferred.text" to "标准淘汰规则推断：{winners} 获胜，{losers} 落败。",
            "match.finished.official.no_survivor.text" to "官方结果：本局没有存活队伍。",
            "match.finished.inferred.no_survivor.text" to "标准淘汰规则推断：本局没有存活队伍。",
            "return.started.text" to "房主/管理员请求返厅，{seconds} 秒后返回战役室。",
            "return.started.immediate.text" to "房主/管理员请求返厅，立即返回战役室。",
            "return.completed.text" to "已返回战役室，可以准备下一局。",
            "return.failed.enabled" to "true",
            "return.failed.text" to "返回战役室失败：{reason}。",
            "left.enabled" to "true",
            "left.lobby.text" to "{name} 离开了房间。",
            "left.match.text" to "{name} 离开了对局（可能已断线）。",
        )

        private data class Section(val comment: List<String>, val keys: List<String>)

        private val SECTIONS: List<Section> = listOf(
            Section(
                listOf(
                    "服务器展示名：写进 {server}、{provider}，也用于欢迎文案里的服务器名。",
                    "只是文案，不代表任何认证身份。",
                ),
                listOf("server.name", "server.provider"),
            ),
            Section(
                listOf("大厅入场短公告（全房，绿色）"),
                listOf("join.announcement.enabled", "join.announcement.text"),
            ),
            Section(
                listOf(
                    "个人欢迎（只发给本人）。每项一个 label 一个 text；",
                    "相邻且 label 相同的启用项合成一条消息，label 一变就另起一条。",
                    "预设全用 SERVER、段落名写在正文里，一次进房只发一条私信加一条全房公告；",
                    "想让某段用别的发送名就改它的 label，代价是每次进房多占一条发送配额。",
                    "改名不能留空，也不能含换行或控制字符；开关 false 表示不发送该项。",
                ),
                listOf(
                    "welcome.personal.enabled",
                    "welcome.personal.label",
                    "welcome.personal.text",
                    "welcome.start.enabled",
                    "welcome.start.label",
                    "welcome.start.text",
                    "welcome.rules.enabled",
                    "welcome.rules.label",
                    "welcome.rules.text",
                    "welcome.notice.enabled",
                    "welcome.notice.label",
                    "welcome.notice.text",
                    "welcome.leaderboard.enabled",
                    "welcome.leaderboard.label",
                    "welcome.leaderboard.text",
                    "welcome.support.enabled",
                    "welcome.support.label",
                    "welcome.support.text",
                ),
            ),
            Section(
                listOf("局内接入（本人短提示；公开通知默认关闭）"),
                listOf(
                    "match.joined.enabled",
                    "match.joined.text",
                    "match.joined.public.enabled",
                    "match.joined.public.text",
                ),
            ),
            Section(
                listOf("开局与结果（结果按来源区分，不触发返厅或积分）"),
                listOf(
                    "match.started.enabled",
                    "match.started.text",
                    "match.finished.enabled",
                    "match.finished.official.text",
                    "match.finished.inferred.text",
                    "match.finished.official.no_survivor.text",
                    "match.finished.inferred.no_survivor.text",
                ),
            ),
            Section(
                listOf("返厅：倒计时与完成模板是必需项，不能关闭"),
                listOf(
                    "return.started.text",
                    "return.started.immediate.text",
                    "return.completed.text",
                    "return.failed.enabled",
                    "return.failed.text",
                ),
            ),
            Section(
                listOf("离开房间/对局（短提示，可统一关闭）"),
                listOf("left.enabled", "left.lobby.text", "left.match.text"),
            ),
        )

        private fun defaultFileText(): String {
            val builder = StringBuilder()
            builder.append("# TServer Room Messages 默认文案（UTF-8）。\n")
            builder.append("# 首次启动生成，重启后读取；开关只能是 true 或 false。\n")
            builder.append("# 已存在的文件不会被改写：升级后要的新行请自己补上，缺项按下面的默认值处理。\n")
            builder.append("# 模板只支持本用途声明的有限变量，按一次扫描替换，昵称里的 {name} 不会被再次展开。\n")
            builder.append("# label 是官方聊天里的发送者显示名（不是认证身份），最长 $MAX_LABEL_LENGTH 个字符；\n")
            builder.append("# 相邻且 label 相同的启用模板会合成一条消息，label 不同就另起一条。\n")
            builder.append("# 每多一种 label 就多发一条消息；宿主对发送频率有限额，拆分过多时队尾可能被丢弃。\n")
            builder.append("# 每行最多 ${MessageBudget.MAX_FRAME_LENGTH} 字符，整条消息最多 ${MessageBudget.MAX_FRAMES} 行")
            builder.append("且不超过 ${MessageBudget.MAX_TEXT_LENGTH} 字符；\n")
            builder.append("# 替换后超限的消息会被拒绝并记录日志，不会静默截断。\n")
            builder.append("# 返厅倒计时与返回完成模板为必需项，不能关闭。\n")
            for (section in SECTIONS) {
                builder.append('\n')
                section.comment.forEach { builder.append("# ").append(it).append('\n') }
                for (key in section.keys) {
                    builder.append(key).append('=').append(escape(defaultFor(key))).append('\n')
                }
            }
            return builder.toString()
        }

        /** 生成默认文件时的取值：普通键查 [DEFAULT_VALUES]，`.label` 键查模板自带的默认标签。 */
        private fun defaultFor(key: String): String =
            TemplateText.entries.firstOrNull { it.labelKey == key }?.defaultLabel ?: DEFAULT_VALUES.getValue(key)

        private fun escape(value: String): String =
            value.replace("\\", "\\\\").replace("\n", "\\n")
    }
}
