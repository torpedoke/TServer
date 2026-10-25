package tserver.web.transport

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * 慢请求行 / 慢请求头必须在**进入 handler 之前**被释放：JDK 的 `HttpServer` 在解析
 * 请求行与请求头时就已经阻塞，handler 内的 requestTimeout 完全看不到这段。
 *
 * `sun.net.httpserver.maxReqTime` 是进程级、只在 `ServerConfig` 首次初始化时读取一次，
 * 所以这里 fork 一个独立小 JVM，用显式 `-D` 把它调短；生产默认仍是 30 秒，本测试
 * 不修改任何生产配置。
 */
class SlowHeaderTimeoutTest {
    @Test
    fun `incomplete request line and headers are released by the jdk request timer`() {
        val javaExecutable = Paths.get(
            System.getProperty("java.home"),
            "bin",
            if (isWindows()) "java.exe" else "java",
        ).toString()
        val command = listOf(
            javaExecutable,
            // 显式短超时：单位是秒（JDK 21.0.9 的 ServerImpl.getTimeMillis 会 ×1000）。
            "-Dsun.net.httpserver.maxReqTime=2",
            "-Dsun.net.httpserver.drainAmount=0",
            "-Dfile.encoding=UTF-8",
            "-cp",
            System.getProperty("java.class.path"),
            SlowHeaderProbe::class.java.name,
        )

        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        // 异步读取输出：绝不能先阻塞在 readText 上，否则子进程不退出时连 destroyForcibly 都到不了。
        val outputFuture = CompletableFuture.supplyAsync {
            process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        val output = try {
            outputFuture.get(5, TimeUnit.SECONDS)
        } catch (_: Exception) {
            "<无法读取探针输出>"
        }
        if (!finished) fail<Unit>("慢头探针 30 秒内未退出：\n$output")
        assertEquals(0, process.exitValue(), "慢头探针失败：\n$output")
        assertTrue(output.contains("PROBE_OK"), "探针未报告成功：\n$output")

        val match = Regex("PROBE_OK maxReqTime=(\\d+) requestLineMs=(\\d+) headerMs=(\\d+)").find(output)
        assertNotNull(match, "探针输出格式异常：\n$output")
        val values = match!!.groupValues
        assertEquals("2", values[1], "显式 -D 未生效：\n$output")

        // 下界证明连接确实等到了配置的 2 秒超时，而不是被别的路径立即关闭；
        // 上界明显低于生产默认 30 秒，证明生效的是显式 -D 而不是默认值。
        listOf("请求行" to values[2].toLong(), "请求头" to values[3].toLong()).forEach { (name, millis) ->
            assertTrue(
                millis in 1_500..15_000,
                "慢${name}释放耗时异常：$millis ms（期望约 2 秒，远小于默认 30 秒）\n$output",
            )
        }
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase().contains("windows")
}
