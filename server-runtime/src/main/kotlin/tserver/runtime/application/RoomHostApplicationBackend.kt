package tserver.runtime.application

import tserver.api.application.ApplicationProblem
import tserver.api.application.ApplicationProblemKind
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.RoomContext
import tserver.api.application.RoomPlayer
import tserver.api.application.RoomSnapshot
import tserver.api.application.RoomState
import tserver.api.application.ServerAction
import tserver.game.EnginePhase
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.runtime.SessionEndFailure
import tserver.runtime.SessionEndOperation
import tserver.runtime.SessionEndState
import tserver.runtime.application.ApplicationBackend
import tserver.runtime.application.BackendExecution
import tserver.runtime.application.BackendResult
import tserver.runtime.application.PendingApplicationOperation
import tserver.api.application.OperationFailure
import tserver.api.application.OperationState

/**
 * 应用层需要的房间事实与返厅入口。
 *
 * 由注入的房间实现，避免把官方 `GameSession` 或引擎对象交给插件；
 * 测试可用假房间实现同一接口，不需要启动游戏。
 */
interface ApplicationHostedRoom : HostedRoom {
    /** 房间循环最近一次发布的不可变快照；只读缓存，不触发采样。 */
    fun roomSnapshot(): RoomSnapshot?

    /** Latest room-owner publication; never samples or waits. */
    fun roomDiagnostics(): tserver.api.application.RoomDiagnosticsSnapshot? = null

    /** 由已校验的宿主/房间上下文调用；延迟参数由调用方校验。 */
    fun returnToLobby(delaySeconds: Int): OperationResult

    /** 当前结束操作（返厅/关房）；未发起过时为 null。 */
    fun lifecycleOperation(): SessionEndOperation?

    /** 在编排线程推进结束确认；不重发已经提交的引擎调用。 */
    fun pollLifecycle(): SessionEndOperation?
}

/**
 * 把 [RoomHost] 适配成应用后端，只在创建它的编排线程调用。
 *
 * - [snapshot] 只读 [RoomHost] 的 revision 与房间自己缓存的快照，不在网络线程采样引擎；
 * - [execute] 先复查宿主上下文，再调用 [RoomHost] 的 open/close/restart；
 *   完成依据来自 `isCloseConfirmed` / 实际开放结果，失败保留脱敏的 [ApplicationProblem]；
 * - 返厅额外绑定 [RoomContext]，提交后以 [SessionEndOperation.id] 轮询确认，
 *   编号被其他结束操作替换时记为结果未知，绝不重发。
 */
class RoomHostApplicationBackend<R : ApplicationHostedRoom>(
    private val applicationId: String,
    private val host: RoomHost<R>,
) : ApplicationBackend {
    private val ownerThread: Thread = Thread.currentThread()
    private val localServer = tserver.room.ServerRef(tserver.room.ClusterId("local"), tserver.room.ServerId(applicationId))
    private var instanceSequence: Long? = null
    private var instanceRef: tserver.room.RoomRef? = null

    @Volatile
    private var applicationState: ApplicationState = ApplicationState.STARTING

    /** 最近一次应用/开房/清理问题；成功操作后清除。 */
    @Volatile
    private var problem: ApplicationProblem? = null

    /** 管理面已经可以接受请求。 */
    fun markReady() {
        applicationState = ApplicationState.READY
    }

    /** 进入退出流程；此后不再声明为 READY。 */
    fun markStopping() {
        applicationState = ApplicationState.STOPPING
    }

    /** 应用组装失败（例如管理面无法启动）；不包含异常堆栈或密钥。 */
    fun recordStartupFailure(detail: String) {
        problem = ApplicationProblem(ApplicationProblemKind.APPLICATION_STARTUP, detail)
    }

    fun hostContext(): HostContext = HostContext(applicationId, host.revision)

    override fun snapshot(): ApplicationSnapshot {
        // 契约只允许编排线程采样；HTTP 读的是操作队列已发布的不可变快照。
        requireOwnerThread()
        val context = hostContext()
        val room = when (host.state) {
            HostState.CLOSED, HostState.STOPPED -> null
            HostState.OPEN -> host.room?.roomSnapshot()
            HostState.CLOSING -> host.room?.roomSnapshot()?.let {
                RoomSnapshot(it.context, RoomState.CLOSING, it.players, it.unitSnapshot, it.unitSampleFailure, it.sampleQuality)
            }
            // 未确认释放是显式状态，不能伪装成“没有房间”。
            HostState.CLEANUP_FAILED -> host.room?.roomSnapshot()?.let {
                RoomSnapshot(it.context, RoomState.CLEANUP_FAILED, it.players, it.unitSnapshot, it.unitSampleFailure, it.sampleQuality)
            }
        }
        val currentProblem = problem ?: if (host.state == HostState.CLEANUP_FAILED) {
            ApplicationProblem(ApplicationProblemKind.ROOM_CLEANUP, CLEANUP_UNCONFIRMED)
        } else {
            null
        }
        val activeRoom = host.room
        if (activeRoom == null) {
            instanceRef = null
            instanceSequence = null
        } else {
            // Only read the room-owner publication. Composed rooms already publish their real identity here.
            val publishedRef = activeRoom.roomDiagnostics()?.room
            if (instanceSequence != host.instanceSequence) {
                instanceSequence = host.instanceSequence
                instanceRef = publishedRef ?: tserver.room.RoomRef(localServer,
                    tserver.room.RoomInstanceId(java.util.UUID.randomUUID().toString()))
            } else if (publishedRef != null) {
                // Replace the legacy fallback when the first real publication becomes available.
                instanceRef = publishedRef
            }
        }
        val states = instanceRef?.let { ref ->
            listOf(tserver.room.RoomRuntimeState(ref, tserver.room.RoomSpecId("single"), tserver.room.RoomRole.GAME,
                when (host.state) {
                    HostState.OPEN -> tserver.room.RoomProcessState.ALIVE
                    HostState.CLOSING -> tserver.room.RoomProcessState.STOPPING
                    HostState.CLEANUP_FAILED -> tserver.room.RoomProcessState.UNKNOWN
                    else -> tserver.room.RoomProcessState.STARTING
                }, room?.sampleQuality ?: tserver.room.RoomSampleQuality.NEVER_SAMPLED,
                null, null, null, if (host.state == HostState.CLEANUP_FAILED) "CLEANUP_UNCONFIRMED" else null))
        }.orEmpty()
        return ApplicationSnapshot(context, applicationState, room, currentProblem, roomStates = states)
    }

    override fun roomDiagnostics(): tserver.api.application.RoomDiagnosticsReport {
        requireOwnerThread()
        val diagnostics = if (host.state in setOf(HostState.CLOSED, HostState.STOPPED)) null
            else host.room?.roomDiagnostics()
        if (host.room != null && host.state !in setOf(HostState.CLOSED, HostState.STOPPED) && diagnostics == null)
            return tserver.api.application.RoomDiagnosticsReport.Unsupported
        return tserver.api.application.RoomDiagnosticsReport(
            tserver.api.application.DiagnosticsAvailability.AVAILABLE, listOfNotNull(diagnostics))
    }

    override fun execute(action: ServerAction): BackendExecution {
        requireOwnerThread()
        if (action.expectedHost != hostContext()) {
            return finished(OperationFailure.STALE_CONTEXT, "宿主上下文已变化，操作未执行")
        }
        if (action is ServerAction.OpenRoom && action.specId != null ||
            action is ServerAction.CloseRoom && (action.target != null || action.drain) ||
            action is ServerAction.RestartRoom && action.target != null) return finished(OperationFailure.INVALID_ARGUMENT, "单房宿主不支持部署房间寻址")
        return when (action) {
            is ServerAction.OpenRoom -> openRoom()
            is ServerAction.CloseRoom -> closeRoom()
            is ServerAction.RestartRoom -> restartRoom()
            is ServerAction.ReturnToLobby -> returnToLobby(action)
        }
    }

    private fun openRoom(): BackendExecution {
        val result = host.open()
        if (result is OperationResult.Rejected) {
            // 开房失败后的自动释放也可能失败；此时必须先暴露清理未确认，
            // 否则 snapshot() 会继续显示 ROOM_OPEN，掩盖禁止新建的 CLEANUP_FAILED 状态。
            val cleanupUnconfirmed = host.state == HostState.CLEANUP_FAILED
            problem = when {
                cleanupUnconfirmed ->
                    ApplicationProblem(ApplicationProblemKind.ROOM_CLEANUP, CLEANUP_UNCONFIRMED)
                result.reason in OPEN_FAILURES ->
                    ApplicationProblem(ApplicationProblemKind.ROOM_OPEN, tserver.runtime.operationRejectionText(result))
                else -> problem
            }
            val detail = if (cleanupUnconfirmed) {
                "开房失败，且房间释放未确认；需要显式重试关闭"
            } else {
                "开房失败：${tserver.runtime.operationRejectionText(result)}"
            }
            return finished(failureOf(result.reason), detail)
        }
        problem = null
        return completed("房间已开放")
    }

    private fun closeRoom(): BackendExecution {
        val result = host.close()
        if (host.state == HostState.CLOSING) return closePoll(false)
        if (result is OperationResult.Rejected) {
            // RoomHost 只有确认释放才返回成功，因此失败即清理未完成。
            problem = ApplicationProblem(ApplicationProblemKind.ROOM_CLEANUP, CLEANUP_UNCONFIRMED)
            return finished(failureOf(result.reason), "关房失败：${tserver.runtime.operationRejectionText(result)}")
        }
        problem = null
        return completed("房间已关闭并确认释放")
    }

    private fun restartRoom(): BackendExecution {
        val result = host.restart()
        if (host.state == HostState.CLOSING) return closePoll(true)
        if (result is OperationResult.Rejected) {
            problem = if (host.state == HostState.CLEANUP_FAILED) {
                ApplicationProblem(ApplicationProblemKind.ROOM_CLEANUP, CLEANUP_UNCONFIRMED)
            } else if (result.reason in OPEN_FAILURES) {
                ApplicationProblem(ApplicationProblemKind.ROOM_OPEN, tserver.runtime.operationRejectionText(result))
            } else {
                problem
            }
            return finished(failureOf(result.reason), "重建房间失败：${tserver.runtime.operationRejectionText(result)}")
        }
        problem = null
        return completed("房间已重建并开放")
    }

    private fun closePoll(restart: Boolean): BackendExecution = BackendExecution.Pending(PendingApplicationOperation {
        requireOwnerThread()
        host.pollClose()
        when (host.state) {
            HostState.CLOSING -> null
            HostState.CLOSED -> if (!restart) BackendResult(OperationState.COMPLETED, detail = "房间已关闭并确认释放")
                else BackendResult(OperationState.FAILED, OperationFailure.EXECUTION_FAILED, "旧房已关闭，新房未开放")
            HostState.OPEN -> if (restart) BackendResult(OperationState.COMPLETED, detail = "房间已重建并开放")
                else BackendResult(OperationState.UNKNOWN, OperationFailure.OUTCOME_UNKNOWN, "关闭上下文已改变")
            else -> BackendResult(OperationState.UNKNOWN, OperationFailure.OUTCOME_UNKNOWN, "清理结果未确认；保留旧资源，禁止自动重发")
        }
    })

    private fun returnToLobby(action: ServerAction.ReturnToLobby): BackendExecution {
        val room = host.room
        if (host.state != HostState.OPEN || room == null) {
            return finished(OperationFailure.STALE_CONTEXT, "当前没有可返厅的房间")
        }
        if (room.roomSnapshot()?.context != action.expectedRoom) {
            return finished(OperationFailure.STALE_CONTEXT, "房间或对局代次已变化，操作未执行")
        }
        val result = room.returnToLobby(action.delaySeconds)
        if (result is OperationResult.Rejected) {
            val operation = room.lifecycleOperation()
            if (operation?.uncertain == true &&
                operation.request.sessionId.value == action.expectedRoom.sessionId &&
                operation.request.generation.value == action.expectedRoom.generation) {
                return BackendExecution.Finished(BackendResult(OperationState.UNKNOWN,
                    OperationFailure.OUTCOME_UNKNOWN, "返厅执行结果未确认：" + tserver.runtime.operationRejectionText(result)))
            }
            return finished(failureOf(result.reason), "返厅被拒绝：${tserver.runtime.operationRejectionText(result)}")
        }
        val submitted = room.lifecycleOperation()
            ?: return BackendExecution.Finished(BackendResult(
                OperationState.UNKNOWN,
                OperationFailure.OUTCOME_UNKNOWN,
                "返厅已提交但无法确认结束操作编号，结果未确认",
            ))
        return BackendExecution.Pending(ReturnToLobbyPoll(room, submitted.id))
    }

    /**
     * 只轮询已经提交的返厅操作；编号变化说明它被新的关房等结束操作替换，
     * 此时旧操作的结果无法确认，记 UNKNOWN 而不是重发。
     */
    private inner class ReturnToLobbyPoll(
        private val room: ApplicationHostedRoom,
        private val operationId: Long,
    ) : PendingApplicationOperation {
        override fun poll(): BackendResult? {
            requireOwnerThread()
            val latest = try {
                room.pollLifecycle()
            } catch (error: Exception) {
                return BackendResult(OperationState.UNKNOWN, OperationFailure.OUTCOME_UNKNOWN, "返厅结果查询失败，结果未确认")
            } ?: return null
            if (latest.id != operationId) {
                return BackendResult(OperationState.UNKNOWN, OperationFailure.OUTCOME_UNKNOWN,
                    "返厅操作编号已被其他结束操作替换，结果未确认")
            }
            return when (latest.state) {
                SessionEndState.PENDING -> null
                SessionEndState.COMPLETED -> BackendResult(OperationState.COMPLETED, detail = "已确认返回战役室")
                SessionEndState.FAILED -> if (latest.uncertain) {
                    BackendResult(OperationState.UNKNOWN, OperationFailure.OUTCOME_UNKNOWN, "返厅结果未确认")
                } else {
                    BackendResult(OperationState.FAILED, OperationFailure.EXECUTION_FAILED,
                        "返厅失败：${endFailureText(latest.failure)}")
                }
            }
        }
    }

    private fun completed(detail: String): BackendExecution =
        BackendExecution.Finished(BackendResult(OperationState.COMPLETED, detail = detail))

    private fun finished(failure: OperationFailure, detail: String): BackendExecution =
        BackendExecution.Finished(BackendResult(OperationState.FAILED, failure, detail))

    private fun requireOwnerThread() {
        check(Thread.currentThread() === ownerThread) { "应用后端只能在创建它的编排线程调用" }
    }

    private companion object {
        const val CLEANUP_UNCONFIRMED = "房间释放未确认，需要显式重试关闭"

        /** 只有这些拒绝代表真正的开房失败，其余（例如已经开着）不覆盖上一次问题。 */
        val OPEN_FAILURES = setOf(
            RejectReason.OPEN_FAILED,
            RejectReason.LOAD_FAILED,
            RejectReason.INVALID_CONFIGURATION,
        )

        fun failureOf(reason: RejectReason): OperationFailure = when (reason) {
            RejectReason.NOT_AUTHORIZED -> OperationFailure.NOT_AUTHORIZED
            RejectReason.INVALID_ARGUMENT -> OperationFailure.INVALID_ARGUMENT
            RejectReason.INVALID_STATE, RejectReason.STALE_GENERATION -> OperationFailure.STALE_CONTEXT
            RejectReason.DESTROYED, RejectReason.UNSUPPORTED -> OperationFailure.UNAVAILABLE
            RejectReason.INVALID_CONFIGURATION, RejectReason.LOAD_FAILED,
            RejectReason.OPEN_FAILED, RejectReason.RELEASE_FAILED -> OperationFailure.EXECUTION_FAILED
        }

        /** 固定文案，不拼接异常消息或引擎输出。 */
        fun reasonText(reason: RejectReason): String = when (reason) {
            RejectReason.UNSUPPORTED -> "暂不支持"
            RejectReason.INVALID_STATE -> "操作条件不满足，服务端未提供细化原因"
            RejectReason.STALE_GENERATION -> "对局代次已过期"
            RejectReason.DESTROYED -> "服务器已关闭"
            RejectReason.INVALID_CONFIGURATION -> "运行配置无效"
            RejectReason.LOAD_FAILED -> "引擎加载失败"
            RejectReason.RELEASE_FAILED -> "资源释放失败"
            RejectReason.OPEN_FAILED -> "战役室开放失败"
            RejectReason.NOT_AUTHORIZED -> "没有房间控制权限"
            RejectReason.INVALID_ARGUMENT -> "操作参数无效"
        }

        fun endFailureText(failure: SessionEndFailure?): String = when (failure) {
            null -> "未知原因"
            SessionEndFailure.REJECTED -> "引擎拒绝"
            SessionEndFailure.TIMED_OUT -> "确认超时"
            SessionEndFailure.CONTEXT_CHANGED -> "对局上下文已变化"
            SessionEndFailure.EXECUTION_FAILED -> "执行失败"
        }
    }
}

/**
 * 尚未采样到名册时的兜底快照：只带会话/代次与 OPENING，不读取引擎。
 *
 * 用于房间实例刚创建、开房在加载引擎前失败等情形，保证清理失败时
 * 应用快照仍能显示“有残留房间”，而不是伪装成没有房间。
 */
fun pendingRoomSnapshot(sessionId: String, generation: Long): RoomSnapshot =
    RoomSnapshot(RoomContext(sessionId, generation), RoomState.OPENING, emptyList())

/** 官方阶段到应用房间状态的唯一映射。 */
fun roomStateOf(phase: EnginePhase): RoomState = when (phase) {
    EnginePhase.LOBBY -> RoomState.LOBBY
    EnginePhase.IN_MATCH -> RoomState.IN_MATCH
    EnginePhase.DESTROYED -> RoomState.CLOSING
    EnginePhase.ABSENT, EnginePhase.READY -> RoomState.OPENING
}

/**
 * 名册采样失败时的兜底快照：上下文仍以生命周期报告为准，
 * 只有同一会话/代次才保留上一次玩家，避免把旧代名册标成新代。
 */
fun fallbackRoomSnapshot(
    context: RoomContext,
    phase: EnginePhase,
    previous: RoomSnapshot?,
): RoomSnapshot = RoomSnapshot(
    context = context,
    state = roomStateOf(phase),
    players = if (previous != null && previous.context == context) previous.players else emptyList(),
    unitSnapshot = if (previous != null && previous.context == context) previous.unitSnapshot else null,
    unitSampleFailure = if (previous != null && previous.context == context) previous.unitSampleFailure else null,
)

/**
 * 把一次房间采样转成应用快照；只使用不可变字段，不保留官方对象。
 *
 * 上下文由调用方给出：返厅/结束确认推进代次后，观测可能短暂滞后，
 * 应以生命周期报告的 sessionId/generation 为准。
 * 采样与报告不是同一会话/代次时，名册属于旧代次，必须丢弃并等待下一次采样。
 */
fun MatchSnapshot.toRoomSnapshot(
    context: RoomContext,
    phase: EnginePhase,
    unitSnapshot: tserver.api.application.RoomUnitSnapshot? = null,
    unitSampleFailure: String? = null,
): RoomSnapshot {
    val sameGeneration = context.sessionId == sessionId.value && context.generation == generation.value
    return RoomSnapshot(
        context = context,
        state = roomStateOf(phase),
        players = if (!sameGeneration) {
            emptyList()
        } else {
            players.map { player ->
                RoomPlayer(
                    playerId = player.id.value,
                    joinSequence = player.joinSequence,
                    name = player.name ?: player.id.value,
                    controller = player.id == controller,
                    spectator = player.spectator == true,
                )
            }
        },
        unitSnapshot = unitSnapshot,
        unitSampleFailure = unitSampleFailure,
    )
}
