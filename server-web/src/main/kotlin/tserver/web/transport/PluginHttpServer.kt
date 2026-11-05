package tserver.web.transport

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import tserver.api.application.ServerAccessDeniedException
import tserver.api.application.ServerRequestAccess
import tserver.api.web.WebAccess
import tserver.api.web.WebBody
import tserver.api.web.WebCall
import tserver.api.web.WebInputException
import tserver.api.web.WebInputFailure
import tserver.api.web.WebJson
import tserver.api.web.WebMethod
import tserver.api.web.WebPrincipal
import tserver.api.web.WebRequest
import tserver.api.web.WebRequestBody
import tserver.api.web.WebResponse
import tserver.web.registry.WebResolution
import tserver.web.registry.WebRouteRegistry
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 宿主 HTTP 监听适配器：认证、路由分发、线程、预算和错误映射都在这里。
 *
 * - 只用 JDK 21 自带的 [HttpServer]，只注册 `/` 一个 context，路径匹配完全交给
 *   [WebRouteRegistry]，并用 `requestURI.rawPath`（不是 decodedPath）解析。
 * - 插件代码只在独立有界线程池执行；全局排队受 [WebServerConfig.queuedRequests] 约束，
 *   单个插件租约的并发受 [WebServerConfig.maxConcurrentPerOwner] 约束。
 * - 认证使用常量时间比较；token 不写日志、不回显、不进入异常文本。
 * - 请求/响应正文、查询串、请求头、JSON 深度与节点数全部有界。
 *
 * 已知边界（可信插件约束）：插件是同一 JVM 内的可信代码。同步处理器如果一直阻塞，
 * 宿主不会用 `Thread.stop` 强制终止它，该工作线程会一直被占用到处理器自己返回；
 * 超时只撤销请求能力并关闭 exchange，不宣称已终止插件代码。
 */
class PluginHttpServer(
    private val registry: WebRouteRegistry,
    private val accessFactory: WebRequestAccessFactory,
    private val assets: WebAssetResolver,
    private val config: WebServerConfig,
) : AutoCloseable {

    private val codec = WebJsonCodec(config.maxJsonDepth, config.maxJsonNodes)
    private val dispatcher = RequestDispatcher(config.workerThreads, config.queuedRequests)
    private val ownerLimits = OwnerLimiter(config.maxConcurrentPerOwner)
    // 两个线程：一个慢客户端不能拖住所有请求的截止时间处理。
    private val scheduler = ScheduledThreadPoolExecutor(2) { runnable ->
        Thread(runnable, "tserver-web-deadline").apply { isDaemon = true }
    }.apply {
        // 正常请求会提前取消截止任务；立即移除，避免队列保留到原定截止时间。
        removeOnCancelPolicy = true
    }
    private val openRequests = ConcurrentHashMap.newKeySet<RequestContext>()
    private val requestSequence = AtomicLong()
    private val stateLock = Any()
    private val closed = AtomicBoolean(false)

    @Volatile
    private var server: HttpServer? = null

    @Volatile
    private var started = false

    @Volatile
    private var boundAddress: InetSocketAddress? = null

    @Volatile
    private var originPolicy: OriginPolicy? = null

    init {
        // 必须在进程内第一次 HttpServer.create 之前生效；只补未显式设置的属性。
        JvmHttpDefaults.applyOnce()
    }

    /** 未启动或已关闭时为 null；端口 0 启动后返回真实端口。 */
    val address: InetSocketAddress? get() = boundAddress

    /**
     * @throws IOException 绑定失败。失败时不会留下监听；已创建的工作线程随 [close] 释放，
     * 因此绑定失败后仍可换端口重试。
     */
    fun start(): InetSocketAddress {
        JvmHttpDefaults.applyOnce()
        synchronized(stateLock) {
            check(!closed.get()) { "PluginHttpServer 已关闭" }
            check(!started) { "PluginHttpServer 已经启动" }
            val bind = InetSocketAddress(InetAddress.getByName(config.bindAddress), config.port)
            val created = HttpServer.create(bind, BACKLOG)
            try {
                created.createContext("/", HttpHandler(::handleExchange))
                created.executor = dispatcher
                // 先发布地址与同源策略，再开始接收：避免首个请求看到“尚未启动”。
                val bound = created.address
                server = created
                started = true
                boundAddress = bound
                originPolicy = OriginPolicy.forAddress(bound)
                created.start()
            } catch (error: Throwable) {
                server = null
                started = false
                boundAddress = null
                originPolicy = null
                try {
                    created.stop(0)
                } catch (_: Exception) {
                    // 绑定失败后的清理不应掩盖原始异常。
                }
                throw error
            }
            return created.address
        }
    }

    /**
     * 幂等关闭：停止接收、关闭全部进行中的 exchange（含阻塞正文读取与异步等待）、
     * 有界等待工作线程并释放监听端口。
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val current = synchronized(stateLock) {
            val existing = server
            server = null
            started = false
            existing
        }
        dispatcher.stopAccepting()
        // 撤销所有在途请求：requestActive=false，并关闭 exchange 以解除阻塞读/写。
        openRequests.forEach { it.abort() }
        if (current != null) {
            try {
                current.stop(0)
            } catch (_: Exception) {
                // stop 的清理失败不能阻止释放其余资源。
            }
        }
        dispatcher.close()
        scheduler.shutdownNow()
        openRequests.clear()
        originPolicy = null
        boundAddress = null
    }

    private fun handleExchange(exchange: HttpExchange) {
        when (dispatcher.currentAdmission()) {
            RequestDispatcher.Admission.QUEUE_FULL -> {
                sendImmediate(exchange, 429, "too_many_requests")
                return
            }

            RequestDispatcher.Admission.STOPPING -> {
                sendImmediate(exchange, 503, "server_stopping")
                return
            }

            RequestDispatcher.Admission.ACCEPTED -> Unit
        }
        val context = RequestContext(exchange)
        // 登记与关闭互斥：close 在同一把锁下撤销全部已登记请求；登记后复查关闭标志，
        // 避免请求落在“初次检查”和“加入集合”之间而逃过撤销。
        synchronized(stateLock) {
            if (closed.get() || !started) {
                sendImmediate(exchange, 503, "server_stopping")
                return
            }
            openRequests.add(context)
        }
        var deadline: ScheduledFuture<*>? = null
        try {
            // 只在这里吞掉调度拒绝：close 已撤销本次请求，不写响应也不进入处理器。
            // 不能扩大捕获范围，否则插件处理器自己抛出的同名异常也会被静默吞掉。
            deadline = try {
                scheduler.schedule(
                    { onDeadline(context) },
                    config.requestTimeout.toMillis(),
                    TimeUnit.MILLISECONDS,
                )
            } catch (_: RejectedExecutionException) {
                return
            }
            process(context)
        } catch (_: WebClientAbortException) {
            // 客户端已断开或请求已超时关闭：不写响应。
        } catch (fatal: Error) {
            context.closeExchange()
            throw fatal
        } catch (error: Throwable) {
            val mapped = mapFailure(error)
            if (mapped != null) sendError(context, mapped)
        } finally {
            deadline?.cancel(false)
            context.requestActive.set(false)
            openRequests.remove(context)
            // 可能仍有写者在写（超时看门狗）：只在无人写时才关闭，避免截断已发出的响应。
            context.requestClose()
        }
    }

    private fun process(context: RequestContext) {
        val exchange = context.exchange
        val method = webMethodOf(exchange.requestMethod)
            ?: throw TransportError(405, "method_not_allowed", allow = ALLOWED_METHODS)
        val headers = snapshotHeaders(exchange)
        enforceOrigin(headers)
        val uri = exchange.requestURI ?: throw TransportError(400, "bad_request")
        val rawPath = uri.rawPath ?: throw TransportError(400, "bad_request")

        when (val resolution = registry.resolve(method, rawPath)) {
            WebResolution.NotFound -> throw TransportError(404, "not_found")
            is WebResolution.InvalidPath -> throw TransportError(400, "invalid_path")
            is WebResolution.AssetMatch -> serveAsset(context, resolution, method, headers)
            is WebResolution.RouteMatch -> serveRoute(context, resolution, method, headers, uri.rawQuery)
        }
    }

    private fun serveRoute(
        context: RequestContext,
        match: WebResolution.RouteMatch,
        method: WebMethod,
        headers: Map<String, List<String>>,
        rawQuery: String?,
    ) {
        val principal = authenticate(headers)
        requireAccess(match.access, principal)
        if (!match.isActive()) throw TransportError(503, "plugin_unavailable")
        if (!ownerLimits.tryAcquire(match.lease)) throw TransportError(429, "too_many_requests")
        try {
            val declaredLength = declaredBodyLength(headers)
            val query = parseQuery(rawQuery)
            val body = HttpRequestBody(context, declaredLength, contentTypeOf(headers))
            // 只把“当前请求是否仍活跃”交给宿主；已受理的操作由 runtime 用独立授权持有，
            // 不会因为这次 HTTP 响应正常结束而被撤销。
            val active = context.requestActive
            val requestAccess = accessFactory.create(match.lease, principal, match.access) { active.get() }
            // 认证头属于宿主凭据，不能交给插件；principal 已经是认证结果。
            val requestHeaders = headersForPlugin(headers)
            val request = HttpWebRequest(
                requestId = "req-" + requestSequence.incrementAndGet(),
                method = method,
                path = match.canonicalPath,
                pathParameters = match.pathParameters,
                query = query,
                headers = requestHeaders,
                body = body,
            )
            val call = HttpWebCall(request, principal, match.access, requestAccess)

            val response = awaitHandler(context, match, call)
            if (context.timedOut) return
            if (!match.isActive()) throw TransportError(503, "plugin_unavailable")
            sendResponse(context, response, method)
        } finally {
            ownerLimits.release(match.lease)
        }
    }

    private fun serveAsset(
        context: RequestContext,
        match: WebResolution.AssetMatch,
        method: WebMethod,
        headers: Map<String, List<String>>,
    ) {
        if (method != WebMethod.GET && method != WebMethod.HEAD) {
            throw TransportError(405, "method_not_allowed", allow = "GET, HEAD")
        }
        val principal = authenticate(headers)
        requireAccess(match.access, principal)
        // 权限与租约检查都在读取资产之前，撤销的租约不会触发磁盘/jar 读取。
        if (!match.isActive()) throw TransportError(503, "plugin_unavailable")
        if (!ownerLimits.tryAcquire(match.lease)) throw TransportError(429, "too_many_requests")
        try {
            val asset = (
                try {
                    assets.read(match, config.maxResponseBytes)
                } catch (fatal: Error) {
                    throw fatal
                } catch (error: WebAssetUnavailableException) {
                    throw TransportError(503, "asset_unavailable", error)
                } catch (error: IOException) {
                    throw TransportError(500, "internal_error", error)
                } catch (error: Exception) {
                    throw TransportError(500, "internal_error", error)
                }
                ) ?: throw TransportError(404, "not_found")
            if (asset.bytes.size > config.maxResponseBytes) {
                throw TransportError(500, "internal_error")
            }
            if (!MediaTypes.isValid(asset.contentType)) {
                throw TransportError(500, "internal_error")
            }
            if (!match.isActive()) throw TransportError(503, "plugin_unavailable")
            send(context, 200, asset.bytes, asset.contentType)
        } finally {
            ownerLimits.release(match.lease)
        }
    }

    private fun awaitHandler(
        context: RequestContext,
        match: WebResolution.RouteMatch,
        call: WebCall,
    ): WebResponse {
        val stage: CompletionStage<WebResponse>? = try {
            match.handler.handle(call)
        } catch (fatal: Error) {
            throw fatal
        }
        if (stage == null) throw TransportError(500, "internal_error")
        val future = stage.toCompletableFuture()
        val remaining = context.remainingNanos()
        if (remaining <= 0L) {
            future.cancel(true)
            throw TransportError(504, "timeout")
        }
        return try {
            future.get(remaining, TimeUnit.NANOSECONDS)
        } catch (error: TimeoutException) {
            future.cancel(true)
            throw TransportError(504, "timeout", error)
        } catch (error: ExecutionException) {
            throw error.cause ?: TransportError(500, "internal_error", error)
        } catch (error: CancellationException) {
            throw TransportError(503, "plugin_unavailable", error)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(true)
            throw TransportError(503, "plugin_unavailable", error)
        }
    }

    /** 超时：能写就返回 504，否则直接关闭 exchange；无论哪种都先撤销 requestActive。 */
    private fun onDeadline(context: RequestContext) {
        if (!context.markTimedOut()) return
        if (context.tryClaimResponse()) {
            writeRaw(context, 504, errorPayload("timeout"), MediaTypes.JSON, emptyMap())
        } else if (!context.responseStarted) {
            // 写者还停在响应前的正文 drain 上：关闭 exchange 解除阻塞读，此时没有响应字节可截断。
            context.closeExchange()
        } else {
            // 有写者正在写响应：不能抢着关闭，否则会截断对方已声明的正文。
            context.requestClose()
        }
    }

    private fun sendResponse(context: RequestContext, response: WebResponse, method: WebMethod) {
        val noBody = method == WebMethod.HEAD || response.status == 204 || response.status == 304
        var payload: ByteArray? = null
        var contentType: String? = null
        when (val body = response.body) {
            WebBody.Empty -> Unit
            is WebBody.Text -> {
                contentType = MediaTypes.TEXT
                if (!noBody) {
                    // UTF-8 字节数 ≥ UTF-16 code unit 数，先按长度拒绝，避免为超长字符串
                    // 先分配一整份字节数组；多字节展开仍由下面的字节预算兜住。
                    if (body.value.length > config.maxResponseBytes) {
                        throw TransportError(500, "internal_error")
                    }
                    payload = body.value.toByteArray(StandardCharsets.UTF_8)
                }
            }

            is WebBody.Json -> {
                contentType = MediaTypes.JSON
                if (!noBody) {
                    payload = try {
                        codec.encode(body.value, config.maxResponseBytes)
                    } catch (error: WebResponseEncodingException) {
                        throw TransportError(500, "internal_error", error)
                    }
                }
            }
        }
        val encoded = payload
        if (encoded != null && encoded.size > config.maxResponseBytes) {
            throw TransportError(500, "internal_error")
        }
        send(context, response.status, payload, contentType, response.headers)
    }

    private fun sendError(context: RequestContext, error: TransportError) {
        val extra = if (error.allow == null) {
            emptyMap()
        } else {
            mapOf("Allow" to listOf(error.allow))
        }
        send(context, error.status, errorPayload(error.code), MediaTypes.JSON, extra)
    }

    private fun send(
        context: RequestContext,
        status: Int,
        payload: ByteArray?,
        contentType: String?,
        pluginHeaders: Map<String, List<String>> = emptyMap(),
    ) {
        if (!context.tryClaimResponse()) {
            // 已写过或另一个线程正在写；关闭交给当前写者，避免截断响应。
            return
        }
        writeRaw(context, status, payload, contentType, pluginHeaders)
    }

    private fun writeRaw(
        context: RequestContext,
        status: Int,
        payload: ByteArray?,
        contentType: String?,
        pluginHeaders: Map<String, List<String>>,
    ) {
        val exchange = context.exchange
        val headRequest = exchange.requestMethod.equals("HEAD", ignoreCase = true)
        val bodyForbidden = status == 204 || status == 304
        val noBody = headRequest || bodyForbidden
        try {
            // 必须在写响应之前读掉正文：响应正文一关闭，JDK 就会连带关掉请求流，
            // 而 DrainAmount=0 时 JDK 不替我们 drain，残留字节会让关闭变成 RST。
            // 超时路径已经过了 deadline，没有看门狗兜底，不能再阻塞。
            if (!context.timedOut) drainRequestBody(exchange, blocking = true)
            val headers = exchange.responseHeaders
            headers.set("Cache-Control", "no-store")
            headers.set("X-Content-Type-Options", "nosniff")
            pluginHeaders.forEach { (name, values) -> values.forEach { headers.add(name, it) } }
            // HEAD 没有正文，但仍要报告与 GET 相同的 Content-Type；204/304 不带 Content-Type。
            if (!bodyForbidden && contentType != null) headers.set("Content-Type", contentType)
            if (status == 401) headers.set("WWW-Authenticate", "Bearer")
            val length = if (noBody || payload == null) -1L else payload.size.toLong()
            context.markResponseStarted()
            exchange.sendResponseHeaders(status, length)
            if (!noBody && payload != null && payload.isNotEmpty()) {
                exchange.responseBody.use { it.write(payload) }
            }
        } catch (_: IOException) {
            // 客户端断开或超时关闭；不写二次响应。
        } catch (_: IllegalArgumentException) {
            // 响应头非法：API 已校验插件头，这里只兜住 JDK 的边界检查。
        } finally {
            context.finishWrite()
        }
    }

    private fun sendImmediate(exchange: HttpExchange, status: Int, code: String) {
        val payload = errorPayload(code)
        val headRequest = exchange.requestMethod.equals("HEAD", ignoreCase = true)
        try {
            // 这条路径没有请求超时看门狗兜底，只读走已到达的字节，不能阻塞关闭流程。
            drainRequestBody(exchange, blocking = false)
            val headers = exchange.responseHeaders
            headers.set("Cache-Control", "no-store")
            headers.set("X-Content-Type-Options", "nosniff")
            if (!headRequest) headers.set("Content-Type", MediaTypes.JSON)
            if (status == 401) headers.set("WWW-Authenticate", "Bearer")
            exchange.sendResponseHeaders(status, if (headRequest) -1L else payload.size.toLong())
            if (!headRequest) exchange.responseBody.use { it.write(payload) }
        } catch (_: IOException) {
            // 客户端已断开
        } catch (_: IllegalArgumentException) {
            // 理论上不会发生
        } finally {
            try {
                exchange.close()
            } catch (_: Exception) {
                // 关闭失败不掩盖原始结果
            }
        }
    }

    /**
     * 关闭前读掉请求正文。JDK 在正文没读完时就关闭连接，接收缓冲里残留的字节会让 Windows
     * 以 RST 收尾，客户端可能连已经发出的响应正文都收不到；读走后才是干净的 FIN。
     * 预算取正文上限：超过上限的正文本就会被拒绝，读一部分同样收在 RST 上，不如不读。
     * 阻塞模式由 deadline 看门狗关闭 exchange 解除（见 [onDeadline]）。
     */
    private fun drainRequestBody(exchange: HttpExchange, blocking: Boolean) {
        val body = try {
            exchange.requestBody ?: return
        } catch (_: Exception) {
            return
        }
        val declared = try {
            exchange.requestHeaders.getFirst("Content-Length")?.trim()?.toLongOrNull()
        } catch (_: Exception) {
            null
        }
        if (declared != null && (declared < 0L || declared > config.maxRequestBytes.toLong())) return
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var budget = config.maxRequestBytes
        while (budget > 0) {
            var limit = minOf(buffer.size, budget)
            if (!blocking) {
                // available() 只报告 JDK 已读入缓冲的数据，按它读不会阻塞。
                val arrived = try { body.available() } catch (_: Exception) { return }
                if (arrived <= 0) return
                limit = minOf(limit, arrived)
            }
            val read = try { body.read(buffer, 0, limit) } catch (_: Exception) { return }
            if (read <= 0) return
            budget -= read
        }
    }

    private fun errorPayload(code: String): ByteArray =
        """{"error":"$code"}""".toByteArray(StandardCharsets.UTF_8)

    private fun enforceOrigin(headers: Map<String, List<String>>) {
        val origins = headers["origin"] ?: return
        if (origins.size != 1) throw TransportError(403, "cross_origin_forbidden")
        val policy = originPolicy ?: throw TransportError(503, "server_stopping")
        if (!policy.isSameOrigin(origins[0])) throw TransportError(403, "cross_origin_forbidden")
    }

    /** 常量时间比较；不接受多个 Authorization 头，也不接受非 Bearer 方案。 */
    private fun authenticate(headers: Map<String, List<String>>): WebPrincipal? {
        val values = headers["authorization"] ?: return null
        if (values.size != 1) throw TransportError(401, "unauthorized")
        val raw = values[0]
        val separator = raw.indexOf(' ')
        if (separator <= 0 || separator == raw.length - 1) throw TransportError(401, "unauthorized")
        val scheme = raw.substring(0, separator)
        if (!scheme.equals("Bearer", ignoreCase = true)) throw TransportError(401, "unauthorized")
        val token = raw.substring(separator + 1).trim()
        if (!constantTimeEquals(token, config.token)) throw TransportError(401, "unauthorized")
        return ADMINISTRATOR
    }

    private fun requireAccess(access: WebAccess, principal: WebPrincipal?) {
        when (access) {
            WebAccess.Public -> Unit
            is WebAccess.Permission -> {
                if (principal == null) throw TransportError(401, "unauthorized")
                if ("*" !in principal.permissions && access.name !in principal.permissions) {
                    throw TransportError(403, "forbidden")
                }
            }
        }
    }

    private fun snapshotHeaders(exchange: HttpExchange): Map<String, List<String>> {
        val result = LinkedHashMap<String, List<String>>()
        var total = 0
        for ((name, values) in exchange.requestHeaders) {
            if (result.size >= MAX_HEADER_COUNT) throw TransportError(400, "too_many_headers")
            total += name.length
            values.forEach { total += it.length }
            if (total > MAX_HEADER_BYTES) throw TransportError(400, "headers_too_large")
            val key = name.lowercase(Locale.ROOT)
            val previous = result[key]
            result[key] = if (previous == null) {
                Collections.unmodifiableList(ArrayList(values))
            } else {
                Collections.unmodifiableList(ArrayList(previous + values))
            }
        }
        return Collections.unmodifiableMap(result)
    }

    /**
     * 插件只拿到业务请求头；宿主的认证凭据（包括代理凭据）在认证完成后剥离。
     * 认证本身始终使用 [snapshotHeaders] 的原始快照。
     */
    private fun headersForPlugin(headers: Map<String, List<String>>): Map<String, List<String>> {
        if (headers.keys.none { it in PLUGIN_HIDDEN_HEADER_NAMES }) return headers
        val visible = LinkedHashMap<String, List<String>>(headers.size)
        headers.forEach { (name, values) ->
            if (name !in PLUGIN_HIDDEN_HEADER_NAMES) visible[name] = values
        }
        return Collections.unmodifiableMap(visible)
    }

    private fun declaredBodyLength(headers: Map<String, List<String>>): Long {
        val transferEncoding = headers["transfer-encoding"].orEmpty()
        if (transferEncoding.isNotEmpty()) {
            if (headers.containsKey("content-length")) throw TransportError(400, "bad_request")
            if (transferEncoding.size != 1 || !transferEncoding[0].trim().equals("chunked", ignoreCase = true)) {
                throw TransportError(400, "bad_request")
            }
            return UNKNOWN_LENGTH
        }
        val values = headers["content-length"] ?: return 0L
        if (values.size != 1) throw TransportError(400, "bad_request")
        val raw = values[0].trim()
        if (raw.isEmpty() || raw.any { it !in '0'..'9' }) throw TransportError(400, "bad_request")
        val parsed = raw.toLongOrNull() ?: throw TransportError(413, "payload_too_large")
        if (parsed > config.maxRequestBytes.toLong()) throw TransportError(413, "payload_too_large")
        return parsed
    }

    private fun contentTypeOf(headers: Map<String, List<String>>): String? {
        val values = headers["content-type"] ?: return null
        if (values.size != 1) throw TransportError(400, "bad_request")
        return values[0]
    }

    private fun parseQuery(rawQuery: String?): Map<String, List<String>> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        if (rawQuery.length > MAX_QUERY_LENGTH) throw TransportError(400, "invalid_query")
        val result = LinkedHashMap<String, MutableList<String>>()
        var total = 0
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val equals = pair.indexOf('=')
            val nameRaw = if (equals < 0) pair else pair.substring(0, equals)
            val valueRaw = if (equals < 0) "" else pair.substring(equals + 1)
            val name: String
            val value: String
            try {
                name = FormEncoding.decodeComponent(nameRaw)
                value = FormEncoding.decodeComponent(valueRaw)
            } catch (_: IllegalArgumentException) {
                throw TransportError(400, "invalid_query")
            }
            if (name.isEmpty()) throw TransportError(400, "invalid_query")
            if (result.size >= MAX_QUERY_PARAMETERS && !result.containsKey(name)) {
                throw TransportError(400, "invalid_query")
            }
            total += name.length + value.length
            if (total > MAX_QUERY_BYTES) throw TransportError(400, "invalid_query")
            result.getOrPut(name) { ArrayList() }.add(value)
        }
        val copy = LinkedHashMap<String, List<String>>(result.size)
        result.forEach { (name, values) -> copy[name] = Collections.unmodifiableList(values) }
        return Collections.unmodifiableMap(copy)
    }

    /** 把处理器/正文/访问控制的异常统一映射为固定状态码；致命错误继续向上抛。 */
    private fun mapFailure(error: Throwable): TransportError? {
        val cause = unwrapCompletion(error)
        return when (cause) {
            is TransportError -> cause
            is WebClientAbortException -> null
            is WebPayloadTooLargeException -> TransportError(413, "payload_too_large", cause)
            is WebInputException -> when (cause.reason) {
                WebInputFailure.INVALID_ARGUMENT -> TransportError(400, "invalid_argument", cause)
                WebInputFailure.INVALID_UTF8 -> TransportError(400, "invalid_utf8", cause)
                WebInputFailure.INVALID_JSON -> TransportError(400, "invalid_json", cause)
                WebInputFailure.UNSUPPORTED_MEDIA_TYPE -> TransportError(415, "unsupported_media_type", cause)
            }

            is ServerAccessDeniedException -> TransportError(403, "forbidden", cause)
            is WebAssetUnavailableException -> TransportError(503, "asset_unavailable", cause)
            is WebResponseEncodingException -> TransportError(500, "internal_error", cause)
            is Error -> throw cause
            else -> TransportError(500, "internal_error", cause)
        }
    }

    private fun unwrapCompletion(error: Throwable): Throwable {
        var current: Throwable? = error
        while (true) {
            val next = current ?: return error
            current = when (next) {
                is CompletionException -> next.cause
                is ExecutionException -> next.cause
                else -> return next
            }
        }
    }

    private fun constantTimeEquals(candidate: String, expected: String): Boolean =
        MessageDigest.isEqual(
            candidate.toByteArray(StandardCharsets.UTF_8),
            expected.toByteArray(StandardCharsets.UTF_8),
        )

    private fun webMethodOf(raw: String?): WebMethod? = when (raw?.uppercase(Locale.ROOT)) {
        "GET" -> WebMethod.GET
        "POST" -> WebMethod.POST
        "PUT" -> WebMethod.PUT
        "PATCH" -> WebMethod.PATCH
        "DELETE" -> WebMethod.DELETE
        "HEAD" -> WebMethod.HEAD
        else -> null
    }

    private inner class RequestContext(val exchange: HttpExchange) {
        val requestActive = AtomicBoolean(true)
        /** 0=无人写，1=正在写，2=已写完/已关闭；CAS 保证“写响应”和“关闭”互斥。 */
        private val gateState = AtomicInteger(GATE_OPEN)
        private val finished = AtomicBoolean(false)
        private val exchangeClosed = AtomicBoolean(false)
        private val deadlineNanos = System.nanoTime() + config.requestTimeout.toNanos()

        @Volatile
        var timedOut = false
            private set

        /** 响应头是否已发出；此前写者可能在 drain 正文，关闭 exchange 不会截断任何响应字节。 */
        @Volatile
        var responseStarted = false
            private set

        fun markResponseStarted() {
            responseStarted = true
        }

        fun remainingNanos(): Long = deadlineNanos - System.nanoTime()

        /** 返回 false 表示请求已结束；超时与正常响应共用一个闸门，避免写两次。 */
        fun markTimedOut(): Boolean {
            if (finished.get()) return false
            timedOut = true
            requestActive.set(false)
            return true
        }

        /** 只有拿到闸门的线程可以写响应；写入方负责在结束时关闭 exchange。 */
        fun tryClaimResponse(): Boolean = gateState.compareAndSet(GATE_OPEN, GATE_WRITING)

        /** 写者结束：标记完成、撤销 requestActive 并关闭 exchange。 */
        fun finishWrite() {
            finished.set(true)
            requestActive.set(false)
            gateState.set(GATE_CLOSED)
            closeExchange()
        }

        /**
         * 请求结束但可能仍有写者：无人写时才立即关闭。
         * 直接 closeExchange 会截断另一个线程刚发出响应头、还没写完的正文。
         */
        fun requestClose() {
            if (gateState.compareAndSet(GATE_OPEN, GATE_CLOSED)) closeExchange()
        }

        /** 停止服务时强制撤销：先撤销 requestActive，再关闭 exchange 解除阻塞读写。 */
        fun abort() {
            timedOut = true
            requestActive.set(false)
            gateState.set(GATE_CLOSED)
            closeExchange()
        }

        fun closeExchange() {
            if (!exchangeClosed.compareAndSet(false, true)) return
            try {
                exchange.close()
            } catch (_: Exception) {
                // 关闭失败不影响后续清理
            }
        }
    }

    private inner class HttpRequestBody(
        private val context: RequestContext,
        private val declaredLength: Long,
        private val contentType: String?,
    ) : WebRequestBody {
        private val lock = Any()
        private var cached: ByteArray? = null
        private var readFailure: Exception? = null

        override val size: Long get() = load().size.toLong()

        override fun bytes(): ByteArray = load().copyOf()

        override fun text(): String = StrictUtf8.decode(load())

        override fun json(): WebJson {
            if (!MediaTypes.isJson(contentType)) throw WebInputException(WebInputFailure.UNSUPPORTED_MEDIA_TYPE)
            return codec.parse(load())
        }

        /** 成功与读取失败均缓存；流在失败前可能已前进，不能把剩余片段当完整正文重读。 */
        private fun load(): ByteArray = synchronized(lock) {
            cached?.let { return it }
            readFailure?.let { throw it }
            try {
                readBody().also { cached = it }
            } catch (error: Exception) {
                readFailure = error
                throw error
            }
        }

        /** 限长读取（含 chunked）；仅由 load 在持锁时调用，致命 Error 保持原样传播。 */
        private fun readBody(): ByteArray {
            if (!context.requestActive.get()) throw WebClientAbortException()
            if (declaredLength > config.maxRequestBytes.toLong()) {
                throw WebPayloadTooLargeException("Content-Length 超过上限")
            }
            val input = context.exchange.requestBody ?: throw TransportError(400, "bad_request")
            val output = ByteArrayOutputStream(minOf(config.maxRequestBytes, 8192))
            val buffer = ByteArray(READ_BUFFER_BYTES)
            var total = 0
            while (true) {
                val read = try {
                    input.read(buffer)
                } catch (_: IOException) {
                    throw WebClientAbortException()
                }
                if (read < 0) break
                if (read == 0) continue
                total += read
                if (total > config.maxRequestBytes) throw WebPayloadTooLargeException("正文超过上限")
                output.write(buffer, 0, read)
                if (!context.requestActive.get()) throw WebClientAbortException()
            }
            val data = output.toByteArray()
            if (declaredLength >= 0 && data.size.toLong() != declaredLength) {
                throw WebInputException(WebInputFailure.INVALID_ARGUMENT)
            }
            return data
        }
    }

    private class HttpWebRequest(
        override val requestId: String,
        override val method: WebMethod,
        override val path: String,
        override val pathParameters: Map<String, String>,
        override val query: Map<String, List<String>>,
        override val headers: Map<String, List<String>>,
        override val body: WebRequestBody,
    ) : WebRequest

    private class HttpWebCall(
        override val request: WebRequest,
        override val principal: WebPrincipal?,
        override val access: WebAccess,
        override val server: ServerRequestAccess,
    ) : WebCall

    private object AdministratorPrincipal : WebPrincipal {
        override val subject: String = "administrator"
        override val permissions: Set<String> = Collections.unmodifiableSet(setOf("*"))
        override fun toString(): String = "WebPrincipal(administrator)"
    }

    private companion object {
        const val BACKLOG = 64
        const val MAX_HEADER_COUNT = 64
        const val MAX_HEADER_BYTES = 16 * 1024
        const val MAX_QUERY_LENGTH = 8 * 1024
        const val MAX_QUERY_PARAMETERS = 128
        const val MAX_QUERY_BYTES = 16 * 1024
        const val READ_BUFFER_BYTES = 8192
        const val UNKNOWN_LENGTH = -1L
        const val ALLOWED_METHODS = "GET, HEAD, POST, PUT, PATCH, DELETE"
        const val GATE_OPEN = 0
        const val GATE_WRITING = 1
        const val GATE_CLOSED = 2

        val PLUGIN_HIDDEN_HEADER_NAMES = setOf("authorization", "proxy-authorization")
        val ADMINISTRATOR: WebPrincipal = AdministratorPrincipal
    }
}
