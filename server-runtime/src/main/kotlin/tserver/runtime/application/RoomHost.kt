package tserver.runtime.application

import java.util.logging.Level
import java.util.logging.Logger
import tserver.game.OperationResult
import tserver.game.OperationResult.Accepted
import tserver.game.OperationResult.Rejected
import tserver.game.RejectReason

/**
 * 一个可被 [RoomHost] 托管的官方房间实例。
 *
 * 约定：只在创建它的主线程调用；接口自身不提供并发保护。
 */
interface HostedRoom {
    /** 请求开放房间；只有 [Accepted] 表示房间已开放。 */
    fun open(): OperationResult

    /** 请求释放房间；[Accepted] 仍须结合 [isCloseConfirmed] 才能判定资源确实释放。 */
    fun close(): OperationResult
    fun pollClose(): OperationResult = close()

    /** 房间是否已确认释放；只在 [close] 返回 [Accepted] 后才用于判定。 */
    fun isCloseConfirmed(): Boolean
    /** 只表示可轮询的清理在途；不代表已释放。 */
    fun isClosePending(): Boolean = false
}

/** [RoomHost] 持有的房间状态。 */
enum class HostState {
    /** 没有房间实例；初始状态，也是确认释放后的状态。 */
    CLOSED,

    /** 房间已开放。 */
    OPEN,
    CLOSING,

    /** 仍有未确认释放的实例；必须先显式重试 close/shutdown，禁止新建。 */
    CLEANUP_FAILED,

    /** shutdown 已成功；房间已释放，拒绝再次 open/restart。 */
    STOPPED,
}

/**
 * 关房/重建协调器：把「创建—开放—释放」的生命周期收成一条主线程串行路径。
 *
 * 只允许创建房间的主线程调用，内部不加锁；shutdown hook 的同步由组装入口负责。
 * 失败时只清理到确认边界为止：无法确认释放的实例不会被丢弃，也不会被再次 open。
 */
class RoomHost<R : HostedRoom>(
    private val createRoom: () -> R,
    private val nanoTime: () -> Long,
    private val closeTimeoutNanos: Long,
) {
    constructor(createRoom: () -> R) : this(createRoom, System::nanoTime, 10_000_000_000L)
    private var currentRoom: R? = null
    private var currentState: HostState = HostState.CLOSED
    private var currentRevision: Long = 0L
    private var currentInstanceSequence: Long = 0L
    private var closingSince: Long? = null
    private var afterClose = 0 // 0=close, 1=restart, 2=shutdown

    /** 当前实例；[HostState.OPEN] / [HostState.CLEANUP_FAILED] 时非空。 */
    val room: R? get() = currentRoom

    val state: HostState get() = currentState

    /**
     * 生命周期修订号：房间实例被创建/释放或状态迁移时递增，
     * 幂等且无变化的调用不递增。调用方用它丢弃旧的控制台排队命令。
     */
    val revision: Long get() = currentRevision

    /** 每次创建实例递增；生命周期或对局代次变化不递增。 */
    val instanceSequence: Long get() = currentInstanceSequence

    /**
     * 从 [HostState.CLOSED] 创建并开放房间：新实例先保存再 open，只有 [Accepted] 才进入 [HostState.OPEN]。
     * 失败只清理一次：确认释放回到 CLOSED，否则保留实例进入 CLEANUP_FAILED，两种情况都返回开房失败。
     * [VirtualMachineError]、[ThreadDeath] 等系统级错误不吞掉，标记清理边界后继续抛出。
     */
    fun open(): OperationResult {
        if (currentState != HostState.CLOSED || currentRoom != null) {
            return Rejected(RejectReason.INVALID_STATE)
        }
        val created = when (val outcome = capturing("createRoom") { createRoom() }) {
            is Outcome.Value -> outcome.value
            is Outcome.Failed -> return Rejected(RejectReason.OPEN_FAILED)
            is Outcome.Fatal -> throw outcome.error
        }
        // 实例已产生：先保存到协调器，再交给 open()，失败后才能沿同一个对象清理。
        currentInstanceSequence += 1
        record(HostState.CLOSED, created)
        return when (val outcome = capturing("open") { created.open() }) {
            is Outcome.Value -> {
                if (outcome.value == Accepted) {
                    record(HostState.OPEN, created)
                    Accepted
                } else {
                    abandonAfterFailedOpen(created)
                }
            }
            is Outcome.Failed -> abandonAfterFailedOpen(created)
            is Outcome.Fatal -> {
                // 结果不确定：保留实例并要求显式清理，但绝不吞掉系统级错误。
                record(HostState.CLEANUP_FAILED, created)
                throw outcome.error
            }
        }
    }

    /**
     * 释放当前实例：close 返回 [Accepted] 且确认释放后才丢弃实例、回到 [HostState.CLOSED]。
     * 失败保留实例进入 [HostState.CLEANUP_FAILED] 可显式重试；无实例时幂等成功且不推进 revision。
     */
    fun close(): OperationResult {
        afterClose = 0
        return closeRoom()
    }
    private fun closeRoom(polling: Boolean = false): OperationResult {
        val target = currentRoom ?: return Accepted
        if (!polling && currentState == HostState.CLEANUP_FAILED) closingSince = null
        return if (release(target, polling)) {
            closingSince = null
            record(HostState.CLOSED, null)
            Accepted
        } else {
            val now = nanoTime()
            val since = closingSince ?: now.also { closingSince = it }
            record(if (target.isClosePending() && now - since < closeTimeoutNanos) HostState.CLOSING
                else HostState.CLEANUP_FAILED, target)
            Rejected(RejectReason.RELEASE_FAILED)
        }
    }

    /** 确认释放旧房后再 open 新实例；旧房失败直接返回且不新建，[HostState.STOPPED] 下拒绝。 */
    fun restart(): OperationResult {
        if (currentState == HostState.STOPPED) return Rejected(RejectReason.INVALID_STATE)
        afterClose = 1
        val closed = closeRoom()
        if (closed is Rejected) return closed
        return open()
    }

    /** 关闭并停止：只有 close 成功才进入 [HostState.STOPPED]；失败可重试，STOPPED 下幂等。 */
    fun shutdown(): OperationResult {
        if (currentState == HostState.STOPPED) return Accepted
        afterClose = 2
        val closed = closeRoom()
        if (closed is Rejected) return closed
        record(HostState.STOPPED, null)
        return Accepted
    }

    /** 自动推进同一次关闭；底层 HostedRoom 必须保证不重复提交不确定的引擎销毁请求。 */
    fun pollClose(): OperationResult? {
        if (currentState != HostState.CLOSING) return null
        val transition = afterClose
        val result = closeRoom(polling = true)
        if (result == Accepted) {
            afterClose = 0
            if (transition == 1) return open()
            if (transition == 2) record(HostState.STOPPED, null)
        }
        return result
    }

    /** 记录一次生命周期变化；只有 state/room 实际变化时才推进 revision。 */
    private fun record(nextState: HostState, nextRoom: R?) {
        if (nextState == currentState && nextRoom === currentRoom) return
        currentState = nextState
        currentRoom = nextRoom
        currentRevision += 1
    }

    /** 开房失败后的唯一一次清理；无法确认释放时保留实例等待显式重试。 */
    private fun abandonAfterFailedOpen(target: R): OperationResult {
        afterClose = 0
        closeRoom()
        return Rejected(RejectReason.OPEN_FAILED)
    }

    /** 只尝试一次 close 并核对确认标记；Exception 视为失败，系统级错误标记清理边界后原样抛出。 */
    private fun release(target: R, polling: Boolean): Boolean {
        val closed = capturing("close") { if (polling) target.pollClose() else target.close() }
        when (closed) {
            is Outcome.Value -> if (closed.value != Accepted) return false
            is Outcome.Failed -> return false
            is Outcome.Fatal -> {
                record(HostState.CLEANUP_FAILED, target)
                throw closed.error
            }
        }
        val confirmed = capturing("isCloseConfirmed") { target.isCloseConfirmed() }
        return when (confirmed) {
            is Outcome.Value -> confirmed.value
            is Outcome.Failed -> false
            is Outcome.Fatal -> {
                record(HostState.CLEANUP_FAILED, target)
                throw confirmed.error
            }
        }
    }
}

/** 把一次外部调用收成三态：正常结果、可转换的 Exception、必须继续抛出的系统级错误。 */
private sealed interface Outcome<out T> {
    data class Value<T>(val value: T) : Outcome<T>
    data class Failed(val error: Exception) : Outcome<Nothing>
    data class Fatal(val error: Throwable) : Outcome<Nothing>
}

/**
 * 捕获一次外部调用。普通 Exception 记录原因后转为失败（InterruptedException 先恢复中断标记），
 * 系统级错误保持原样抛出，避免丢掉调试证据。
 */
private inline fun <T> capturing(operation: String, block: () -> T): Outcome<T> = try {
    Outcome.Value(block())
} catch (error: InterruptedException) {
    Thread.currentThread().interrupt()
    ROOM_HOST_LOG.log(Level.WARNING, "房间操作 $operation 被中断，已恢复中断标记", error)
    Outcome.Failed(error)
} catch (error: Exception) {
    ROOM_HOST_LOG.log(Level.WARNING, "房间操作 $operation 抛出异常，已转为失败", error)
    Outcome.Failed(error)
} catch (error: Throwable) {
    // VirtualMachineError / ThreadDeath 等不属于 Exception，不会被转成普通失败。
    Outcome.Fatal(error)
}

private val ROOM_HOST_LOG: Logger = Logger.getLogger(RoomHost::class.java.name)
