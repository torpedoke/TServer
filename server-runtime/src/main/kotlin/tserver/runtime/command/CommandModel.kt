package tserver.runtime.command

import tserver.game.MatchGeneration
import tserver.game.PlayerId
import tserver.game.SessionId

/** 由可信入口建立；这是内部 API，不能直接反序列化客户端提交的角色。 */
sealed interface CommandSource {
    val key: String
    data object Console : CommandSource { override val key = "console" }
    data class Player(val id: PlayerId) : CommandSource { override val key = "player:${id.value}" }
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
)

/** 两次调用：接收前、执行前。实现者必须检查实时权限与来源是否仍有效。 */
fun interface CommandPermissionPolicy {
    fun allows(invocation: CommandInvocation, permission: String): Boolean
}

/** 会话代次、关闭状态等执行条件；返回 null 表示仍可执行。 */
fun interface CommandExecutionGuard {
    fun rejection(invocation: CommandInvocation): CommandMessage?
}

/** 查询型参数只读快照或目录；不得加载引擎或改变状态。 */
fun interface CommandArgumentType<T> {
    fun parse(text: String, invocation: CommandInvocation): ArgumentResult<T>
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
)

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
    val text = CommandArgumentType<String> { text, _ -> ArgumentResult.Value(text) }
    val boolean = CommandArgumentType<Boolean> { text, _ ->
        when (text.lowercase(java.util.Locale.ROOT)) {
            "true" -> ArgumentResult.Value(true)
            "false" -> ArgumentResult.Value(false)
            else -> ArgumentResult.Invalid("需要 true 或 false")
        }
    }
    fun decimal(min: Double = -Double.MAX_VALUE, max: Double = Double.MAX_VALUE): CommandArgumentType<Double> {
        require(min.isFinite() && max.isFinite() && min <= max)
        return CommandArgumentType { text, _ ->
            text.toDoubleOrNull()?.takeIf { it.isFinite() && it in min..max }?.let { ArgumentResult.Value(it) }
                ?: ArgumentResult.Invalid("需要 $min 到 $max 之间的有限数字")
        }
    }
    fun integer(min: Int = Int.MIN_VALUE, max: Int = Int.MAX_VALUE): CommandArgumentType<Int> {
        require(min <= max)
        return CommandArgumentType { text, _ ->
            text.toIntOrNull()?.takeIf { it in min..max }?.let { ArgumentResult.Value(it) }
                ?: ArgumentResult.Invalid("需要 $min 到 $max 之间的整数")
        }
    }
    fun <T> choices(values: Map<String, T>): CommandArgumentType<T> {
        require(values.isNotEmpty())
        val copy = values.toMap()
        return CommandArgumentType { text, _ ->
            if (copy.containsKey(text)) ArgumentResult.Value(copy.getValue(text))
            else ArgumentResult.Invalid("可选值：${copy.keys.joinToString()}")
        }
    }
}
