package tserver.headless.official115

import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 保留同一个初始化线程，供 Looper 准备和后续工厂调用使用；不是游戏模拟线程。 */
internal class Official115Initialization : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tserver-official115-init").apply { isDaemon = true }
    }

    fun <T> call(action: () -> T): T {
        val pending = executor.submit(Callable { action() })
        return try {
            pending.get(30, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: Exception) {
            pending.cancel(true)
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
