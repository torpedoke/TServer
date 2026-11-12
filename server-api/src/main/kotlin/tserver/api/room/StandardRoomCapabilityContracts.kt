package tserver.api.room

import tserver.api.RoomStartResult
import tserver.api.application.RoomContext
import tserver.api.application.RoomPlayer
import tserver.room.ConnectionRef
import tserver.room.RedirectEndpoint
import tserver.room.RedirectSubmission
import tserver.room.RoomCapabilityId
import tserver.room.RoomResult
import java.util.Collections

/**
 * P1/P2/P3 标准能力的固定公共接口；实现位于 server-api 父加载器，所有插件子加载器共享，
 * 消除“同名但不是同一个 Class”的绑定问题。标准能力 ID 不允许绑定到其他接口。
 *
 * 所有方法只在所属房间编排线程调用，不阻塞、不等待 IO；查询只读宿主缓存，
 * 不提供破坏性 drain，因此同一能力可以有多个消费者。
 */

/** 已完成注册的连接；只读快照，消费者自行比较前后两次结果得到进出事件。 */
interface RoomConnectionCapability {
    /** null 表示后端未就绪；空列表表示当前没有连接。 */
    fun connections(): List<ConnectionRef>?

    /** 由宿主主动断开；Value 只表示已提交关闭，不证明客户端已收到。 */
    fun disconnect(connection: ConnectionRef, reason: RoomDisconnectReason): RoomResult<Unit>
}

enum class RoomDisconnectReason { CANCELLED, EXPIRED, POLICY, SHUTDOWN }

/** 单个问题的输入限制；超限回答不交付正文，票据以 REJECTED_INPUT 关闭。 */
data class RoomAnswerLimits(val maxChars: Int = 256, val maxUtf8Bytes: Int = 1024) {
    init {
        require(maxChars in 1..4096) { "Invalid answer character limit" }
        require(maxUtf8Bytes in 1..16384) { "Invalid answer byte limit" }
    }
}

data class RoomQuestionPrompt(val text: String, val limits: RoomAnswerLimits = RoomAnswerLimits()) {
    init { require(text.isNotEmpty() && text.length <= 4096) { "Invalid question text" } }
}

/**
 * 提问方持有的不透明票据；值由提供者随机生成，不复用、不回绕。
 * 线协议上的 questionId 是提供者内部细节，不进入票据。
 */
class RoomQuestionTicket(val connection: ConnectionRef, val value: String) {
    init { require(value.length in 1..128) { "Invalid question ticket" } }
    override fun equals(other: Any?): Boolean =
        other is RoomQuestionTicket && connection == other.connection && value == other.value
    override fun hashCode(): Int = 31 * connection.hashCode() + value.hashCode()
    override fun toString(): String = "RoomQuestionTicket(<redacted>)"
}

sealed interface RoomQuestionSubmission {
    /** 已进入本连接的有界发送队列，不证明客户端显示了弹窗。 */
    data class Asked(val ticket: RoomQuestionTicket) : RoomQuestionSubmission
    data class Rejected(val reason: RoomQuestionFailure) : RoomQuestionSubmission
}

enum class RoomQuestionFailure {
    /** 连接不存在、已断开或已提交跳转。 */
    STALE_CONNECTION,
    /** 同一连接同时只允许一个未回答的问题；先 withdraw 或等待回答。 */
    QUESTION_OUTSTANDING,
    QUEUE_FULL,
    /** 线协议 questionId 已耗尽；提供者应安全断开该连接。 */
    IDS_EXHAUSTED,
    NOT_READY,
}

sealed interface RoomQuestionState {
    data object Pending : RoomQuestionState

    /** 原样回答，不做 trim 或归一化；正文不进入 toString 和日志。只交付一次。 */
    class Answered(val text: String) : RoomQuestionState {
        override fun toString(): String = "Answered(<redacted>, length=${text.length})"
    }

    data class Closed(val reason: RoomQuestionClosure) : RoomQuestionState
}

enum class RoomQuestionClosure {
    WITHDRAWN,
    DISCONNECTED,
    /** 回答超过限制或包含不允许的字符；正文已丢弃。 */
    REJECTED_INPUT,
    /** 连接已提交跳转，迟到的回答不再交付。 */
    REDIRECTED,
    /** 票据不属于本房间实例、已交付过或从未发出。 */
    UNKNOWN_TICKET,
}

/**
 * 服务端问答：每条连接最多一个未回答问题，回答按票据关联。
 * 服务端无法远程关闭客户端弹窗；withdraw 只让迟到回答失效。
 */
interface RoomQuestionCapability {
    fun ask(connection: ConnectionRef, prompt: RoomQuestionPrompt): RoomQuestionSubmission

    /** Answered 与 Closed 只交付一次，之后同一票据返回 Closed(UNKNOWN_TICKET)。 */
    fun poll(ticket: RoomQuestionTicket): RoomQuestionState

    fun withdraw(ticket: RoomQuestionTicket)
}

/** 单次跳转发包；Submitted 不证明目标已接纳，Unknown 时禁止盲目重发。 */
interface RoomRedirectCapability {
    /** 提交后本连接不再接受新问题，未回答的问题以 REDIRECTED 关闭。 */
    fun redirect(connection: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission
}

/** 存在即表示本房间装载了游戏引擎；类型约束据此禁止 EntryRoom 获得它。 */
interface RoomGameEngineCapability

enum class RoomGamePhase { LOADING, LOBBY, IN_MATCH, ENDING, DESTROYED }

/**
 * 编排线程最近一次发布的权威游戏事实；context 为 null 表示尚未加载会话。
 * players 为已发布名册中的非旁观者数量；quality 不是 FRESH 时不能当作“无人”。
 */
data class RoomGameState(
    val context: RoomContext?,
    val phase: RoomGamePhase,
    val players: Int,
    val quality: tserver.room.RoomSampleQuality,
)

interface RoomAuthoritativeGameCapability {
    fun state(): RoomGameState
}

/** 开局走与房主、控制台相同的统一门控（阶段、权限账本、ModSync）。 */
interface RoomStartGameCapability {
    fun requestStart(expected: RoomContext): RoomStartResult
}

/** 首版为标记接口；P4 拆分聊天、消息、命令和原版 UI 时补充方法。 */
interface RoomBattleRoomCapability

interface RoomRosterCapability {
    /** null 表示未采样或采样失败；不触发引擎采样。 */
    fun players(): List<RoomPlayer>?
}

interface RoomPlayerChatCapability
interface RoomServerMessagesCapability
interface RoomCommandsCapability
interface RoomNativeUiActionsCapability
interface RoomRoomOptionsCapability
interface RoomMapsCapability

/** 标准能力 ID 与固定契约的绑定表；装配器据此拒绝非标准接口的绑定。 */
object StandardRoomCapabilityContracts {
    val CONNECTION = key<RoomConnectionCapability>("core.connection")
    val QUESTION = key<RoomQuestionCapability>("core.question")
    val REDIRECT = key<RoomRedirectCapability>("core.redirect")
    val CONNECTION_IDENTITY = key<RoomConnectionIdentityCapability>("core.connection.identity")
    val AUTHENTICATION = key<RoomAuthenticationCapability>("core.connection.authentication")
    val ENTRY_ROUTING = key<RoomEntryRoutingCapability>("core.entry.routing")
    val GAME_ENGINE = key<RoomGameEngineCapability>("core.game.engine")
    val AUTHORITATIVE_GAME = key<RoomAuthoritativeGameCapability>("core.game.authoritative")
    val START_GAME = key<RoomStartGameCapability>("core.game.start")
    val BATTLEROOM = key<RoomBattleRoomCapability>("core.battleroom")
    val ROSTER = key<RoomRosterCapability>("core.roster")
    val PLAYER_CHAT = key<RoomPlayerChatCapability>("core.chat.player")
    val SERVER_MESSAGES = key<RoomServerMessagesCapability>("core.messages")
    val COMMANDS = key<RoomCommandsCapability>("core.commands")
    val NATIVE_UI_ACTIONS = key<RoomNativeUiActionsCapability>("core.ui.actions")
    val ROOM_OPTIONS = key<RoomRoomOptionsCapability>("core.room.options")
    val MAPS = key<RoomMapsCapability>("core.maps")

    val bindings: Map<RoomCapabilityId, RoomCapabilityKey<*>> = Collections.unmodifiableMap(listOf(
        CONNECTION, QUESTION, REDIRECT, CONNECTION_IDENTITY, AUTHENTICATION, ENTRY_ROUTING, GAME_ENGINE, AUTHORITATIVE_GAME, START_GAME, BATTLEROOM,
        ROSTER, PLAYER_CHAT, SERVER_MESSAGES, COMMANDS, NATIVE_UI_ACTIONS, ROOM_OPTIONS, MAPS,
    ).associateByTo(linkedMapOf()) { it.id })

    /** 标准能力 ID 必须使用这里绑定的契约；返回 null 表示自定义能力，不受限。 */
    fun standardContractFor(id: RoomCapabilityId): RoomCapabilityKey<*>? = bindings[id]

    /** Component dependencies need the same explicit consume grant as direct plugin lookups. */
    fun requiresExplicitConsumeGrant(id: RoomCapabilityId): Boolean = id == AUTHENTICATION.id || id == ENTRY_ROUTING.id

    private inline fun <reified T : Any> key(id: String): RoomCapabilityKey<T> =
        RoomCapabilityKey(RoomCapabilityId(id), T::class.java)
}
