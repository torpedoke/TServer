package tserver.api.application

import java.util.Collections
import java.time.Instant

/** 每次 worker 启动重新生成 applicationId；revision 由宿主维护，调用者不能推进。 */
data class HostContext(val applicationId: String, val revision: Long)
data class RoomContext(val sessionId: String, val generation: Long)

enum class ApplicationState { STARTING, READY, STOPPING, FAILED }
enum class RoomState { OPENING, LOBBY, IN_MATCH, CLOSING, CLEANUP_FAILED }
enum class ApplicationProblemKind { APPLICATION_STARTUP, ROOM_OPEN, ROOM_CLEANUP, INTERNAL }
data class ApplicationProblem(val kind: ApplicationProblemKind, val message: String)

data class RoomPlayer(
    val playerId: String,
    val joinSequence: Long,
    val name: String,
    val controller: Boolean,
    val spectator: Boolean,
)

/** 房间循环采样后发布的单位基础字段；不包含官方对象，也不会在 HTTP 线程重新读取引擎。 */
data class RoomUnit(
    val unitId: Long,
    val typeKey: String,
    val ownerSlot: Int?,
    val team: Int?,
    val hp: Double,
    val maxHp: Double,
    val x: Double,
    val y: Double,
    val dead: Boolean,
)

class RoomUnitSnapshot(
    val tick: Long,
    val sampledAt: Instant,
    units: List<RoomUnit>,
) {
    val units: List<RoomUnit> = Collections.unmodifiableList(ArrayList(units))
}

class RoomSnapshot(
    val context: RoomContext,
    val state: RoomState,
    players: List<RoomPlayer>,
    val unitSnapshot: RoomUnitSnapshot? = null,
    /** 最近一次采样的稳定失败枚举；成功采样后清除。 */
    val unitSampleFailure: String? = null,
    val sampleQuality: tserver.room.RoomSampleQuality = tserver.room.RoomSampleQuality.NEVER_SAMPLED,
) {
    val players: List<RoomPlayer> = Collections.unmodifiableList(ArrayList(players))
}

/** room=null 表示当前无房间；不等于应用未就绪。problem 不包含密钥或异常堆栈。 */
data class ApplicationSnapshot(
    val context: HostContext,
    val state: ApplicationState,
    val room: RoomSnapshot?,
    val problem: ApplicationProblem? = null,
    val plugins: List<PluginHealth> = emptyList(),
    val rooms: List<tserver.room.RoomDescriptor> = emptyList(),
    val roomSpecs: List<String> = emptyList(),
    /** 部署宿主的本地身份；用于只读集群目录区分本机与远端房间。 */
    val localServer: tserver.room.ServerRef? = null,
    val roomStates: List<tserver.room.RoomRuntimeState> = emptyList(),
)

/** 返回宿主已发布的不可变快照，调用不得同步采样引擎或等待会话线程。 */
interface ServerView {
    /** 请求范围实现必须校验 server.read；无权限时抛 ServerAccessDeniedException。 */
    fun snapshot(): ApplicationSnapshot

    /** Same read authorization as snapshot(); only previously published room diagnostics. */
    fun roomDiagnostics(): RoomDiagnosticsReport = RoomDiagnosticsReport.Unsupported

    /** 宿主未借出服务器视图时的安全占位：查询按稳定能力 ID 拒绝，不伪造空快照。 */
    object Unsupported : ServerView {
        override fun snapshot(): ApplicationSnapshot =
            throw tserver.api.UnsupportedCapabilityException(tserver.api.HostCapability.SERVER)
    }
}

class ServerAccessDeniedException : IllegalStateException("server.read required")

sealed interface ServerAction {
    val expectedHost: HostContext

    data class OpenRoom(override val expectedHost: HostContext, val specId: String? = null) : ServerAction
    data class CloseRoom(override val expectedHost: HostContext, val target: tserver.room.RoomRef? = null, val drain: Boolean = false) : ServerAction
    data class RestartRoom(override val expectedHost: HostContext, val target: tserver.room.RoomRef? = null) : ServerAction
    data class ReturnToLobby(
        override val expectedHost: HostContext,
        val expectedRoom: RoomContext,
        val delaySeconds: Int = 0,
    ) : ServerAction
}

data class OperationId(val applicationId: String, val sequence: Long)
enum class OperationState { PENDING, RUNNING, COMPLETED, FAILED, CANCELLED, UNKNOWN }
enum class OperationFailure {
    NOT_AUTHORIZED, STALE_CONTEXT, INVALID_ARGUMENT, UNAVAILABLE, QUEUE_FULL,
    OWNER_CLOSED, KEY_CONFLICT, TIMED_OUT, EXECUTION_FAILED, OUTCOME_UNKNOWN,
}

data class OperationSnapshot(
    val id: OperationId,
    val action: ServerAction,
    val state: OperationState,
    val createdAt: Instant,
    val updatedAt: Instant,
    val failure: OperationFailure? = null,
    /** 已脱敏的执行说明；完成依据必须由 backend 核实，不能由调用方提交。 */
    val detail: String? = null,
)

sealed interface OperationSubmission {
    /** 只表示进入有界操作队列，不表示官方引擎操作完成。 */
    data class Accepted(val id: OperationId) : OperationSubmission
    data class Rejected(val reason: OperationFailure) : OperationSubmission
}

sealed interface OperationLookup {
    data class Found(val operation: OperationSnapshot) : OperationLookup
    data object Missing : OperationLookup
    data object Denied : OperationLookup
}

/**
 * 宿主根据真实 Web 请求、路由和插件租约创建的窄能力；调用者提供的身份 DTO 不能创建它。
 * 请求结束/取消或租约撤销后不可继续提交。后台插件操作另行设计，不借用 Web 身份。
 */
interface ServerRequestAccess : ServerView {
    /** requestKey 在当前应用、主体和插件范围内去重；同键不同参数必须 KEY_CONFLICT。 */
    fun submit(requestKey: String, action: ServerAction): OperationSubmission
    fun operation(id: OperationId): OperationLookup
}
