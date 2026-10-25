package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** 关闭监听时的执行线程选择；真实 disconnect 需要官方 JAR，这里只锁定分支。 */
class Official115EngineShutdownTest {
    @Test
    fun `live game thread keeps the disconnect on the game thread`() {
        val calls = mutableListOf<String>()
        runShutdownDisconnect(
            alive = true,
            onThread = { calls += "thread" },
            direct = { calls += "direct" },
        )
        assertEquals(listOf("thread"), calls)
    }

    @Test
    fun `dead game thread falls back to the direct synchronized disconnect`() {
        val calls = mutableListOf<String>()
        runShutdownDisconnect(
            alive = false,
            onThread = { calls += "thread" },
            direct = { calls += "direct" },
        )
        assertEquals(listOf("direct"), calls)
    }
}
