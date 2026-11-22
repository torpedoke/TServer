package tserver.launcher.bootstrap

import example.launcher.LauncherAppPlugin
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.OperationState
import tserver.api.application.ServerAction
import tserver.runtime.application.ApplicationBackend
import tserver.runtime.application.BackendExecution
import tserver.runtime.application.BackendResult
import tserver.runtime.plugin.PluginCatalog

/**
 * 真实传输的最小验收：没有房间时也能监听 HTTP、认证并命中应用插件路由，关闭后释放端口。
 * 具体预算/错误映射由 server-web 的传输测试覆盖，这里只验证 launcher 组装。
 */
class WebHttpTransportTest {
    @Test
    fun `ephemeral port serves an application route without a room and is released on close`(@TempDir root: Path) {
        writeEnabledWebConfig(root)
        val pluginsDir = root.resolve("plugins")
        LauncherPluginJars.writeApplicationPlugin(pluginsDir, LauncherAppPlugin.ID, LauncherAppPlugin::class.java)
        val catalog = PluginCatalog.scan(pluginsDir, emptySet())
        val backend = FakeBackend()
        val runtime = WebApplicationRuntime(
            WebConfiguration.load(root, emptyMap()),
            backend,
            pluginsDir,
            catalog,
        )
        val address = runtime.start()
        assertNotNull(address)
        val port = requireNotNull(address).port
        assertTrue(port > 0, "port=0 应由系统分配空闲端口")
        assertNotNull(runtime.address())

        // 没有房间也能读到已发布状态：房间为空，但应用本身可用。
        runtime.publish()
        assertNull(runtime.publishedView.snapshot().room)

        val path = "/plugins/${LauncherAppPlugin.ID}/api/v1/ping"
        val unauthorized = httpGet(port, path, token = null)
        assertTrue(unauthorized.startsWith("HTTP/1.1 401"), "无 token 应为 401，实际为：$unauthorized")

        val authorized = httpGet(port, path, token = TEST_TOKEN)
        assertTrue(authorized.startsWith("HTTP/1.1 200"), "合法 token 应为 200，实际为：$authorized")
        assertTrue(authorized.contains("pong"), "应返回插件内容，实际为：$authorized")

        runtime.close()
        assertTrue(portReleased(port), "关闭后端口 $port 应被释放")
    }

    private fun httpGet(port: Int, path: String, token: String?): String = Socket().use { socket ->
        socket.connect(InetSocketAddress("127.0.0.1", port), TIMEOUT_MILLIS)
        socket.soTimeout = TIMEOUT_MILLIS
        val request = buildString {
            append("GET $path HTTP/1.1\r\n")
            append("Host: 127.0.0.1\r\n")
            if (token != null) append("Authorization: Bearer $token\r\n")
            append("Connection: close\r\n\r\n")
        }
        socket.getOutputStream().apply {
            write(request.toByteArray(Charsets.US_ASCII))
            flush()
        }
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        try {
            while (true) {
                val read = socket.getInputStream().read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                if (output.size() > MAX_RESPONSE_BYTES) break
            }
        } catch (_: SocketTimeoutException) {
            // 服务端未立即关闭连接时，已读到的内容足够断言。
        }
        String(output.toByteArray(), Charsets.ISO_8859_1)
    }

    /** 关闭可能异步完成，最多等待约 2 秒。 */
    private fun portReleased(port: Int): Boolean {
        repeat(40) {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) }
            } catch (error: IOException) {
                return true
            }
            Thread.sleep(50)
        }
        return false
    }

    private fun writeEnabledWebConfig(root: Path) {
        val file = root.resolve("config/web.properties")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            """
            web.enabled=true
            web.bind=127.0.0.1
            web.port=0
            web.token=$TEST_TOKEN
            web.plugin_grants.${LauncherAppPlugin.ID}=server.read,room.manage
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
    }

    private class FakeBackend : ApplicationBackend {
        private val current = ApplicationSnapshot(HostContext("app-1", 0), ApplicationState.READY, null, null)

        override fun snapshot(): ApplicationSnapshot = current

        override fun execute(action: ServerAction): BackendExecution =
            BackendExecution.Finished(BackendResult(OperationState.COMPLETED))
    }

    private companion object {
        const val TIMEOUT_MILLIS = 2000
        const val MAX_RESPONSE_BYTES = 16 * 1024
        const val TEST_TOKEN = "0123456789abcdef"
    }
}
