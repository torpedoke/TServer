package tserver.launcher.bootstrap

import tserver.launcher.deployment.DeploymentCleanup
import tserver.runtime.application.ApplicationHostedRoom
import tserver.runtime.application.RoomHost
import tserver.runtime.application.RoomHostApplicationBackend

import example.launcher.LauncherAppPlugin
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.OperationState
import tserver.api.application.OperationSubmission
import tserver.api.application.RoomContext
import tserver.api.application.RoomSnapshot
import tserver.api.application.RoomState
import tserver.api.application.ServerAction
import tserver.api.web.WebAccess
import tserver.api.web.WebMethod
import tserver.api.web.WebPrincipal
import tserver.game.OperationResult
import tserver.game.OperationResult.Accepted
import tserver.runtime.SessionEndOperation
import tserver.runtime.application.ApplicationBackend
import tserver.runtime.application.BackendExecution
import tserver.runtime.application.BackendResult
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.io.PluginWorkDrainingException
import tserver.api.application.ApplicationPluginContext
import tserver.api.io.*
import java.util.function.BiConsumer
import tserver.web.registry.WebResolution
import tserver.web.registry.WebRouteRegistry
import tserver.web.transport.WebAssetResolver
import tserver.web.transport.WebRequestAccessFactory

class WebApplicationRuntimeTest {
    @Test
    fun `close during start waits and releases the listener created by start`(@TempDir root: Path) {
        writeEnabledWebConfig(root)
        val factoryEntered = CountDownLatch(1)
        val allowFactory = CountDownLatch(1)
        val transport = FakeTransport()
        val runtime = WebApplicationRuntime(
            WebConfiguration.load(root, emptyMap()), FakeBackend(), null, null,
            WebTransportFactory { _, _, _, _ ->
                factoryEntered.countDown()
                check(allowFactory.await(5, TimeUnit.SECONDS)) { "测试未释放传输创建" }
                transport
            },
        )

        val started = CompletableFuture<InetSocketAddress?>()
        val startThread = Thread({
            try {
                started.complete(runtime.start())
            } catch (error: Throwable) {
                started.completeExceptionally(error)
            }
        }, "web-start-test").apply { isDaemon = true }
        startThread.start()
        assertTrue(factoryEntered.await(5, TimeUnit.SECONDS))

        val closeAttempted = CountDownLatch(1)
        val closed = CompletableFuture<Unit>()
        val closeThread = Thread({
            closeAttempted.countDown()
            try {
                runtime.close()
                closed.complete(Unit)
            } catch (error: Throwable) {
                closed.completeExceptionally(error)
            }
        }, "web-close-test").apply { isDaemon = true }
        closeThread.start()
        try {
            assertTrue(closeAttempted.await(5, TimeUnit.SECONDS))
            // close 必须等 start 完成，不能在传输尚未登记时提前标记关闭后泄漏监听。
            assertThrows(TimeoutException::class.java) { closed.get(200, TimeUnit.MILLISECONDS) }

            allowFactory.countDown()
            assertNotNull(started.get(5, TimeUnit.SECONDS))
            closed.get(5, TimeUnit.SECONDS)
            assertTrue(transport.closed)
            assertNull(runtime.address())
            assertFalse(runtime.isRunning())
        } finally {
            allowFactory.countDown()
            startThread.join(5_000)
            closeThread.join(5_000)
        }
    }

    @Test
    fun `disabled web still enables application plugins without a transport`(@TempDir root: Path) {
        clearObservations()
        val pluginsDir = root.resolve("plugins")
        LauncherPluginJars.writeApplicationPlugin(pluginsDir, LauncherAppPlugin.ID, LauncherAppPlugin::class.java)
        val catalog = PluginCatalog.scan(pluginsDir, emptySet())
        var created = false
        val runtime = WebApplicationRuntime(
            // 默认配置 enabled=false 且 token 为空：启动时不得求值传输配置。
            WebConfiguration.load(root, emptyMap()), FakeBackend(), pluginsDir, catalog,
            WebTransportFactory { _, _, _, _ ->
                created = true
                FakeTransport()
            },
        )
        assertNull(runtime.start())
        // 只有监听被条件化；关闭时不构造传输。
        assertFalse(created)
        assertNull(runtime.address())
        // 应用插件生命周期独立于 HTTP 开关。
        assertTrue(runtime.enabledApplicationPluginIds().contains(LauncherAppPlugin.ID))
        assertEquals("1", System.getProperty(LauncherAppPlugin.ENABLED_COUNT))
        runtime.close()
        assertTrue(runtime.enabledApplicationPluginIds().isEmpty())
        assertEquals("1", System.getProperty(LauncherAppPlugin.DISABLED_COUNT))
    }

    @Test
    fun `failed cleanup is reported and retried on the next close`(@TempDir root: Path) {
        clearObservations()
        System.setProperty(LauncherAppPlugin.FAIL_RESOURCE_CLOSE, "true")
        try {
            writeEnabledWebConfig(root)
            val pluginsDir = root.resolve("plugins")
            LauncherPluginJars.writeApplicationPlugin(pluginsDir, LauncherAppPlugin.ID, LauncherAppPlugin::class.java)
            val catalog = PluginCatalog.scan(pluginsDir, emptySet())
            val transport = FakeTransport()
            var registry: WebRouteRegistry? = null
            val runtime = WebApplicationRuntime(
                WebConfiguration.load(root, emptyMap()), FakeBackend(), pluginsDir, catalog,
                WebTransportFactory { routes, _, _, _ -> registry = routes; transport },
            )
            runtime.start()
            assertFalse(transport.closed)

            // 首次清理：监听与路由已撤，资源关闭失败必须抛出而不是被吞掉。
            val failure = assertThrows(IllegalStateException::class.java) { runtime.close() }
            assertTrue(failure.message.orEmpty().contains("测试资源首次关闭失败"))
            assertTrue(transport.closed)
            assertNull(runtime.address())
            assertEquals(WebResolution.NotFound,
                requireNotNull(registry).resolve(WebMethod.GET, "/plugins/${LauncherAppPlugin.ID}/api/v1/ping"))
            assertEquals("1", System.getProperty(LauncherAppPlugin.RESOURCE_ATTEMPTS))
            assertNull(System.getProperty(LauncherAppPlugin.RESOURCE_CLOSED))

            // 第二次 close 只重试未完成组件，不重复 onDisable，最终确认完成。
            runtime.close()
            assertEquals("2", System.getProperty(LauncherAppPlugin.RESOURCE_ATTEMPTS))
            assertEquals("true", System.getProperty(LauncherAppPlugin.RESOURCE_CLOSED))
            assertEquals("1", System.getProperty(LauncherAppPlugin.DISABLED_COUNT))
            assertTrue(runtime.enabledApplicationPluginIds().isEmpty())
        } finally {
            System.clearProperty(LauncherAppPlugin.FAIL_RESOURCE_CLOSE)
        }
    }

    @Test
    fun `fatal cleanup error stays primary instead of being suppressed`(@TempDir root: Path) {
        clearObservations()
        System.setProperty(LauncherAppPlugin.FATAL_RESOURCE_CLOSE, "true")
        var runtime: WebApplicationRuntime? = null
        try {
            writeEnabledWebConfig(root)
            val pluginsDir = root.resolve("plugins")
            LauncherPluginJars.writeApplicationPlugin(pluginsDir, LauncherAppPlugin.ID, LauncherAppPlugin::class.java)
            val catalog = PluginCatalog.scan(pluginsDir, emptySet())
            // 普通异常在前（监听关闭失败）、JVM 致命错误在后（插件资源）。
            val transport = FakeTransport().apply { closeError = IllegalStateException("监听关闭失败") }
            val created = WebApplicationRuntime(
                WebConfiguration.load(root, emptyMap()), FakeBackend(), pluginsDir, catalog,
                WebTransportFactory { _, _, _, _ -> transport },
            )
            runtime = created
            created.start()

            // 致命错误必须作为主异常继续传播，不能被普通异常的 catch 吞成 suppressed。
            val failure = assertThrows(OutOfMemoryError::class.java) { created.close() }
            assertTrue(failure.message.orEmpty().contains("致命关闭错误"))
            assertTrue(failure.suppressed.any { it is IllegalStateException })
        } finally {
            // 致命路径会立即传播、跳过插件类加载器关闭；清掉故障后重试 close，
            // 让重试真正完成并释放 jar 句柄，TempDir 才能在 Windows 上删除。
            System.clearProperty(LauncherAppPlugin.FATAL_RESOURCE_CLOSE)
            runtime?.close()
        }
    }

    @Test
    fun `deployment shutdown revokes routes then closes the drained application loader`(@TempDir root: Path) {
        verifyDrainingApplicationClose(root, mixedFailure = false)
    }

    @Test
    fun `successful final release preserves first phase listener and plugin resource failures`(@TempDir root: Path) {
        verifyDrainingApplicationClose(root, mixedFailure = true)
    }

    private fun verifyDrainingApplicationClose(root: Path, mixedFailure: Boolean) {
        clearObservations()
        writeEnabledWebConfig(root)
        val directory = root.resolve("plugins")
        val marker = "deployment-close-marker.txt"
        LauncherPluginJars.writeApplicationPlugin(directory, LauncherAppPlugin.ID, LauncherAppPlugin::class.java,
            resources = mapOf(marker to byteArrayOf(1)))
        val catalog = PluginCatalog.scan(directory)
        val native = PluginNativeServices()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var loader: ClassLoader
        lateinit var routes: WebRouteRegistry
        val listenerFailure = IllegalStateException("listener close failed")
        val transport = FakeTransport()
        val web = WebApplicationRuntime(WebConfiguration.load(root, emptyMap()), FakeBackend(), directory, catalog,
            WebTransportFactory { registry, _, _, _ -> routes = registry; transport }, native)
        try {
            System.getProperties()[LauncherAppPlugin.ENABLE_PROBE] = BiConsumer<ApplicationPluginContext, ClassLoader> { context, actualLoader ->
                loader = actualLoader
                val target = (context.io.targets.application() as CallbackTargetResult.Captured).target
                check(context.io.submit(sink = target.sink { }, work = IoWork {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    IoValue.Null
                }) is IoSubmission.Accepted)
            }
            if (mixedFailure) {
                transport.closeError = listenerFailure
                System.setProperty(LauncherAppPlugin.FAIL_RESOURCE_CLOSE, "true")
            }
            native.prepare(catalog)
            web.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val cleanup = DeploymentCleanup()
            cleanup.release { web.beginClose() }
            assertFalse(web.isRunning())
            assertEquals(WebResolution.NotFound, routes.resolve(WebMethod.GET, "/plugins/${LauncherAppPlugin.ID}/api/v1/ping"))
            assertNotNull(loader.getResource(marker))
            if (!mixedFailure) assertThrows(PluginWorkDrainingException::class.java) { web.close() }

            release.countDown()
            cleanup.finishApplicationClose(native, web)
            if (mixedFailure) {
                val thrown = assertThrows(IllegalStateException::class.java) { cleanup.finish() }
                assertTrue(thrown === listenerFailure)
                assertTrue(thrown.suppressed.any { it.message == "测试资源首次关闭失败" })
            } else cleanup.finish()
            assertNull(loader.getResource(marker))
            assertEquals("true", System.getProperty(LauncherAppPlugin.RESOURCE_CLOSED))
            assertEquals("1", System.getProperty(LauncherAppPlugin.DISABLED_COUNT))
        } finally {
            System.getProperties().remove(LauncherAppPlugin.ENABLE_PROBE)
            System.clearProperty(LauncherAppPlugin.FAIL_RESOURCE_CLOSE)
            release.countDown()
            native.finishClose()
            web.close()
        }
    }

    @Test
    fun `application plugin registers routes and assets and is revoked on close`(@TempDir root: Path) {
        clearObservations()
        writeEnabledWebConfig(root)
        val pluginsDir = root.resolve("plugins")
        LauncherPluginJars.writeApplicationPlugin(
            pluginsDir,
            LauncherAppPlugin.ID,
            LauncherAppPlugin::class.java,
            webPath = "short",
            resources = mapOf(
                "panel/index.html" to "<html>ok</html>".toByteArray(),
                "panel/data.bin" to byteArrayOf(1, 2, 3),
            ),
        )
        val catalog = PluginCatalog.scan(pluginsDir, emptySet())
        val backend = FakeBackend()
        val transport = FakeTransport()
        var registry: WebRouteRegistry? = null
        var accessFactory: WebRequestAccessFactory? = null
        var assetResolver: WebAssetResolver? = null
        val runtime = WebApplicationRuntime(
            WebConfiguration.load(root, emptyMap()), backend, pluginsDir, catalog,
            WebTransportFactory { routes, access, assets, _ ->
                registry = routes
                accessFactory = access
                assetResolver = assets
                transport
            },
        )

        val address = runtime.start()
        assertEquals(FakeTransport.PORT, address?.port)
        assertTrue(runtime.enabledApplicationPluginIds().contains(LauncherAppPlugin.ID))
        assertEquals("1", System.getProperty(LauncherAppPlugin.ENABLED_COUNT))

        val routes = requireNotNull(registry)
        val ping = routes.resolve(WebMethod.GET, "/short/api/v1/ping")
        assertTrue(ping is WebResolution.RouteMatch)
        val route = ping as WebResolution.RouteMatch
        assertTrue(route.isActive())
        assertTrue(routes.resolve(
            WebMethod.GET,
            "/plugins/${LauncherAppPlugin.ID}/api/v1/ping",
        ) is WebResolution.RouteMatch)

        // 静态资源只读当前租约的 jar 条目，并按扩展名白名单给出内容类型。
        val page = routes.resolve(WebMethod.GET, "/short/index.html")
        val asset = requireNotNull(assetResolver).read(page as WebResolution.AssetMatch, 4096)
        assertEquals("text/html; charset=utf-8", asset?.contentType)
        assertEquals("<html>ok</html>", String(requireNotNull(asset).bytes, Charsets.UTF_8))
        val binary = routes.resolve(WebMethod.GET, "/plugins/${LauncherAppPlugin.ID}/ui/data.bin")
        assertNull(requireNotNull(assetResolver).read(binary as WebResolution.AssetMatch, 4096))

        // 没有房间也能提交管理操作：宿主授予 + 插件请求的交集才产生 room.manage。
        val request = requireNotNull(accessFactory).create(
            route.lease,
            principal(),
            WebAccess.Permission("room.manage"),
            { true },
        )
        val submission = request.submit("key-1", ServerAction.OpenRoom(runtime.publishedView.snapshot().context))
        assertTrue(submission is OperationSubmission.Accepted)
        assertEquals(1, runtime.drainOperations())
        assertEquals(listOf<ServerAction>(ServerAction.OpenRoom(backend.current.context)), backend.executed)

        runtime.close()
        assertTrue(transport.closed)
        assertNull(runtime.address())
        assertEquals(WebResolution.NotFound,
            routes.resolve(WebMethod.GET, "/short/api/v1/ping"))
        assertEquals(WebResolution.NotFound,
            routes.resolve(WebMethod.GET, "/plugins/${LauncherAppPlugin.ID}/api/v1/ping"))
        assertTrue(runtime.enabledApplicationPluginIds().isEmpty())
        assertEquals("1", System.getProperty(LauncherAppPlugin.DISABLED_COUNT))
    }

    @Test
    fun `application plugin stays enabled when the room closes and reopens`(@TempDir root: Path) {
        clearObservations()
        writeEnabledWebConfig(root)
        val pluginsDir = root.resolve("plugins")
        LauncherPluginJars.writeApplicationPlugin(pluginsDir, LauncherAppPlugin.ID, LauncherAppPlugin::class.java)
        val catalog = PluginCatalog.scan(pluginsDir, emptySet())
        val room = FakeRoom()
        val host = RoomHost<FakeRoom> { room }
        val backend = RoomHostApplicationBackend("app-1", host)
        val transport = FakeTransport()
        var registry: WebRouteRegistry? = null
        val runtime = WebApplicationRuntime(
            WebConfiguration.load(root, emptyMap()), backend, pluginsDir, catalog,
            WebTransportFactory { routes, _, _, _ -> registry = routes; transport },
        )
        runtime.start()
        backend.markReady()

        // 无房间时管理面可用，状态里没有房间。
        runtime.publish()
        assertNull(runtime.publishedView.snapshot().room)

        assertEquals(OperationState.COMPLETED, result(backend.execute(
            ServerAction.OpenRoom(backend.hostContext()))).state)
        runtime.publish()
        assertEquals(RoomState.LOBBY, runtime.publishedView.snapshot().room?.state)

        assertEquals(OperationState.COMPLETED, result(backend.execute(
            ServerAction.CloseRoom(backend.hostContext()))).state)
        runtime.publish()
        assertNull(runtime.publishedView.snapshot().room)
        // 关房不触发应用插件停用，路由仍然命中。
        assertTrue(runtime.enabledApplicationPluginIds().contains(LauncherAppPlugin.ID))
        assertNull(System.getProperty(LauncherAppPlugin.DISABLED_COUNT))
        val ping = requireNotNull(registry).resolve(WebMethod.GET, "/plugins/${LauncherAppPlugin.ID}/api/v1/ping")
        assertTrue(ping is WebResolution.RouteMatch)
        assertTrue((ping as WebResolution.RouteMatch).isActive())

        // 重新开房：同一个应用插件租约继续服务，不重复启用。
        assertEquals(OperationState.COMPLETED, result(backend.execute(
            ServerAction.OpenRoom(backend.hostContext()))).state)
        runtime.publish()
        assertNotNull(runtime.publishedView.snapshot().room)
        assertEquals("1", System.getProperty(LauncherAppPlugin.ENABLED_COUNT))
        runtime.close()
    }

    private fun result(execution: BackendExecution): BackendResult = when (execution) {
        is BackendExecution.Finished -> execution.result
        is BackendExecution.Pending -> error("测试后端不应返回待完成操作")
    }

    private fun principal(): WebPrincipal = object : WebPrincipal {
        override val subject = "admin"
        override val permissions = setOf("server.read", "room.manage")
    }

    private fun clearObservations() {
        System.clearProperty(LauncherAppPlugin.ENABLED_COUNT)
        System.clearProperty(LauncherAppPlugin.DISABLED_COUNT)
        System.clearProperty(LauncherAppPlugin.RESOURCE_ATTEMPTS)
        System.clearProperty(LauncherAppPlugin.RESOURCE_CLOSED)
        System.clearProperty(LauncherAppPlugin.FAIL_RESOURCE_CLOSE)
        System.clearProperty(LauncherAppPlugin.FATAL_RESOURCE_CLOSE)
    }

    private fun writeEnabledWebConfig(root: Path, port: Int = 0) {
        val file = root.resolve("config/web.properties")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            """
            web.enabled=true
            web.bind=127.0.0.1
            web.port=$port
            web.token=0123456789abcdef
            web.plugin_grants.${LauncherAppPlugin.ID}=server.read,room.manage
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
    }

    private class FakeTransport : WebTransport {
        var closed = false
        var closeError: Throwable? = null
        private val bound = InetSocketAddress("127.0.0.1", PORT)

        override fun start(): InetSocketAddress = bound

        override val address: InetSocketAddress? get() = if (closed) null else bound

        override fun close() {
            closed = true
            // 只失败一次：便于验证失败后的重试能真正完成清理。
            val error = closeError
            closeError = null
            if (error != null) throw error
        }

        companion object {
            const val PORT = 45678
        }
    }

    private class FakeBackend : ApplicationBackend {
        var current = ApplicationSnapshot(HostContext("app-1", 0), ApplicationState.READY, null, null)
        val executed = mutableListOf<ServerAction>()

        override fun snapshot(): ApplicationSnapshot = current

        override fun execute(action: ServerAction): BackendExecution {
            executed += action
            return BackendExecution.Finished(BackendResult(OperationState.COMPLETED))
        }
    }

    private class FakeRoom : ApplicationHostedRoom {
        var cached: RoomSnapshot? = RoomSnapshot(
            RoomContext("session-1", 1),
            RoomState.LOBBY,
            emptyList(),
        )

        override fun open(): OperationResult = Accepted

        override fun close(): OperationResult = Accepted

        override fun isCloseConfirmed(): Boolean = true

        override fun roomSnapshot(): RoomSnapshot? = cached

        override fun returnToLobby(delaySeconds: Int): OperationResult = Accepted

        override fun lifecycleOperation(): SessionEndOperation? = null

        override fun pollLifecycle(): SessionEndOperation? = null
    }
}
