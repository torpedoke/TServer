package tserver.plugins.extraction.verification

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/** Loopback only; records wire data without printing credentials to test logs. */
class HeartbeatHttpFixture : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val origin = "http://127.0.0.1:" + server.address.port
    @Volatile var status = 200
    @Volatile var reply = """{"code":"ok","data":{}}""".toByteArray()
    @Volatile var retry: String? = null
    lateinit var method: String
    lateinit var path: String
    lateinit var body: String
    lateinit var headers: com.sun.net.httpserver.Headers
    init {
        server.createContext("/") { ex ->
            ex.use {
                method = ex.requestMethod; path = ex.requestURI.toString(); headers = ex.requestHeaders
                body = ex.requestBody.use { it.readAllBytes().toString(Charsets.UTF_8) }
                retry?.let { ex.responseHeaders.set("Retry-After", it) }
                val bytes = reply
                ex.sendResponseHeaders(status, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
    }
    override fun close() = server.stop(0)
    companion object {
        val invalidReplies = listOf(
            """{"code":"bad","data":{}}""", """{"code":"ok","data":[]}""",
            """{"code":"bad","code":"ok","data":{}}""", """{"code":"ok","data":{}} trailing""",
            """{"code":"ok","data":{"i":NaN}}""", """{"code":"ok","data":{"i":1e999}}""",
            "{\"code\":\"ok\",\"data\":{\"i\":"+"[".repeat(18)+"0"+"]".repeat(18)+"}}",
            " ".repeat(65_537)+"{}"
        ).map { it.toByteArray() } + listOf(byteArrayOf(0xc3.toByte(), 0x28))
    }
}
