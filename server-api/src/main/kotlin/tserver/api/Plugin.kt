package tserver.api

import tserver.api.gameplay.PluginGameplay
import tserver.api.service.PluginServiceLookup
import java.nio.file.Path
import java.util.logging.Logger

interface Plugin {
    /** 在宿主线程执行；只做有界注册，不在回调中等待文件、网络、数据库或 Future。 */
    fun onEnable(context: PluginContext)
    fun onDisable() {}
}

interface PluginContext {
    /** 组合式房间宿主尚未接入时明确返回 Unsupported。 */
    val roomCapabilities: tserver.api.room.PluginRoomCapabilities get() = tserver.api.room.PluginRoomCapabilities.Unsupported
    /** 可选的资源归属入口；组合式房间宿主在插件停用时逆序释放。 */
    val resources: tserver.api.application.PluginResources get() = error("宿主未提供插件资源归属能力")
    val roomView: tserver.api.room.PluginRoomView get() = tserver.api.room.PluginRoomView.Unsupported
    val scheduler: tserver.api.schedule.PluginScheduler get() = tserver.api.schedule.PluginScheduler.Unsupported
    val unitOperations: tserver.api.gameplay.PluginUnitOperations get() = tserver.api.gameplay.PluginUnitOperations.Unsupported
    val io: tserver.api.io.PluginIo get() = tserver.api.io.PluginIo.Unsupported
    val storage: tserver.api.storage.PluginStorage get() = tserver.api.storage.PluginStorage.Unsupported
    /** 宿主中介的官方服务发现；未接线时返回空目录。 */
    val services: PluginServiceLookup get() = PluginServiceLookup.Unsupported
    val dataDirectory: Path
    val logger: Logger
    val commands: PluginCommands
    val messages: PluginMessages get() = error("宿主未提供插件消息服务")
    val events: PluginEvents get() = error("宿主未提供房间事件服务")
    val announcements: PluginAnnouncements get() = error("宿主未提供返厅提示接管服务")
    val roomAutomation: PluginRoomAutomation get() = error("宿主未提供房间自动化服务")

    /**
     * 对局单位读写。宿主未装配该能力时，默认实现只返回 UNSUPPORTED。
     * 宿主已装配但写入白名单为空时仍可读取；actionIds 只列当时可用的白名单 action，
     * submit 返回 NOT_AUTHORIZED。
     */
    val gameplay: PluginGameplay get() = PluginGameplay.Unsupported
}

fun interface Registration : AutoCloseable { override fun close() }

/** DEBUG 独立于房主权限：默认仅控制台，宿主可显式允许当前房主用于受控调试。 */
enum class CommandAccess { EVERYONE, ROOM_CONTROLLER, CONSOLE, DEBUG }
enum class RoomPhase { LOBBY, IN_MATCH }

/**
 * 公共插件参数的最小宿主可校验类型。
 *
 * 参数值仍以原始字符串交给插件；类型只用于宿主预校验、用法和错误提示。
 */
enum class TextArgumentType(val label: String, val example: String?) {
    TEXT("文本", null),
    INTEGER_SECONDS("0 到 3600 的整数秒（可带 s）", "5s"),
    NON_NEGATIVE_INTEGER("非负整数", "0"),
    POSITIVE_INTEGER("正整数", "1"),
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

/**
 * 本次玩家命令的真实来源快照。由宿主根据当前已认证连接建立，插件不能提交或伪造。
 * [target] 只用于给当前连接定向回执/私信，重连后旧目标失效。
 * 控制台命令没有此对象（[CommandCall.actor] 为 null）。
 */
data class CommandActor(
    val playerId: String,
    val name: String,
    val slot: Int,
    val team: Int?,
    val controller: Boolean,
    val target: MessageTarget?,
    val participantId: String?,
    /** 客户端指纹（packet 110 的 networkClientId）；控制台、AI 或旧宿主为 null。 */
    val clientFingerprint: String? = null,
)

/** 宿主线程短回调，不在 execute 中等待数据库、文件或网络；写操作仍由宿主重新校验。 */
fun interface PluginCommandHandler { fun execute(call: CommandCall): CommandResponse }

interface PluginCommands {
    fun register(command: PluginCommand, handler: PluginCommandHandler): Registration
}

/** 宿主建立的本次调用上下文；room 绑定真实来源、代次、插件有效期和执行线程。 */
interface CommandCall {
    fun argument(name: String): String?
    val room: RoomActions

    /** 玩家来源快照；控制台或旧宿主为 null。仅供展示与当前连接定向回复。 */
    val actor: CommandActor? get() = null
}

enum class RoomReturnResult { ACCEPTED, WRONG_PHASE, NOT_ALLOWED, STALE, INVALID_ARGUMENT, UNAVAILABLE, FAILED }

enum class RoomHostTransferResult { ACCEPTED, WRONG_PHASE, NOT_ALLOWED, STALE, UNSUPPORTED, FAILED }

interface RoomActions {
    /** delaySeconds 为 0–3600 的整数秒；0 立即处理。ACCEPTED 不代表已完成。 */
    fun requestReturnToLobby(delaySeconds: Int = 0): RoomReturnResult

    /**
     * 把房主让给本次命令的玩家来源（如 `.afk` 夺权）。只允许玩家来源，控制台返回 NOT_ALLOWED。
     * 只在战役室生效；宿主校验目标仍在线的真人与当前代次后执行。
     * 成功后的手动房主优先于自动选主，直到该玩家离开战役室，避免被轮询改回。
     * ACCEPTED 只代表已提交，以之后的房间控制者事实为准。
     */
    fun requestControllerTransfer(): RoomHostTransferResult = RoomHostTransferResult.UNSUPPORTED
}
