package tserver.web.transport

import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.OperationFailure
import tserver.api.application.OperationId
import tserver.api.application.OperationLookup
import tserver.api.application.OperationSubmission
import tserver.api.application.ServerAction
import tserver.api.application.ServerRequestAccess
import tserver.api.web.WebAccess
import tserver.api.web.WebResponse
import tserver.api.web.get
import tserver.web.registry.WebRouteRegistry
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * 独立小 JVM 探针：验证 **进入 handler 之前** 的慢请求行 / 慢请求头会被 JDK 的
 * `sun.net.httpserver.maxReqTime` 释放，且释放后监听仍可正常服务。
 *
 * 必须由父测试用显式 `-Dsun.net.httpserver.maxReqTime=<短值>` 启动：
 * `ServerConfig` 只在进程内第一次 `HttpServer.create` 时读取一次，
 * 因此同进程内无法既保留生产默认 30 秒、又验证短超时。
 *
 * 成功时输出单行 `PROBE_OK ...`；失败抛异常并以非 0 退出。
 */
object SlowHeaderProbe {
    private const val TOKEN = "probe-token-0123456789abcdef"
    private const val PLUGIN = "probe"

    @JvmStatic
    fun main(args: Array<String>) {
        val configured = System.getProperty("sun.net.httpserver.maxReqTime")
        val configuredSeconds = configured?.toLongOrNull()
        require(configuredSeconds != null && configuredSeconds in 1..10) {
            "探针必须显式给出较短的 -Dsun.net.httpserver.maxReqTime（秒），实际：$configured"
        }

        val registry = WebRouteRegistry()
        val lease = registry.owner(PLUGIN)
        lease.get("/ping", WebAccess.Public) { WebResponse.text("ok") }
        val server = PluginHttpServer(
            registry = registry,
            accessFactory = WebRequestAccessFactory { _, _, _, _ -> ProbeAccess },
            assets = WebAssetResolver { _, _ -> null },
            config = WebServerConfig(bindAddress = "127.0.0.1", port = 0, token = TOKEN),
        )
        val address = server.start()
        try {
            // 1) 慢请求行：只发半行，永不结束。
            val requestLineMillis = measureRelease(address) { output ->
                output.write("GET /plugins/$PLUGIN/api/v1/pi".toByteArray(Charsets.US_ASCII))
            }
            require(ping(address) == 200) { "慢请求行释放后 ping 不是 200" }

            // 2) 慢请求头：请求行完整，但头部没有结束空行。
            val headerMillis = measureRelease(address) { output ->
                output.write(
                    (
                        "GET /plugins/$PLUGIN/api/v1/ping HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:${address.port}\r\n" +
                            "X-Slow: 1"
                        ).toByteArray(Charsets.US_ASCII),
                )
            }
            require(ping(address) == 200) { "慢请求头释放后 ping 不是 200" }

            println("PROBE_OK maxReqTime=$configuredSeconds requestLineMs=$requestLineMillis headerMs=$headerMillis")
        } finally {
            server.close()
            lease.close()
        }
    }

    /** 发送不完整请求，等待服务器关闭连接，返回从发送到 EOF 的毫秒数。 */
    private fun measureRelease(address: InetSocketAddress, send: (OutputStream) -> Unit): Long {
        Socket().use { socket ->
            socket.soTimeout = 20_000
            socket.connect(address, 5_000)
            val output = socket.getOutputStream()
            send(output)
            output.flush()
            val started = System.nanoTime()
            val input = socket.getInputStream()
            val buffer = ByteArray(256)
            while (true) {
                val read = try {
                    input.read(buffer)
                } catch (_: IOException) {
                    -1
                }
                if (read < 0) break
            }
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        }
    }

    private fun ping(address: InetSocketAddress): Int {
        Socket().use { socket ->
            socket.soTimeout = 5_000
            socket.connect(address, 5_000)
            socket.getOutputStream().write(
                (
                    "GET /plugins/$PLUGIN/api/v1/ping HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:${address.port}\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII),
            )
            socket.getOutputStream().flush()
            val input = socket.getInputStream()
            val collected = StringBuilder()
            val buffer = ByteArray(256)
            while (collected.length < 4096) {
                val read = try {
                    input.read(buffer)
                } catch (_: IOException) {
                    -1
                }
                if (read < 0) break
                collected.append(String(buffer, 0, read, Charsets.ISO_8859_1))
                if (collected.contains("\r\n\r\n")) break
            }
            val statusLine = collected.lineSequence().firstOrNull() ?: return -1
            return statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
        }
    }

    private object ProbeAccess : ServerRequestAccess {
        override fun snapshot(): ApplicationSnapshot =
            ApplicationSnapshot(HostContext("probe-application", 1), ApplicationState.READY, null)

        override fun submit(requestKey: String, action: ServerAction): OperationSubmission =
            OperationSubmission.Rejected(OperationFailure.UNAVAILABLE)

        override fun operation(id: OperationId): OperationLookup = OperationLookup.Missing
    }
}
