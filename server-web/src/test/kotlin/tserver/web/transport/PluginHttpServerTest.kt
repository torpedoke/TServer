package tserver.web.transport

import com.sun.net.httpserver.HttpExchange
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.OperationFailure
import tserver.api.application.OperationId
import tserver.api.application.OperationLookup
import tserver.api.application.OperationSubmission
import tserver.api.application.ServerAction
import tserver.api.application.ServerAccessDeniedException
import tserver.api.application.ServerRequestAccess
import tserver.api.web.WebAccess
import tserver.api.web.WebBody
import tserver.api.web.WebCall
import tserver.api.web.WebInputException
import tserver.api.web.WebInputFailure
import tserver.api.web.WebJson
import tserver.api.web.WebPrincipal
import tserver.api.web.WebRequestBody
import tserver.api.web.WebResponse
import tserver.api.web.get
import tserver.api.web.getAsync
import tserver.api.web.post
import tserver.web.registry.WebOwnerLease
import tserver.web.registry.WebResolution
import tserver.web.registry.WebRouteRegistry
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PluginHttpServerTest {
    private val registry = WebRouteRegistry()
    private val accessFactory = RecordingAccessFactory()
    private val assets = RecordingAssetResolver()
    private var server: PluginHttpServer? = null
    private var lease: WebOwnerLease? = null
    private var base: String = ""
    private var port: Int = 0

    @AfterEach
    fun tearDown() {
        server?.close()
        server = null
        lease?.close()
        lease = null
    }

    private fun newLease(id: String = PLUGIN): WebOwnerLease =
        registry.owner(id).also { lease = it }

    private fun start(
        token: String = TOKEN,
        requestTimeout: Duration = Duration.ofSeconds(10),
        maxRequestBytes: Int = 64 * 1024,
        maxResponseBytes: Int = 1024 * 1024,
        workerThreads: Int = 4,
        queuedRequests: Int = 16,
        maxConcurrentPerOwner: Int = 16,
    ): Int {
        val config = WebServerConfig(
            bindAddress = "127.0.0.1",
            port = 0,
            token = token,
            requestTimeout = requestTimeout,
            maxRequestBytes = maxRequestBytes,
            maxResponseBytes = maxResponseBytes,
            workerThreads = workerThreads,
            queuedRequests = queuedRequests,
            maxConcurrentPerOwner = maxConcurrentPerOwner,
        )
        val instance = PluginHttpServer(registry, accessFactory, assets, config)
        val address = instance.start()
        server = instance
        port = address.port
        base = "http://127.0.0.1:$port"
        return port
    }

    private fun request(
        path: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        contentType: String? = null,
        timeout: Duration = Duration.ofSeconds(20),
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout)
        headers.forEach { (name, value) -> builder.header(name, value) }
        if (contentType != null) builder.header("Content-Type", contentType)
        val publisher = if (body == null) {
            HttpRequest.BodyPublishers.noBody()
        } else {
            HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8)
        }
        builder.method(method, publisher)
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
    }

    /**
     * 原始请求用于测试 HttpClient 不允许设置的 Host 头，以及精确控制正文长度/chunked。
     * 只读到响应头结束，避免依赖连接是否被 JDK 关闭。
     */
    private fun rawRequest(requestText: String): String {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write(requestText.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            val input = socket.getInputStream()
            val collected = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(1024)
            while (collected.size() < MAX_RAW_RESPONSE_BYTES) {
                val read = input.read(chunk)
                if (read < 0) break
                collected.write(chunk, 0, read)
                if (collected.toByteArray().toString(Charsets.ISO_8859_1).contains("\r\n\r\n")) break
            }
            return collected.toByteArray().toString(Charsets.UTF_8)
        }
    }

    private fun waitUntil(timeout: Duration, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    /** 读到响应头结束或 EOF；调用方负责关闭 socket。 */
    private fun readResponseHead(socket: Socket): String {
        val input = socket.getInputStream()
        val collected = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(1024)
        while (collected.size() < MAX_RAW_RESPONSE_BYTES) {
            val read = try {
                input.read(chunk)
            } catch (_: IOException) {
                -1
            }
            if (read < 0) break
            collected.write(chunk, 0, read)
            if (collected.toByteArray().toString(Charsets.ISO_8859_1).contains("\r\n\r\n")) break
        }
        return collected.toByteArray().toString(Charsets.UTF_8)
    }

    /** 读完整响应（头 + Content-Length 正文）；连接被重置时返回已收到的内容。 */
    private fun readFullResponse(socket: Socket): String {
        val input = socket.getInputStream()
        val collected = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(1024)
        while (collected.size() < MAX_RAW_RESPONSE_BYTES) {
            val text = collected.toByteArray().toString(Charsets.ISO_8859_1)
            val headEnd = text.indexOf("\r\n\r\n")
            if (headEnd >= 0) {
                val bodyBytes = collected.size() - (headEnd + 4)
                val declared = Regex("(?im)^content-length:\\s*(\\d+)\\s*$")
                    .find(text.substring(0, headEnd))?.groupValues?.get(1)?.toInt()
                if (declared == null || bodyBytes >= declared) break
            }
            val read = try {
                input.read(chunk)
            } catch (_: IOException) {
                -1
            }
            if (read < 0) break
            collected.write(chunk, 0, read)
        }
        return collected.toByteArray().toString(Charsets.UTF_8)
    }

    @Test
    fun `serves a public GET route with host controlled headers`() {
        val lease = newLease()
        lease.get("/status", WebAccess.Public) {
            WebResponse.json(WebJson.Object(linkedMapOf("ok" to WebJson.Boolean(true))))
        }
        start()

        val response = request("/$PLUGIN/api/v1/status")
        assertEquals(200, response.statusCode())
        assertEquals("""{"ok":true}""", response.body())
        assertEquals("application/json; charset=utf-8", response.headers().firstValue("content-type").orElse(null))
        assertEquals("no-store", response.headers().firstValue("cache-control").orElse(null))
        assertEquals("nosniff", response.headers().firstValue("x-content-type-options").orElse(null))

        val legacy = request("/plugins/$PLUGIN/api/v1/status")
        assertEquals(200, legacy.statusCode())
        assertEquals("""{"ok":true}""", legacy.body())
    }

    @Test
    fun `passes bounded body query and headers to the handler`() {
        val lease = newLease()
        var seenQuery: Map<String, List<String>> = emptyMap()
        var seenHeader: String? = null
        lease.post("/echo", WebAccess.Public) { call ->
            seenQuery = call.request.query
            seenHeader = call.request.headers["x-probe"]?.singleOrNull()
            WebResponse.json(call.request.body.json())
        }
        start()

        val response = request(
            path = "/plugins/$PLUGIN/api/v1/echo?x=1&x=2&name=a+b",
            method = "POST",
            body = """{"v":"中文"}""",
            contentType = "application/json",
            headers = mapOf("X-Probe" to "yes"),
        )
        assertEquals(200, response.statusCode())
        assertEquals("""{"v":"中文"}""", response.body())
        assertEquals(listOf("1", "2"), seenQuery["x"])
        assertEquals(listOf("a b"), seenQuery["name"])
        assertEquals("yes", seenHeader)
    }

    @Test
    fun `plugins cannot read host authentication credentials`() {
        val lease = newLease()
        val seenHeaders = AtomicReference<Map<String, List<String>>>(emptyMap())
        val seenPrincipal = AtomicReference<WebPrincipal?>(null)
        lease.get("/credentials", WebAccess.Permission("server.read")) { call ->
            seenHeaders.set(call.request.headers)
            seenPrincipal.set(call.principal)
            WebResponse.text("ok")
        }
        start()

        val response = rawRequest(
            "GET /plugins/$PLUGIN/api/v1/credentials HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Authorization: Bearer $TOKEN\r\n" +
                "Proxy-Authorization: Basic cHJveHktc2VjcmV0\r\n" +
                "X-Probe: visible\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertTrue(response.startsWith("HTTP/1.1 200"), "合法 token 应正常认证，实际：${response.lineSequence().first()}")
        assertEquals("administrator", seenPrincipal.get()?.subject)
        assertNull(seenHeaders.get()["authorization"])
        assertNull(seenHeaders.get()["proxy-authorization"])
        assertEquals(listOf("visible"), seenHeaders.get()["x-probe"])
    }

    @Test
    fun `permission routes require a valid bearer token`() {
        val lease = newLease()
        lease.get("/admin", WebAccess.Permission("server.read")) { WebResponse.text("ok") }
        start()

        val anonymous = request("/plugins/$PLUGIN/api/v1/admin")
        assertEquals(401, anonymous.statusCode())
        assertEquals("Bearer", anonymous.headers().firstValue("www-authenticate").orElse(null))

        val wrong = request(
            "/plugins/$PLUGIN/api/v1/admin",
            headers = mapOf("Authorization" to "Bearer wrong-token-0123456789"),
        )
        assertEquals(401, wrong.statusCode())

        val ok = request(
            "/plugins/$PLUGIN/api/v1/admin",
            headers = mapOf("Authorization" to "Bearer $TOKEN"),
        )
        assertEquals(200, ok.statusCode())
        assertEquals("ok", ok.body())
    }

    @Test
    fun `public routes reject a wrong token but allow anonymous access`() {
        val lease = newLease()
        lease.get("/public", WebAccess.Public) { WebResponse.text("ok") }
        start()

        assertEquals(200, request("/plugins/$PLUGIN/api/v1/public").statusCode())
        assertEquals(
            401,
            request(
                "/plugins/$PLUGIN/api/v1/public",
                headers = mapOf("Authorization" to "Bearer wrong-token-0123456789"),
            ).statusCode(),
        )
    }

    @Test
    fun `access factory receives the real lease declared access and immutable principal`() {
        val lease = newLease()
        lease.get("/public", WebAccess.Public) { WebResponse.text("ok") }
        start()

        assertEquals(200, request("/plugins/$PLUGIN/api/v1/public").statusCode())
        val anonymous = accessFactory.calls.last()
        assertSame(lease, anonymous.owner)
        assertNull(anonymous.principal)
        assertEquals(WebAccess.Public, anonymous.access)

        assertEquals(
            200,
            request(
                "/plugins/$PLUGIN/api/v1/public",
                headers = mapOf("Authorization" to "Bearer $TOKEN"),
            ).statusCode(),
        )
        val authenticated = accessFactory.calls.last()
        assertEquals("administrator", authenticated.principal?.subject)
        assertEquals(setOf("*"), authenticated.principal?.permissions)
        @Suppress("UNCHECKED_CAST")
        val permissions = authenticated.principal!!.permissions as MutableSet<String>
        assertThrows(UnsupportedOperationException::class.java) { permissions.add("room.manage") }
    }

    @Test
    fun `invalid request paths are rejected before routing`() {
        val lease = newLease()
        lease.get("/status", WebAccess.Public) { WebResponse.text("ok") }
        start()

        assertEquals(400, request("/plugins/$PLUGIN/api/v1/%2e%2e/status").statusCode())
        assertEquals(400, request("/plugins/$PLUGIN/api/v1/a//b").statusCode())
    }

    @Test
    fun `oversized bodies are rejected from content length before reading`() {
        val lease = newLease()
        lease.post("/echo", WebAccess.Public) { call -> WebResponse.text(call.request.body.text()) }
        start(maxRequestBytes = 256)

        // 只声明长度、不发送正文：服务器必须按 Content-Length 直接拒绝，而不是等正文。
        val response = rawRequest(
            "POST /plugins/$PLUGIN/api/v1/echo HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Length: 100000\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertTrue(response.startsWith("HTTP/1.1 413"), "期望 413，实际：${response.lineSequence().first()}")
    }

    @Test
    fun `chunked bodies are read within the limit`() {
        val lease = newLease()
        var seen = ""
        lease.post("/echo", WebAccess.Public) { call ->
            seen = call.request.body.text()
            WebResponse.text(seen)
        }
        start()

        val response = rawRequest(
            "POST /plugins/$PLUGIN/api/v1/echo HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Content-Type: text/plain\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n\r\n" +
                "4\r\nwiki\r\n5\r\npedia\r\n0\r\n\r\n",
        )
        assertTrue(response.startsWith("HTTP/1.1 200"), "期望 200，实际：${response.lineSequence().first()}")
        assertEquals("wikipedia", seen)
    }

    @Test
    fun `successful body reads stay cached and bytes remain defensive copies`() {
        data class Readback(val bytes: ByteArray, val text: String, val size: Long, val extraReads: Int)
        val result = CompletableFuture<Readback>()
        val lease = newLease()
        lease.post("/cached-body", WebAccess.Public) { call ->
            try {
                val input = countRequestBodyReads(call.request.body)
                val first = call.request.body.bytes()
                val initialReads = input.readCalls
                first.fill(0)
                val bytes = call.request.body.bytes()
                val text = call.request.body.text()
                val size = call.request.body.size
                result.complete(Readback(bytes, text, size, input.readCalls - initialReads))
                WebResponse.text("checked")
            } catch (error: Throwable) {
                result.completeExceptionally(error)
                throw error
            }
        }
        start()

        val payload = "中文-body"
        assertEquals(200, request("/plugins/$PLUGIN/api/v1/cached-body", method = "POST", body = payload).statusCode())
        val readback = result.get(5, TimeUnit.SECONDS)
        assertArrayEquals(payload.toByteArray(Charsets.UTF_8), readback.bytes)
        assertEquals(payload, readback.text)
        assertEquals(payload.toByteArray(Charsets.UTF_8).size.toLong(), readback.size)
        assertEquals(0, readback.extraReads, "成功缓存后的正文访问不能重复 IO")
    }

    @Test
    fun `oversized chunked body stays failed for bytes text and size without rereading`() {
        val firstReadFinished = CountDownLatch(1)
        val retryAllowed = CountDownLatch(1)
        val result = CompletableFuture<BodyFailureProbe>()
        val lease = newLease()
        lease.post("/retry-body", WebAccess.Public) { call ->
            try {
                val input = countRequestBodyReads(call.request.body)
                result.complete(probeFailedBody(call.request.body, input) {
                    firstReadFinished.countDown()
                    check(retryAllowed.await(5, TimeUnit.SECONDS)) { "重读同步信号未到达" }
                })
                WebResponse.text("checked")
            } catch (error: Throwable) {
                result.completeExceptionally(error)
                throw error
            } finally {
                firstReadFinished.countDown()
            }
        }
        start(maxRequestBytes = 8, requestTimeout = Duration.ofSeconds(30))

        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            try {
                val output = socket.getOutputStream()
                output.write((
                    "POST /plugins/$PLUGIN/api/v1/retry-body HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:$port\r\n" +
                        "Transfer-Encoding: chunked\r\n" +
                        "Connection: close\r\n\r\n" +
                        "9\r\n123456789\r\n"
                    ).toByteArray(Charsets.US_ASCII))
                output.flush()
                assertTrue(firstReadFinished.await(5, TimeUnit.SECONDS), "首个 chunk 应先触发 8 字节预算超限")
                // 第二个 chunk 只在首读结束后发送，不能被首读顺便消费。
                output.write("4\r\ntail\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                output.flush()
                retryAllowed.countDown()
                val probe = result.get(5, TimeUnit.SECONDS)
                readFullResponse(socket)
                assertStickyBodyFailure(probe, WebPayloadTooLargeException::class.java)
            } finally {
                // 即使断言或网络失败也解除处理器等待；use/AfterEach 继续关闭 socket/server。
                retryAllowed.countDown()
            }
        }
    }

    @Test
    fun `body IO failure stays failed for bytes text and size without rereading`() {
        val result = CompletableFuture<BodyFailureProbe>()
        val lease = newLease()
        lease.post("/io-failure", WebAccess.Public) { call ->
            try {
                val input = countRequestBodyReads(call.request.body, IOException("injected body read failure"))
                result.complete(probeFailedBody(call.request.body, input))
                WebResponse.text("checked")
            } catch (error: Throwable) {
                result.completeExceptionally(error)
                throw error
            }
        }
        start()

        // 只让第一次底层读取抛 IOException；后续底层读取本可成功，因此能检测非法重试。
        request("/plugins/$PLUGIN/api/v1/io-failure", method = "POST", body = "tail")
        assertStickyBodyFailure(result.get(5, TimeUnit.SECONDS), WebClientAbortException::class.java)
    }

    @Test
    fun `invalid json duplicate keys and trailing content map to 400`() {
        val lease = newLease()
        lease.post("/json", WebAccess.Public) { call -> WebResponse.json(call.request.body.json()) }
        start()

        listOf("""{"a":}""", """{"a":1,"a":2}""", """{"a":1}{"b":2}""").forEach { body ->
            val response = request(
                path = "/plugins/$PLUGIN/api/v1/json",
                method = "POST",
                body = body,
                contentType = "application/json",
            )
            assertEquals(400, response.statusCode(), "正文应被拒绝: $body")
            assertEquals("""{"error":"invalid_json"}""", response.body())
        }
    }

    @Test
    fun `unsupported media type maps to 415`() {
        val lease = newLease()
        lease.post("/json", WebAccess.Public) { call -> WebResponse.json(call.request.body.json()) }
        start()

        val response = request(
            path = "/plugins/$PLUGIN/api/v1/json",
            method = "POST",
            body = """{"a":1}""",
            contentType = "text/plain",
        )
        assertEquals(415, response.statusCode())
        assertEquals("""{"error":"unsupported_media_type"}""", response.body())
    }

    @Test
    fun `unfinished async handler maps to 504`() {
        val lease = newLease()
        lease.getAsync("/never", WebAccess.Public) { CompletableFuture<WebResponse>() }
        start(requestTimeout = Duration.ofMillis(400))

        val response = request("/plugins/$PLUGIN/api/v1/never")
        assertEquals(504, response.statusCode())
        assertEquals("""{"error":"timeout"}""", response.body())
    }

    @Test
    fun `handler failures map to status codes without leaking plugin text`() {
        val lease = newLease()
        lease.get("/denied", WebAccess.Public) { throw ServerAccessDeniedException() }
        lease.get("/bad", WebAccess.Public) { throw WebInputException(WebInputFailure.INVALID_ARGUMENT) }
        // 插件自己的线程池拒绝也会抛这个异常；不能被当作“宿主正在关闭”静默丢弃。
        lease.get("/rejected", WebAccess.Public) {
            throw java.util.concurrent.RejectedExecutionException("plugin pool saturated")
        }
        lease.getAsync("/broken", WebAccess.Public) {
            CompletableFuture.failedFuture(IllegalStateException("secret detail"))
        }
        start()

        val denied = request("/plugins/$PLUGIN/api/v1/denied")
        assertEquals(403, denied.statusCode())
        assertEquals("""{"error":"forbidden"}""", denied.body())

        val bad = request("/plugins/$PLUGIN/api/v1/bad")
        assertEquals(400, bad.statusCode())
        assertEquals("""{"error":"invalid_argument"}""", bad.body())

        val rejected = request("/plugins/$PLUGIN/api/v1/rejected")
        assertEquals(500, rejected.statusCode())
        assertEquals("""{"error":"internal_error"}""", rejected.body())

        val broken = request("/plugins/$PLUGIN/api/v1/broken")
        assertEquals(500, broken.statusCode())
        assertEquals("""{"error":"internal_error"}""", broken.body())
        assertFalse(broken.body().contains("secret detail"))
    }

    @Test
    fun `async response after lease revocation maps to 503`() {
        val lease = newLease()
        val started = CountDownLatch(1)
        val gate = CompletableFuture<WebResponse>()
        lease.getAsync("/slow", WebAccess.Public) {
            started.countDown()
            gate
        }
        start()

        val pending = CLIENT.sendAsync(
            HttpRequest.newBuilder(URI.create("$base/plugins/$PLUGIN/api/v1/slow")).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertTrue(started.await(5, TimeUnit.SECONDS))
        lease.close()
        gate.complete(WebResponse.text("late"))

        val response = pending.get(10, TimeUnit.SECONDS)
        assertEquals(503, response.statusCode())
        assertEquals("""{"error":"plugin_unavailable"}""", response.body())
    }

    @Test
    fun `serves assets for GET and HEAD only`() {
        val lease = newLease()
        lease.assets("/", "panel/", WebAccess.Public)
        assets.response = { WebAsset("<html></html>".toByteArray(Charsets.UTF_8), "text/html; charset=utf-8") }
        start()

        val get = request("/$PLUGIN/index.html")
        assertEquals(200, get.statusCode())
        assertEquals("<html></html>", get.body())
        assertEquals("text/html; charset=utf-8", get.headers().firstValue("content-type").orElse(null))
        assertEquals("no-store", get.headers().firstValue("cache-control").orElse(null))

        val head = request("/plugins/$PLUGIN/ui/index.html", method = "HEAD")
        assertEquals(200, head.statusCode())
        assertEquals("", head.body())
        assertEquals("text/html; charset=utf-8", head.headers().firstValue("content-type").orElse(null))

        val post = request(
            path = "/plugins/$PLUGIN/ui/index.html",
            method = "POST",
            body = "x",
            contentType = "text/plain",
        )
        assertEquals(405, post.statusCode())
        assertEquals("GET, HEAD", post.headers().firstValue("allow").orElse(null))
    }

    @Test
    fun `unread request body is drained before the exchange closes`() {
        val lease = newLease()
        lease.assets("/", "panel/", WebAccess.Public)
        assets.response = { WebAsset("<html></html>".toByteArray(Charsets.UTF_8), "text/html; charset=utf-8") }
        start()

        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            // 405 不读取正文。正文比响应晚到时，残留字节会让关闭变成 RST，
            // 客户端连已经发出的响应正文都可能收不到。
            out.write(
                (
                    "POST /plugins/$PLUGIN/ui/index.html HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:$port\r\n" +
                        "Content-Type: text/plain\r\n" +
                        "Content-Length: 5\r\n" +
                        "\r\n"
                    ).toByteArray(Charsets.US_ASCII)
            )
            out.flush()
            Thread.sleep(100)
            try {
                out.write("hello".toByteArray(Charsets.US_ASCII))
                out.flush()
            } catch (_: IOException) {
                // 服务端提前关掉连接同样算这一类失败，交给下面的断言给出结论。
            }

            val rejected = readFullResponse(socket)
            assertTrue(rejected.startsWith("HTTP/1.1 405"), "期望 405，实际：${rejected.lineSequence().first()}")
            assertTrue(
                rejected.contains("""{"error":"method_not_allowed"}"""),
                "405 响应正文没有送达：$rejected",
            )

            // 正文已被读掉，连接可以继续复用，而不是被重置或关闭。
            out.write(
                ("GET /$PLUGIN/index.html HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n").toByteArray(Charsets.US_ASCII)
            )
            out.flush()
            val next = readFullResponse(socket)
            assertTrue(next.startsWith("HTTP/1.1 200"), "期望 200，实际：${next.lineSequence().first()}")
        }
    }

    @Test
    fun `asset failures map to 404 500 and 503`() {
        val lease = newLease()
        lease.assets("/", "panel/", WebAccess.Public)
        start(maxResponseBytes = 1024)

        assets.response = { null }
        assertEquals(404, request("/plugins/$PLUGIN/ui/missing.html").statusCode())

        assets.response = { throw IOException("disk") }
        assertEquals(500, request("/plugins/$PLUGIN/ui/broken.html").statusCode())

        assets.response = { throw WebAssetUnavailableException("paused") }
        assertEquals(503, request("/plugins/$PLUGIN/ui/paused.html").statusCode())

        assets.response = { WebAsset("x".repeat(2048).toByteArray(), "text/plain; charset=utf-8") }
        assertEquals(500, request("/plugins/$PLUGIN/ui/huge.txt").statusCode())

        assets.response = { WebAsset("x".toByteArray(), "text/plain\r\nX-Evil: 1") }
        assertEquals(500, request("/plugins/$PLUGIN/ui/bad.txt").statusCode())
    }

    @Test
    fun `assets are not read without permission`() {
        val lease = newLease()
        lease.assets("/", "panel/", WebAccess.Permission("server.read"))
        assets.response = { WebAsset("<html></html>".toByteArray(), "text/html; charset=utf-8") }
        start()

        assertEquals(401, request("/plugins/$PLUGIN/ui/index.html").statusCode())
        assertEquals(0, assets.calls.size)

        assertEquals(
            200,
            request(
                "/plugins/$PLUGIN/ui/index.html",
                headers = mapOf("Authorization" to "Bearer $TOKEN"),
            ).statusCode(),
        )
        assertEquals(1, assets.calls.size)
    }

    @Test
    fun `no content statuses never send a body`() {
        val lease = newLease()
        lease.get("/no-content", WebAccess.Public) {
            WebResponse(204, WebBody.Json(WebJson.Object(mapOf("hidden" to WebJson.Boolean(true)))))
        }
        lease.get("/not-modified", WebAccess.Public) {
            WebResponse(304, WebBody.Text("hidden"))
        }
        start()

        val noContent = request("/plugins/$PLUGIN/api/v1/no-content")
        assertEquals(204, noContent.statusCode())
        assertEquals("", noContent.body())
        assertNull(noContent.headers().firstValue("content-type").orElse(null))

        val notModified = request("/plugins/$PLUGIN/api/v1/not-modified")
        assertEquals(304, notModified.statusCode())
        assertEquals("", notModified.body())
        assertNull(notModified.headers().firstValue("content-type").orElse(null))
    }

    @Test
    fun `plugin responses with unpaired surrogates map to 500`() {
        val lease = newLease()
        lease.get("/broken-json", WebAccess.Public) {
            WebResponse.json(WebJson.String(String(charArrayOf('\uD800'))))
        }
        start()

        val response = request("/plugins/$PLUGIN/api/v1/broken-json")
        assertEquals(500, response.statusCode())
        // 固定通用错误文本：不把插件异常原文写进响应。
        assertEquals("""{"error":"internal_error"}""", response.body())
    }

    @Test
    fun `oversized text responses map to 500`() {
        val lease = newLease()
        lease.get("/big", WebAccess.Public) { WebResponse.text("x".repeat(2048)) }
        start(maxResponseBytes = 1024)

        val response = request("/plugins/$PLUGIN/api/v1/big")
        assertEquals(500, response.statusCode())
        assertEquals("""{"error":"internal_error"}""", response.body())
    }

    @Test
    fun `slow request body is cut off by the watchdog`() {
        val lease = newLease()
        lease.post("/echo", WebAccess.Public) { call -> WebResponse.text(call.request.body.text()) }
        lease.get("/ping", WebAccess.Public) { WebResponse.text("ok") }
        start(requestTimeout = Duration.ofMillis(500), workerThreads = 1, queuedRequests = 8)

        // 真实 socket 慢正文：只发一部分，看门狗必须能关闭 exchange 并释放唯一的工作线程。
        val slow = Socket("127.0.0.1", port)
        try {
            slow.soTimeout = 5000
            slow.getOutputStream().write(
                (
                    "POST /plugins/$PLUGIN/api/v1/echo HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:$port\r\n" +
                        "Content-Type: text/plain\r\n" +
                        "Content-Length: 100\r\n\r\n" +
                        "partial"
                    ).toByteArray(Charsets.US_ASCII),
            )
            slow.getOutputStream().flush()

            val text = readResponseHead(slow)
            // 能写就 504；写不出就关闭连接。两种情况都不能把工作线程永久占住。
            assertTrue(text.isEmpty() || text.startsWith("HTTP/1.1 504"), "意外响应：$text")

            // 慢客户端仍保持连接：如果工作线程还阻塞在正文读取，唯一 worker 会被占住，
            // 下面的请求就只能排队到超时。
            val ping = request("/plugins/$PLUGIN/api/v1/ping", timeout = Duration.ofSeconds(5))
            assertEquals(200, ping.statusCode())
            assertEquals("ok", ping.body())
        } finally {
            slow.close()
        }
    }

    @Test
    fun `cross origin requests are rejected even when host header matches origin`() {
        val lease = newLease()
        lease.get("/status", WebAccess.Public) { WebResponse.text("ok") }
        start()

        val evilOrigin = request(
            "/plugins/$PLUGIN/api/v1/status",
            headers = mapOf("Origin" to "http://evil.example:$port"),
        )
        assertEquals(403, evilOrigin.statusCode())

        // Host 与 Origin 一起伪造也必须拒绝：目标主机取自真实监听地址。
        val spoofed = rawRequest(
            "GET /plugins/$PLUGIN/api/v1/status HTTP/1.1\r\n" +
                "Host: evil.example:$port\r\n" +
                "Origin: http://evil.example:$port\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertTrue(spoofed.startsWith("HTTP/1.1 403"), "期望 403，实际：${spoofed.lineSequence().first()}")

        val sameOrigin = rawRequest(
            "GET /plugins/$PLUGIN/api/v1/status HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Origin: http://127.0.0.1:$port\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertTrue(sameOrigin.startsWith("HTTP/1.1 200"), "期望 200，实际：${sameOrigin.lineSequence().first()}")

        val localhostAlias = rawRequest(
            "GET /plugins/$PLUGIN/api/v1/status HTTP/1.1\r\n" +
                "Host: localhost:$port\r\n" +
                "Origin: http://localhost:$port\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertTrue(localhostAlias.startsWith("HTTP/1.1 200"), "期望 200，实际：${localhostAlias.lineSequence().first()}")

        val httpsOrigin = rawRequest(
            "GET /plugins/$PLUGIN/api/v1/status HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Origin: https://127.0.0.1:$port\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertTrue(httpsOrigin.startsWith("HTTP/1.1 403"), "期望 403，实际：${httpsOrigin.lineSequence().first()}")
    }

    @Test
    fun `unsupported methods are rejected with allow`() {
        val lease = newLease()
        lease.get("/status", WebAccess.Public) { WebResponse.text("ok") }
        start()

        val response = request("/plugins/$PLUGIN/api/v1/status", method = "OPTIONS")
        assertEquals(405, response.statusCode())
        assertNotNull(response.headers().firstValue("allow").orElse(null))
    }

    @Test
    fun `slow handler does not block other requests and owner limit applies`() {
        val lease = newLease()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        lease.get("/slow", WebAccess.Public) {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            WebResponse.text("done")
        }
        start(workerThreads = 4, maxConcurrentPerOwner = 1)

        val pending = CLIENT.sendAsync(
            HttpRequest.newBuilder(URI.create("$base/plugins/$PLUGIN/api/v1/slow")).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertTrue(started.await(5, TimeUnit.SECONDS))

        // 第一个请求仍阻塞时，第二个请求由另一个工作线程处理并命中租约并发上限。
        val second = request("/plugins/$PLUGIN/api/v1/slow")
        assertEquals(429, second.statusCode())

        release.countDown()
        val first = pending.get(10, TimeUnit.SECONDS)
        assertEquals(200, first.statusCode())
        assertEquals("done", first.body())
    }

    @Test
    fun `completed requests do not retain cancelled deadline tasks`() {
        val lease = newLease()
        lease.get("/deadline-cleanup", WebAccess.Public) { WebResponse.text("ok") }
        start(requestTimeout = Duration.ofMinutes(5), workerThreads = 1)
        val current = requireNotNull(server)
        val dispatcher = PluginHttpServer::class.java.getDeclaredField("dispatcher")
            .apply { isAccessible = true }.get(current) as RequestDispatcher
        val scheduler = PluginHttpServer::class.java.getDeclaredField("scheduler")
            .apply { isAccessible = true }.get(current) as ScheduledThreadPoolExecutor

        repeat(8) {
            assertEquals(200, request("/plugins/$PLUGIN/api/v1/deadline-cleanup").statusCode())
        }
        // HTTP 客户端收完正文不证明 handler 的 finally 已运行；唯一工作线程的 FIFO 屏障才证明。
        val requestsFinished = CountDownLatch(1)
        dispatcher.execute(Runnable { requestsFinished.countDown() })
        assertTrue(requestsFinished.await(5, TimeUnit.SECONDS), "所有请求收尾后应执行工作线程屏障")
        assertTrue(accessFactory.calls.all { !it.requestActive() })
        val retained = scheduler.queue.toList()
        assertTrue(retained.all { it is Future<*> && it.isCancelled }, "工作线程收尾后不应留下未取消的截止任务")
        assertTrue(retained.isEmpty(), "已完成请求的截止任务仍在队列中：" + retained.size)
    }

    @Test
    fun `requestActive turns false after the response finishes`() {
        val lease = newLease()
        lease.get("/ping", WebAccess.Public) { WebResponse.text("ok") }
        start()

        assertEquals(200, request("/plugins/$PLUGIN/api/v1/ping").statusCode())
        val record = accessFactory.calls.last()
        assertTrue(waitUntil(Duration.ofSeconds(5)) { !record.requestActive() })
    }

    @Test
    fun `close revokes in-flight requests releases the port and is idempotent`() {
        val lease = newLease()
        val started = CountDownLatch(1)
        val gate = CompletableFuture<WebResponse>()
        lease.getAsync("/pending", WebAccess.Public) {
            started.countDown()
            gate
        }
        val boundPort = start(requestTimeout = Duration.ofSeconds(30))

        val pending = CLIENT.sendAsync(
            HttpRequest.newBuilder(URI.create("$base/plugins/$PLUGIN/api/v1/pending")).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val record = accessFactory.calls.last()
        assertTrue(record.requestActive())

        server!!.close()
        server!!.close()
        server = null
        pending.cancel(true)

        assertTrue(waitUntil(Duration.ofSeconds(5)) { !record.requestActive() })
        assertTrue(waitUntil(Duration.ofSeconds(5)) {
            try {
                ServerSocket().use { socket ->
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress("127.0.0.1", boundPort))
                }
                true
            } catch (_: IOException) {
                false
            }
        }, "关闭后端口 $boundPort 应可重新绑定")
    }

    @Test
    fun `close racing request registration does not leave requests running`() {
        val lease = newLease()
        lease.get("/ping", WebAccess.Public) { WebResponse.text("ok") }
        start()
        val requests = Executors.newFixedThreadPool(4)
        try {
            repeat(24) { attempt ->
                val ready = CountDownLatch(1)
                val results = (1..4).map {
                    requests.submit<HttpResponse<String>> {
                        ready.await()
                        try {
                            request("/plugins/$PLUGIN/api/v1/ping", timeout = Duration.ofSeconds(2))
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
                ready.countDown()
                results.forEach { it.get(10, TimeUnit.SECONDS) }
                server!!.close()
                if (attempt < 23) {
                    server = null
                    start()
                }
            }
        } finally {
            requests.shutdownNow()
        }
        server!!.close()
        assertTrue(waitUntil(Duration.ofSeconds(5)) { accessFactory.calls.none { it.requestActive() } })
    }

    @Test
    fun `start twice is rejected and address is exposed after start`() {
        val lease = newLease()
        lease.get("/status", WebAccess.Public) { WebResponse.text("ok") }
        start()

        assertNotNull(server!!.address)
        assertEquals(port, server!!.address!!.port)
        assertThrows(IllegalStateException::class.java) { server!!.start() }
        server!!.close()
        assertNull(server!!.address)
        assertThrows(IllegalStateException::class.java) { server!!.start() }
    }

    private data class BodyFailureProbe(
        val firstFailure: Throwable?,
        val bytesFailure: Throwable?,
        val textFailure: Throwable?,
        val sizeFailure: Throwable?,
        val readsAtFailure: Int,
        val readsAfterRetries: Int,
    )

    private fun probeFailedBody(
        body: WebRequestBody,
        input: ReadCountingInputStream,
        afterFirstRead: () -> Unit = {},
    ): BodyFailureProbe {
        val firstFailure = runCatching { body.bytes() }.exceptionOrNull()
        val readsAtFailure = input.readCalls
        afterFirstRead()
        val bytesFailure = runCatching { body.bytes() }.exceptionOrNull()
        val textFailure = runCatching { body.text() }.exceptionOrNull()
        val sizeFailure = runCatching { body.size }.exceptionOrNull()
        // 在处理器响应前保存计数；宿主之后为干净关闭执行的 drain 不属于正文 API 重读。
        return BodyFailureProbe(firstFailure, bytesFailure, textFailure, sizeFailure,
            readsAtFailure, input.readCalls)
    }

    private fun assertStickyBodyFailure(probe: BodyFailureProbe, failureType: Class<out Throwable>) {
        assertAll(
            { assertTrue(failureType.isInstance(probe.firstFailure), "首读应按预期失败：" + probe.firstFailure) },
            { assertTrue(failureType.isInstance(probe.bytesFailure), "bytes() 不能把失败后的剩余片段当正文：" + probe.bytesFailure) },
            { assertTrue(failureType.isInstance(probe.textFailure), "text() 必须保留首读失败：" + probe.textFailure) },
            { assertTrue(failureType.isInstance(probe.sizeFailure), "size 必须保留首读失败：" + probe.sizeFailure) },
            { assertEquals(probe.readsAtFailure, probe.readsAfterRetries, "失败后的正文访问不能再次执行底层读取") },
        )
    }

    /** 仅测试反射借出 exchange 来计数/注入 IO，不给生产 API 添加测试钩子。 */
    private fun countRequestBodyReads(body: WebRequestBody, failure: IOException? = null): ReadCountingInputStream {
        val context = requireNotNull(body.javaClass.getDeclaredField("context")
            .apply { isAccessible = true }.get(body))
        val exchange = context.javaClass.getDeclaredField("exchange")
            .apply { isAccessible = true }.get(context) as HttpExchange
        val counting = ReadCountingInputStream(exchange.requestBody, failure)
        exchange.setStreams(counting, null)
        return counting
    }

    private class ReadCountingInputStream(
        private val delegate: InputStream,
        private var firstReadFailure: IOException?,
    ) : FilterInputStream(delegate) {
        var readCalls = 0
            private set

        override fun read(): Int {
            beforeRead()
            return delegate.read()
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            beforeRead()
            return delegate.read(bytes, offset, length)
        }

        private fun beforeRead() {
            readCalls++
            val failure = firstReadFailure
            firstReadFailure = null
            if (failure != null) throw failure
        }
    }

    private class RecordingAccessFactory : WebRequestAccessFactory {
        class Record(
            val owner: WebOwnerLease,
            val principal: WebPrincipal?,
            val access: WebAccess,
            val requestActive: () -> Boolean,
        )

        val calls = CopyOnWriteArrayList<Record>()

        override fun create(
            owner: WebOwnerLease,
            principal: WebPrincipal?,
            access: WebAccess,
            requestActive: () -> Boolean,
        ): ServerRequestAccess {
            calls += Record(owner, principal, access, requestActive)
            return FakeAccess(requestActive)
        }
    }

    private class FakeAccess(private val active: () -> Boolean) : ServerRequestAccess {
        override fun snapshot(): ApplicationSnapshot =
            ApplicationSnapshot(HostContext("test-application", 1), ApplicationState.READY, null)

        override fun submit(requestKey: String, action: ServerAction): OperationSubmission {
            check(active()) { "请求已结束" }
            return OperationSubmission.Rejected(OperationFailure.UNAVAILABLE)
        }

        override fun operation(id: OperationId): OperationLookup = OperationLookup.Missing
    }

    private class RecordingAssetResolver : WebAssetResolver {
        val calls = CopyOnWriteArrayList<WebResolution.AssetMatch>()

        @Volatile
        var response: ((WebResolution.AssetMatch) -> WebAsset?)? = null

        override fun read(match: WebResolution.AssetMatch, maxBytes: Int): WebAsset? {
            calls += match
            return response?.invoke(match)
        }
    }

    private companion object {
        const val PLUGIN = "demo"
        const val TOKEN = "test-token-0123456789abcdef"
        const val MAX_RAW_RESPONSE_BYTES = 8192

        val CLIENT: HttpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build()
    }
}
