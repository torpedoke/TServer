package tserver.api

import java.nio.file.Path
import java.util.logging.Logger

interface Plugin {
    fun onEnable(context: PluginContext)
    fun onDisable() {}
}

interface PluginContext {
    val dataDirectory: Path
    val logger: Logger
    val commands: PluginCommands
    val messages: PluginMessages get() = error("宿主未提供插件消息服务")
    val events: PluginEvents get() = error("宿主未提供房间事件服务")
}

fun interface Registration : AutoCloseable { override fun close() }

enum class CommandAccess { EVERYONE, ROOM_CONTROLLER, CONSOLE }
enum class RoomPhase { LOBBY, IN_MATCH }

/**
 * 公共插件参数的最小宿主可校验类型。
 *
 * 参数值仍以原始字符串交给插件；类型只用于宿主预校验、用法和错误提示。
 */
enum class TextArgumentType(val label: String, val example: String?) {
    TEXT("文本", null),
    INTEGER_SECONDS("0 到 3600 的整数秒（可带 s）", "5s"),
}

/** 当前公共参数能力为字符串、有限选项及少量有界类型；由宿主解析、校验并生成用法。 */
data class TextArgument(
    val name: String,
    val choices: Set<String> = emptySet(),
    val optional: Boolean = false,
    val defaultValue: String? = null,
    val type: TextArgumentType = TextArgumentType.TEXT,
    val purpose: String? = null,
    val example: String? = null,
)

data class PluginCommand(
    val name: String,
    val description: String,
    val access: CommandAccess,
    val phases: Set<RoomPhase>,
    val aliases: List<String> = emptyList(),
    val arguments: List<TextArgument> = emptyList(),
    val examples: List<String> = emptyList(),
)

enum class ReplyStatus { SUCCESS, ACCEPTED, REJECTED }
data class CommandResponse(val status: ReplyStatus, val text: String)

fun interface PluginCommandHandler { fun execute(call: CommandCall): CommandResponse }

interface PluginCommands {
    fun register(command: PluginCommand, handler: PluginCommandHandler): Registration
}

/** 宿主建立的本次调用上下文；room 绑定真实来源、代次、插件有效期和执行线程。 */
interface CommandCall {
    fun argument(name: String): String?
    val room: RoomActions
}

enum class RoomReturnResult { ACCEPTED, WRONG_PHASE, NOT_ALLOWED, STALE, INVALID_ARGUMENT, UNAVAILABLE, FAILED }

interface RoomActions {
    /** delaySeconds 为 0–3600 的整数秒；0 立即处理。ACCEPTED 不代表已完成。 */
    fun requestReturnToLobby(delaySeconds: Int = 0): RoomReturnResult
}
