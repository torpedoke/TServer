package tserver.headless.official115

import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 保留同一个初始化线程，供 Looper 准备和后续工厂调用使用；不是游戏模拟线程。 */
internal class Official115Initialization : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tserver-official115-init").apply { isDaemon = true }
    }

    fun <T> call(timeoutMillis: Long = Official115OperationTimeouts.INITIALIZATION_MILLIS, action: () -> T): T {
        require(timeoutMillis > 0)
        val pending = executor.submit(Callable { action() })
        return try {
            pending.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: Exception) {
            pending.cancel(true)
            if (error is TimeoutException) throw TimeoutException(
                "Official initialization operation timed out after ${timeoutMillis}ms"
            ).apply { initCause(error) }
            throw error
        }
    }

    override fun close() {
        executor.shutdownNow()
        if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
            throw IOException("官方初始化线程尚未退出，不能关闭其类加载器")
        }
    }
}

/** Mod copying, hashing and unit parsing belong to startup, not the ordinary game-operation budget. */
internal object Official115OperationTimeouts {
    const val GAME_THREAD_MILLIS = 10_000L
    const val INITIALIZATION_MILLIS = 30_000L
    const val OPEN_LOBBY_MILLIS = 5 * 60_000L
    // The initialization caller must outlive the queued game-thread startup and its dispatch overhead.
    const val OPEN_LOBBY_CALL_MILLIS = OPEN_LOBBY_MILLIS + INITIALIZATION_MILLIS
}
