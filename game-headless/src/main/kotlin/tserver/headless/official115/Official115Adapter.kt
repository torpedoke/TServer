package tserver.headless.official115

import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.GamePorts
import tserver.game.HostLifecycle
import tserver.game.LobbyAssignment
import tserver.game.LockstepCommand
import tserver.game.LockstepSubmitter
import tserver.game.MatchGeneration
import tserver.game.MatchObservation
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.RejectReason
import tserver.game.RoomControl
import tserver.game.SessionId
import tserver.game.Submission
import java.nio.file.Files
import java.nio.file.Path
import java.io.IOException
import java.util.logging.Level
import java.util.logging.Logger

/** 官方 PC 1.15 适配器.
 *
 * 让官方游戏引擎在没有图形界面的环境里运行,
 * 把官方引擎接到 game-contract，提供加载,开房,观察和命令提交等能力.
 *
 * 运行目录由 launcher 决定后传入：[load] 校验资源并准备官方类加载器。
 * load 创建 GameEngine 并启动官方游戏线程；openLobby 调用官方网络开房，尚未执行 ASM。官方引擎读
 * `assets/` 依赖它自己的进程工作目录，与这里定位安装目录是两件事.*/
class Official115Adapter internal constructor(
    private val gameDir: Path?,
    private val createEngine: (Official115ClassLoader, Official115Bindings) -> Official115Engine,
) :
    //主机生命周期    // 观察匹配
    HostLifecycle, MatchObservation,
    // 锁步提交器      // 房间控制
    LockstepSubmitter, RoomControl {
    constructor(gameDir: Path? = null) : this(gameDir, { loader, checked ->
        Official115EngineRuntime(loader, checked, requireNotNull(gameDir).toAbsolutePath().normalize())
    })

    @Volatile
    private var destroyed = false

    /** load() 校验通过后记住的运行目录. */
    private var engineDir: Path? = null

    /** 由适配器持有，destroy() 时关闭；不交给 runtime 或插件。 */
    private var gameLoader: Official115ClassLoader? = null

    /** 与加载器一起保存的入口绑定。 */
    private var bindings: Official115Bindings? = null

    private var initialization: Official115Initialization? = null
    @Volatile
    private var engine: Official115Engine? = null
    @Volatile
    private var ready = false

    fun ports(): GamePorts = GamePorts(this, this, this, this)

    // 报告
    override fun report(): EngineReport = EngineReport(
        phase = when {
            destroyed -> EnginePhase.DESTROYED
            engine?.lobbyOpen == true -> EnginePhase.LOBBY
            ready -> EnginePhase.READY
            else -> EnginePhase.ABSENT
        },
        sessionId = SESSION,
        generation = MatchGeneration(0),
        tick = null,
    )

    /**
     * 校验资源与入口，在专用初始化线程准备环境、创建引擎并启动游戏线程。
     * Accepted 表示加载完成，阶段为 READY；不创建战役室或开始对局。
     */
    @Synchronized
    override fun load(): OperationResult {
        //如果适配器已经销毁, 立即返回"拒绝: 已销毁", return 会结束这次函数执行
        if (destroyed) { println("拒绝: 已销毁")
            return OperationResult.Rejected(RejectReason.DESTROYED) }
        // 已准备好时重复调用不创建另一份加载器。
        if (ready) return OperationResult.Accepted
        val dir = gameDir?.toAbsolutePath()?.normalize()
        // 检查路径：游戏 JAR、资源目录、依赖目录缺一不可。
        if (dir == null || !Files.isDirectory(dir) ||
            !Files.isRegularFile(dir.resolve("game-lib.jar")) ||
            !Files.isDirectory(dir.resolve("assets")) ||
            !Files.isDirectory(dir.resolve("libs"))
        ) {
            return OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION)
        }
        return try {
            val loader = Official115ClassLoader.open(dir)
            // 先登记所有权，后续任一步失败都由 releaseResources() 清理。
            gameLoader = loader
            val checked = Official115Bindings.inspect(loader)
            bindings = checked
            val worker = Official115Initialization()
            initialization = worker
            val runtime = createEngine(loader, checked)
            engine = runtime
            worker.call { runtime.start() }
            engineDir = dir
            ready = true
            OperationResult.Accepted
        } catch (error: Throwable) {
            // 中断状态待清理完成后恢复，避免 awaitTermination 立刻中断。
            val wasInterrupted = Thread.interrupted()
            val interrupted = error is InterruptedException || wasInterrupted
            try {
                releaseResources()
            } catch (cleanup: Exception) {
                error.addSuppressed(cleanup)
                // 清理未完成时禁止重载，保留资源引用供 destroy() 重试。
                destroyed = true
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
            if (error is Error && error !is LinkageError) throw error
            LOG.log(Level.WARNING, "官方无头环境准备失败：$dir", error)
            OperationResult.Rejected(RejectReason.LOAD_FAILED)
        }
    }

    /** 实际开房在官方游戏线程执行；返回成功且 socket 已监听后才报告 LOBBY。 */
    @Synchronized
    override fun openLobby(): OperationResult {
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (!ready) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        return try {
            val runtime = requireNotNull(engine)
            val accepted = requireNotNull(initialization).call { runtime.openLobby() }
            if (accepted && runtime.lobbyOpen) OperationResult.Accepted
            else OperationResult.Rejected(RejectReason.OPEN_FAILED)
        } catch (error: Throwable) {
            // 超时后不确定请求是否已执行；关闭整个会话，禁止自动重发或报告开房成功。
            destroyed = true
            val wasInterrupted = Thread.interrupted()
            try { releaseResources() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            if (wasInterrupted || error is InterruptedException) Thread.currentThread().interrupt()
            if (error is Error && error !is LinkageError) throw error
            LOG.log(Level.WARNING, "官方开房失败，会话已关闭", error)
            OperationResult.Rejected(RejectReason.OPEN_FAILED)
        }
    }

    /** 本切片不开局。 */
    override fun startMatch(): OperationResult = unavailable()

    /** 本切片不回战役室。 */
    override fun returnToLobby(): OperationResult = unavailable()

    /** 停止官方线程，再释放初始化线程和加载器。失败时保留引用供再次清理。 */
    @Synchronized
    override fun destroy(): OperationResult {
        destroyed = true
        return try {
            releaseResources()
            OperationResult.Accepted
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        } catch (error: Exception) {
            LOG.log(Level.WARNING, "释放官方运行资源失败", error)
            OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        }
    }

    private fun releaseResources() {
        ready = false
        engine?.let { runtime -> requireNotNull(initialization).call { runtime.close() } }
        engine = null
        // 官方线程与初始化线程都退出后，才能关闭类加载器。
        initialization?.close()
        initialization = null
        gameLoader?.close()
        gameLoader = null
        bindings = null
        engineDir = null
    }

    /** 引擎未加载，玩家列表为空。 */
    override fun snapshot(): MatchSnapshot {
        val report = report()
        return MatchSnapshot(
            sessionId = report.sessionId,
            generation = report.generation,
            tick = report.tick,
            players = emptyList(),
        )
    }

    override fun submit(command: LockstepCommand): Submission = Submission.Rejected(reason())

    override fun sendChat(text: String): OperationResult = unavailable()

    override fun disconnect(player: PlayerId, generation: MatchGeneration): OperationResult = unavailable()

    override fun assignLobbyTeam(assignment: LobbyAssignment): OperationResult = unavailable()

    private fun unavailable(): OperationResult = OperationResult.Rejected(reason())

    private fun reason(): RejectReason = if (destroyed) RejectReason.DESTROYED else RejectReason.UNSUPPORTED

    private companion object {
        val LOG: Logger = Logger.getLogger(Official115Adapter::class.java.name)
        val SESSION = SessionId("official-115")
    }
}
