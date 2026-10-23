package tserver.headless.official115

import java.io.IOException
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.ExecutionException
import java.net.ServerSocket

/** 一个适配器私有的一颗引擎。不是全局服务，也不向上层返回官方对象。 */
internal interface Official115Engine : AutoCloseable {
    fun start()
    fun openLobby(): Boolean = false
    val lobbyOpen: Boolean get() = false
}

internal class Official115EngineRuntime(
    private val loader: Official115ClassLoader,
    private val bindings: Official115Bindings,
    private val gameDir: Path,
) : Official115Engine {
    private var engine: Any? = null
    private var gameThread: Thread? = null
    private var factoryAttempted = false
    private var network: Any? = null
    @Volatile private var listener: ServerSocket? = null
    private var hostingAttempted = false
    private val networkType = Class.forName("com.corrodinggames.rts.gameFramework.j.ad", false, loader)
    private val hostMethod = networkType.getMethod("b", Boolean::class.javaPrimitiveType)
    private val disconnectMethod = networkType.getMethod("b", String::class.java)
    private val networkActive = networkType.getField("B")
    private val acceptorField = networkType.getDeclaredField("aE").apply { check(trySetAccessible()) }
    private val socketField = Class.forName("com.corrodinggames.rts.gameFramework.j.ao", false, loader)
        .getDeclaredField("d").apply { check(trySetAccessible()) }
    private val threadField = bindings.engineClass.getDeclaredField("dk").apply {
        require(Thread::class.java.isAssignableFrom(type) && !Modifier.isStatic(modifiers))
        check(trySetAccessible()) { "无法访问官方游戏线程字段" }
    }
    private val startMethod = bindings.engineClass.getMethod("J")
    private val stopMethod = bindings.engineClass.getMethod("K")
    private val solvers = Official115PathSolvers.inspect(loader, bindings.engineClass)

    override fun start() = withLoader {
        check(engine == null) { "官方引擎不能重复创建" }
        // AssetManager 使用真实 CWD 下的 assets/；禁止以玩家安装目录作为可写 home。
        val cwd = Path.of("").toAbsolutePath().normalize()
        require(!Files.isSameFile(cwd, gameDir)) { "请从独立运行目录启动，不能在官方安装目录写入配置" }
        require(Files.isDirectory(cwd.resolve("assets"))) { "运行目录缺少 assets/：$cwd" }
        // launcher 负责提供这份运行目录；不以 user.dir 属性模拟切换 CWD。
        val environment = Official115HeadlessEnvironment.inspect(loader, bindings).prepare()
        factoryAttempted = true
        val created = bindings.factory.invoke(null, environment.context, null)
            ?: error("官方引擎工厂返回 null")
        engine = created
        check(bindings.gameLogicClass.isInstance(created)) { "官方工厂返回了错误的引擎类型" }
        environment.attachTo(created)
        val settings = bindings.engineClass.getField("bQ").get(created)
            ?: error("官方设置对象尚未就绪")
        settings.javaClass.getField("udpInMultiplayer").setBoolean(settings, false)
        settings.javaClass.getField("saveMultiplayerReplays").setBoolean(settings, false)
        startMethod.invoke(created)
        val thread = threadField.get(created) as? Thread ?: error("官方没有创建游戏线程")
        gameThread = thread
        check(thread.isAlive) { "官方游戏线程未启动或已退出" }
        network = bindings.engineClass.getField("bX").get(created)
        check(network != null) { "官方网络对象尚未就绪" }
    }

    override val lobbyOpen: Boolean
        get() = listener?.let { socket ->
            network?.let { networkActive.getBoolean(it) } == true &&
                socket.isBound && !socket.isClosed && gameThread?.isAlive == true
        } == true

    override fun openLobby(): Boolean = withLoader {
        if (lobbyOpen) return@withLoader true
        onGameThread {
            val net = requireNotNull(network)
            hostingAttempted = true
            if (hostMethod.invoke(net, false) != true) {
                disconnectMethod.invoke(net, "TServer hosting failed")
                hostingAttempted = false
                return@onGameThread false
            }
            val acceptor = acceptorField.get(net) ?: error("官方 TCP 接收器未创建")
            listener = socketField.get(acceptor) as? ServerSocket ?: error("官方 TCP socket 未创建")
            check(lobbyOpen) { "官方开房返回成功但 TCP 监听未就绪" }
            true
        }
    }

    private fun <T> onGameThread(action: () -> T): T {
        val thread = requireNotNull(gameThread)
        check(thread.isAlive) { "官方游戏线程已退出" }
        if (Thread.currentThread() === thread) return action()
        val instance = requireNotNull(engine)
        val queue = bindings.gameLogicClass.getField("k").get(instance)
        check(queue is ConcurrentLinkedQueue<*>) { "官方游戏线程队列不可用" }
        val task = FutureTask<T> { withLoader(action) }
        @Suppress("UNCHECKED_CAST")
        (queue as ConcurrentLinkedQueue<Runnable>).add(task)
        return try {
            task.get(10, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: Exception) {
            // 取消尚未执行的任务；运行中的任务可能已生效，上层必须销毁而非重发。
            task.cancel(false)
            queue.remove(task)
            throw error
        }
    }

    override fun close() = withLoader {
        // 工厂中途抛错时，官方可能已经发布部分单例，仍尝试通过正式停止入口回收。
        val instance = engine ?: if (factoryAttempted) bindings.singletonGetter.invoke(null) else null
        if (instance != null) {
            if (hostingAttempted) {
                onGameThread { disconnectMethod.invoke(requireNotNull(network), "TServer shutdown") }
                check(listener?.isClosed != false) { "官方监听尚未关闭" }
                listener = null
                hostingAttempted = false
            }
            gameThread = gameThread ?: threadField.get(instance) as? Thread
            stopMethod.invoke(instance)
            if (gameThread?.isAlive == true) throw IOException("官方游戏线程仍在运行")
            solvers.stop(instance)
        }
        // 官方资产索引、音频等辅助线程继承引擎 CCL，等待它们结束再释放 JAR。
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val current = Thread.currentThread()
        for (thread in Thread.getAllStackTraces().keys) {
            if (thread !== current && thread.contextClassLoader === loader && thread.isAlive) {
                val remaining = deadline - System.nanoTime()
                if (remaining > 0) thread.join(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1))
                if (thread.isAlive) throw IOException("官方辅助线程尚未退出：${thread.name}")
            }
        }
        engine = null
        gameThread = null
        network = null
    }

    private inline fun <T> withLoader(action: () -> T): T {
        val current = Thread.currentThread()
        val previous = current.contextClassLoader
        current.contextClassLoader = loader
        return try { action() } finally { current.contextClassLoader = previous }
    }
}
