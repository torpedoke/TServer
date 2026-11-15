package tserver.runtime.command

import tserver.game.MatchGeneration
import tserver.game.PlayerId
import tserver.game.SessionId

enum class CommandDomain { HOST, ROOM }

enum class CommandSourceKind { CONSOLE, PLAYER }

/** 由可信入口建立；这是内部 API，不能直接反序列化客户端提交的角色。 */
sealed interface CommandSource {
    val key: String
    val kind: CommandSourceKind

    data object Console : CommandSource {
        override val key = "console"
        override val kind = CommandSourceKind.CONSOLE
    }

    data class Player(val id: PlayerId) : CommandSource {
        override val key = "player:${id.value}"
        override val kind = CommandSourceKind.PLAYER
    }
}

data class CommandScope(val sessionId: SessionId, val generation: MatchGeneration)

/** 定向接收者；目标离线时丢弃或记录，不允许退回公共广播。 */
fun interface CommandReply { fun send(message: CommandMessage) }

enum class CommandStatus { ACCEPTED, SUCCESS, UNKNOWN_COMMAND, INVALID_ARGUMENT, DENIED, BUSY, STALE, FAILED }
data class CommandMessage(val status: CommandStatus, val text: String)

data class CommandInvocation(
    val source: CommandSource,
    val scope: CommandScope?,
    val reply: CommandReply,
    val rawText: String? = null,
    val inputSequence: Long? = null,
)

/** 两次调用：接收前、执行前。实现者必须检查实时权限与来源是否仍有效。 */
fun interface CommandPermissionPolicy {
    fun allows(invocation: CommandInvocation, permission: String): Boolean
}

/** 会话代次、关闭状态等执行条件；返回 null 表示仍可执行。 */
fun interface CommandExecutionGuard {
    fun rejection(invocation: CommandInvocation): CommandMessage?
    fun rejection(invocation: CommandInvocation, definition: CommandDefinition): CommandMessage? = rejection(invocation)
}

/** 查询型参数只读快照或目录；不得加载引擎或改变状态。 */
fun interface CommandArgumentType<T> {
    fun parse(text: String, invocation: CommandInvocation): ArgumentResult<T>

    /** 诊断与用法中显示的简短类型名；自定义类型应覆盖，避免一律显示「文本」。 */
    val label: String get() = "文本"

    /** 合法的示例值；没有时诊断退回命令级示例。 */
    val example: String? get() = null
}

sealed interface ArgumentResult<out T> {
    data class Value<T>(val value: T) : ArgumentResult<T>
    data class Invalid(val message: String) : ArgumentResult<Nothing>
}

class CommandArgument<T> internal constructor(
    val name: String,
    internal val type: CommandArgumentType<T>,
    internal val optional: Boolean,
    internal val remaining: Boolean,
    internal val missing: () -> T,
    internal val purpose: String?,
    internal val example: String?,
) {
    /** 诊断中显示的类型，例如「整数」「选项（skirmish | custom）」。 */
    val typeLabel: String get() = type.label

    /** 参数值示例，优先使用命令声明的示例。 */
    val sample: String? get() = example ?: type.example
}

class CommandContext internal constructor(
    val invocation: CommandInvocation,
    private val arguments: Map<CommandArgument<*>, Any?>,
) {
    @Suppress("UNCHECKED_CAST")
    operator fun <T> get(argument: CommandArgument<T>): T {
        require(arguments.containsKey(argument)) { "参数不属于当前命令" }
        return arguments[argument] as T
    }
}

object CommandTypes {
    val text: CommandArgumentType<String> = object : CommandArgumentType<String> {
        override fun parse(text: String, invocation: CommandInvocation) = ArgumentResult.Value(text)
    }
    val boolean: CommandArgumentType<Boolean> = object : CommandArgumentType<Boolean> {
        override fun parse(text: String, invocation: CommandInvocation) =
            when (text.lowercase(java.util.Locale.ROOT)) {
                "true" -> ArgumentResult.Value(true)
                "false" -> ArgumentResult.Value(false)
                else -> ArgumentResult.Invalid("需要 true 或 false")
            }

        override val label = "布尔值（true/false）"
        override val example = "true"
    }

    fun decimal(min: Double = -Double.MAX_VALUE, max: Double = Double.MAX_VALUE): CommandArgumentType<Double> {
        require(min.isFinite() && max.isFinite() && min <= max)
        val label = decimalLabel(min, max)
        return object : CommandArgumentType<Double> {
            override fun parse(text: String, invocation: CommandInvocation) =
                text.toDoubleOrNull()?.takeIf { it.isFinite() && it in min..max }?.let { ArgumentResult.Value(it) }
                    ?: ArgumentResult.Invalid("需要 $label")

            override val label = label
            override val example = decimalExample(min, max)
        }
    }

    fun integer(min: Int = Int.MIN_VALUE, max: Int = Int.MAX_VALUE): CommandArgumentType<Int> {
        require(min <= max)
        val label = integerLabel(min, max)
        return object : CommandArgumentType<Int> {
            override fun parse(text: String, invocation: CommandInvocation) =
                text.toIntOrNull()?.takeIf { it in min..max }?.let { ArgumentResult.Value(it) }
                    ?: ArgumentResult.Invalid("需要 $label")

            override val label = label
            override val example = integerExample(min, max)
        }
    }

    /** 有界整数秒，可在数字后追加 s/S；用于插件声明的延迟参数。 */
    fun integerSeconds(min: Int = 0, max: Int = 3600): CommandArgumentType<Int> {
        require(min >= 0 && min <= max)
        val label = if (min == 0 && max == 3600) "0 到 3600 的整数秒（可带 s）"
        else "$min 到 $max 的整数秒（可带 s）"
        return object : CommandArgumentType<Int> {
            override fun parse(text: String, invocation: CommandInvocation): ArgumentResult<Int> {
                if (!text.matches(SECONDS_PATTERN)) return ArgumentResult.Invalid("需要 $label")
                val value = text.removeSuffix("s").removeSuffix("S").toIntOrNull()
                return value?.takeIf { it in min..max }?.let { ArgumentResult.Value(it) }
                    ?: ArgumentResult.Invalid("需要 $label")
            }

            override val label = label
            override val example = if (5 in min..max) "5s" else "${min}s"
        }
    }

    fun <T> choices(values: Map<String, T>, ignoreCase: Boolean = false): CommandArgumentType<T> {
        require(values.isNotEmpty())
        val copy = values.toMap()
        val lookup = if (ignoreCase) copy.entries.associate { it.key.lowercase(java.util.Locale.ROOT) to it.value }
        else copy
        if (ignoreCase) require(lookup.size == copy.size) { "选项忽略大小写时不能重名" }
        val label = "选项（${choiceNames(copy.keys)}）"
        return object : CommandArgumentType<T> {
            override fun parse(text: String, invocation: CommandInvocation): ArgumentResult<T> {
                val value = if (ignoreCase) lookup[text.lowercase(java.util.Locale.ROOT)] else lookup[text]
                return if (value != null) ArgumentResult.Value(value)
                else ArgumentResult.Invalid("可选值：${copy.keys.joinToString("、")}")
            }

            override val label = label
            override val example = copy.keys.first()
        }
    }

    private fun integerLabel(min: Int, max: Int): String = when {
        min == Int.MIN_VALUE && max == Int.MAX_VALUE -> "整数"
        min == Int.MIN_VALUE -> "不大于 $max 的整数"
        max == Int.MAX_VALUE -> "$min 起的整数"
        min == max -> "整数 $min"
        else -> "$min 到 $max 之间的整数"
    }

    private fun integerExample(min: Int, max: Int): String = when {
        min != Int.MIN_VALUE -> min.toString()
        0 in min..max -> "0"
        max != Int.MAX_VALUE -> max.toString()
        else -> "1"
    }

    private fun decimalLabel(min: Double, max: Double): String = when {
        min == -Double.MAX_VALUE && max == Double.MAX_VALUE -> "数字"
        min == -Double.MAX_VALUE -> "不大于 ${number(max)} 的数字"
        max == Double.MAX_VALUE -> "${number(min)} 起的数字"
        min == max -> "数字 ${number(min)}"
        else -> "${number(min)} 到 ${number(max)} 之间的数字"
    }

    private fun decimalExample(min: Double, max: Double): String = when {
        min != -Double.MAX_VALUE -> number(min)
        0.0 in min..max -> "0"
        max != Double.MAX_VALUE -> number(max)
        else -> "1"
    }

    private fun number(value: Double): String =
        if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString()

    private fun choiceNames(keys: Set<String>): String =
        keys.take(6).joinToString(" | ") + if (keys.size > 6) " | …" else ""

    private val SECONDS_PATTERN = Regex("[0-9]+[sS]?")
}

/**
 * 先按声明类型校验，再把原始字符串交给插件。
 * 插件 API 仍收到未改写的参数，保留自身解析的防御性。
 */
internal fun <T> CommandArgumentType<T>.validatedRawText(): CommandArgumentType<String> =
    object : CommandArgumentType<String> {
        override fun parse(text: String, invocation: CommandInvocation): ArgumentResult<String> =
            when (val result = this@validatedRawText.parse(text, invocation)) {
                is ArgumentResult.Value -> ArgumentResult.Value(text)
                is ArgumentResult.Invalid -> result
            }

        override val label get() = this@validatedRawText.label
        override val example get() = this@validatedRawText.example
    }
