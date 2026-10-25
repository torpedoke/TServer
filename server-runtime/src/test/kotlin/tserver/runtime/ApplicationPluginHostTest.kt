package tserver.runtime

import example.plugin.ApplicationFixturePlugin
import example.plugin.ApplicationConstructorPlugin
import example.plugin.ApplicationDualEntryPlugin
import example.plugin.ApplicationProbePlugin
import example.plugin.ApplicationStaticInitPlugin
import example.plugin.FixturePlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.Registration
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.ServerView
import tserver.api.web.PluginWeb
import tserver.api.web.WebAccess
import tserver.api.web.WebHandler
import tserver.api.web.WebRoute
import tserver.runtime.command.SessionCommands
import tserver.runtime.plugin.ApplicationPluginServiceFactory
import tserver.runtime.plugin.ApplicationPluginHost
import tserver.runtime.plugin.ApplicationPluginServices
import tserver.runtime.plugin.PluginAssets
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginDescriptor
import tserver.runtime.plugin.PluginHost
import tserver.runtime.plugin.PluginLifecycle
import java.nio.file.Files
import java.nio.file.Path

/** 记录清理步骤的全局顺序；插件侧与测试侧共用同一系统属性。 */
private fun recordCleanupStep(step: String) {
    val current = System.getProperty(ApplicationFixturePlugin.CLEANUP_ORDER)
    System.setProperty(
        ApplicationFixturePlugin.CLEANUP_ORDER,
        if (current.isNullOrEmpty()) step else "$current,$step",
    )
}

class ApplicationPluginHostTest {
    @TempDir lateinit var root: Path

    /** 模拟宿主 Web 注册器：租约撤销后拒绝新登记，服务关闭时撤销已有登记。 */
    private class FakeWeb(private val active: () -> Boolean) : PluginWeb {
        val routes = mutableListOf<WebRoute>()
        val assetMounts = mutableListOf<String>()
        val revocations = mutableListOf<String>()

        override fun register(route: WebRoute, handler: WebHandler): Registration {
            check(active()) { "插件租约已撤销" }
            routes += route
            return Registration { revocations += "route ${route.method} ${route.path}" }
        }

        override fun assets(path: String, resourceRoot: String, access: WebAccess): Registration {
            check(active()) { "插件租约已撤销" }
            assetMounts += path
            return Registration { revocations += "assets $path" }
        }

        fun revokeAll() {
            routes.forEach { revocations += "route ${it.method} ${it.path}" }
            assetMounts.forEach { revocations += "assets $it" }
            routes.clear()
            assetMounts.clear()
        }
    }

    private class FakeServer : ServerView {
        override fun snapshot(): ApplicationSnapshot =
            ApplicationSnapshot(HostContext("test-application", 1), ApplicationState.READY, null)
    }

    /** 记录关闭尝试；`failCloses` 让前几次关闭失败，用于验证保留引用后重试。 */
    private class FakeServices(
        private val active: () -> Boolean,
        private val log: MutableList<String>,
    ) : ApplicationPluginServices {
        override val web = FakeWeb(active)
        override val server: ServerView = FakeServer()
        var closeAttempts = 0
        var failCloses = 0
        var closed = false

        override fun close() {
            closeAttempts += 1
            recordCleanupStep("services")
            log += "services:active=${active()}:disabled=${System.getProperty(ApplicationFixturePlugin.DISABLED_COUNT)}"
            web.revokeAll()
            if (closeAttempts <= failCloses) throw IllegalStateException("测试服务关闭失败")
            closed = true
        }
    }

    private class FakeFactory(private val log: MutableList<String> = mutableListOf()) : ApplicationPluginServiceFactory {
        /** 预先让每个新建服务的首次 close 失败，用于验证启用失败回滚也保留引用。 */
        var failFirstClose = false
        /** 只让指定插件的首次 close 失败，用于验证单个租约失败不阻塞其他插件清理。 */
        val failCloseIds = mutableSetOf<String>()
        /** 指定插件的服务工厂直接失败，用于验证启用期工厂异常被隔离。 */
        val failCreateIds = mutableSetOf<String>()
        val created = LinkedHashMap<String, FakeServices>()
        val assets = LinkedHashMap<String, PluginAssets>()

        override fun create(
            descriptor: PluginDescriptor,
            assets: PluginAssets,
            active: () -> Boolean,
        ): ApplicationPluginServices {
            check(descriptor.id !in failCreateIds) { "测试服务工厂失败" }
            this.assets[descriptor.id] = assets
            return FakeServices(active, log).also {
                if (failFirstClose) it.failCloses = 1
                if (descriptor.id in failCloseIds) it.failCloses = 1
                created[descriptor.id] = it
            }
        }
    }

    @AfterEach
    fun clearProperties() {
        listOf(
            ApplicationFixturePlugin.ENABLED,
            ApplicationFixturePlugin.DATA_DIR,
            ApplicationFixturePlugin.SNAPSHOT_STATE,
            ApplicationFixturePlugin.DISABLED_COUNT,
            ApplicationFixturePlugin.RESOURCE_ATTEMPTS,
            ApplicationFixturePlugin.RESOURCE_CLOSED,
            ApplicationFixturePlugin.FAIL,
            ApplicationFixturePlugin.FAIL_RESOURCE,
            ApplicationFixturePlugin.OWN_AFTER_DISABLE,
            ApplicationFixturePlugin.OWN_AFTER_DISABLE_CLOSED,
            ApplicationFixturePlugin.FAIL_RESOURCE_ATTEMPTS,
            ApplicationFixturePlugin.CLEANUP_ORDER,
            ApplicationProbePlugin.API_VISIBLE,
            ApplicationProbePlugin.API_FROM_PARENT,
            ApplicationProbePlugin.WEB_API_VISIBLE,
            ApplicationProbePlugin.RUNTIME_VISIBLE,
            ApplicationProbePlugin.RUNTIME_APPLICATION_VISIBLE,
            ApplicationProbePlugin.GAME_VISIBLE,
            ApplicationStaticInitPlugin.FAIL,
            ApplicationStaticInitPlugin.LOADED,
            ApplicationConstructorPlugin.FATAL,
            ApplicationDualEntryPlugin.ROOM_ENABLED,
            ApplicationDualEntryPlugin.APP_ENABLED,
            ApplicationDualEntryPlugin.DISABLED,
        ).forEach(System::clearProperty)
    }

    private fun retainedLeaseCount(host: ApplicationPluginHost): Int {
        val field = ApplicationPluginHost::class.java.getDeclaredField("leases")
        field.isAccessible = true
        return (field.get(host) as List<*>).size
    }

    @Test
    fun `application host loads only application lifecycle`() {
        PluginTestJars.write(root, "room.jar", id = "room-one", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root, "app.jar", id = "app-one", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val catalog = PluginCatalog.scan(root)
        val factory = FakeFactory()
        val host = ApplicationPluginHost(root, catalog, factory)
        try {
            host.start()
            assertEquals(setOf("app-one"), host.enabledPluginIds())
            assertEquals(setOf("app-one"), factory.created.keys)
            assertEquals("app-one", System.getProperty(ApplicationFixturePlugin.ENABLED))
            assertEquals("app-one", System.getProperty(ApplicationFixturePlugin.DATA_DIR))
            assertEquals("READY", System.getProperty(ApplicationFixturePlugin.SNAPSHOT_STATE))
            assertTrue(Files.isDirectory(root.resolve("app-one")))
            assertEquals(1, factory.created.getValue("app-one").web.routes.size)
        } finally {
            host.close()
        }
        assertTrue(host.enabledPluginIds().isEmpty())
        assertTrue(factory.created.getValue("app-one").closed)
        assertEquals(listOf("route GET /status"), factory.created.getValue("app-one").web.revocations)
        // onDisable 阶段租约已撤销：保留的上下文不能再登记资源，也不能关闭调用方资源。
        assertEquals("rejected", System.getProperty(ApplicationFixturePlugin.OWN_AFTER_DISABLE))
        assertNull(System.getProperty(ApplicationFixturePlugin.OWN_AFTER_DISABLE_CLOSED))
    }

    @Test
    fun `same directory keeps room and application entries in their own hosts`() {
        PluginTestJars.write(root, "room.jar", id = "room-one", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root, "app.jar", id = "app-one", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val catalog = PluginCatalog.scan(root)

        val game = FakeGame()
        SessionCommands(GameSession(game.ports())).use { commands ->
            PluginHost(root, commands, catalog = catalog).use { roomHost ->
                roomHost.start()
                assertEquals(setOf("room-one"), roomHost.enabledPluginIds())
            }
        }
        assertNull(System.getProperty(ApplicationFixturePlugin.ENABLED))

        val factory = FakeFactory()
        ApplicationPluginHost(root, catalog, factory).use { appHost ->
            appHost.start()
            assertEquals(setOf("app-one"), appHost.enabledPluginIds())
            assertTrue("room-one" !in factory.created)
        }
    }

    @Test
    fun `legacy room host without shared catalog ignores application jars`() {
        PluginTestJars.write(root, "room.jar", id = "room-one", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root, "app.jar", id = "app-one", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val game = FakeGame()
        SessionCommands(GameSession(game.ports())).use { commands ->
            PluginHost(root, commands).use { host ->
                host.start()
                assertEquals(setOf("room-one"), host.enabledPluginIds())
            }
        }
        assertNull(System.getProperty(ApplicationFixturePlugin.ENABLED))
    }

    @Test
    fun `duplicate ids across lifecycles leave nothing for either host`() {
        PluginTestJars.write(root, "room.jar", id = "same", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root, "app.jar", id = "same", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val catalog = PluginCatalog.scan(root)
        assertTrue(catalog.descriptors.isEmpty())

        val factory = FakeFactory()
        ApplicationPluginHost(root, catalog, factory).use { host ->
            host.start()
            assertTrue(host.enabledPluginIds().isEmpty())
        }
        assertTrue(factory.created.isEmpty())
    }

    @Test
    fun `entry must implement the lifecycle interface`() {
        PluginTestJars.write(root, id = "wrong-entry", main = FixturePlugin::class.java, lifecycle = "application")
        val factory = FakeFactory()
        ApplicationPluginHost(root, PluginCatalog.scan(root), factory).use { host ->
            host.start()
            assertTrue(host.enabledPluginIds().isEmpty())
        }
        assertTrue(factory.created.isEmpty())
    }

    @Test
    fun `application enable failure rolls back routes and resources`() {
        System.setProperty(ApplicationFixturePlugin.FAIL, "true")
        PluginTestJars.write(
            root, id = "app-fail", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val log = mutableListOf<String>()
        val factory = FakeFactory(log)
        val host = ApplicationPluginHost(root, PluginCatalog.scan(root), factory)
        try {
            host.start()
            assertTrue(host.enabledPluginIds().isEmpty())
            // 启用失败回滚已确认完成：租约不能继续留在宿主列表里持有插件类加载器。
            assertEquals(0, retainedLeaseCount(host))
            val services = factory.created.getValue("app-fail")
            assertEquals(listOf("route GET /status"), services.web.revocations)
            assertTrue(services.closed)
            assertEquals("true", System.getProperty(ApplicationFixturePlugin.RESOURCE_CLOSED))
            assertEquals("1", System.getProperty(ApplicationFixturePlugin.DISABLED_COUNT))
            assertEquals("services:active=false:disabled=1", log.single())
            // 启用失败回滚同样先撤租约：onDisable 内再登记资源被拒绝，调用方资源保持未关闭。
            assertEquals("rejected", System.getProperty(ApplicationFixturePlugin.OWN_AFTER_DISABLE))
            assertNull(System.getProperty(ApplicationFixturePlugin.OWN_AFTER_DISABLE_CLOSED))
            assertEquals(
                "disable,services,resource",
                System.getProperty(ApplicationFixturePlugin.CLEANUP_ORDER),
            )
        } finally {
            host.close()
        }
        // 回滚已经完成的租约不会被再次停用或再次清理。
        assertEquals("1", System.getProperty(ApplicationFixturePlugin.DISABLED_COUNT))
        assertEquals(1, factory.created.getValue("app-fail").closeAttempts)
    }

    @Test
    fun `assets read only exact jar entries within the byte limit`() {
        val content = "hello assets".toByteArray(Charsets.UTF_8)
        PluginTestJars.write(
            root, id = "app-assets", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
            resources = mapOf(
                "panel/index.html" to content,
                "panel/other.txt" to "x".toByteArray(Charsets.UTF_8),
            ),
        )
        val factory = FakeFactory()
        ApplicationPluginHost(root, PluginCatalog.scan(root), factory).use { host ->
            host.start()
            val assets = factory.assets.getValue("app-assets")

            assertArrayEquals(content, assets.read("panel/index.html", 1024))
            assertArrayEquals(content, assets.read("panel/index.html", content.size))
            assertNull(assets.read("panel/index.html", content.size - 1))
            assertNull(assets.read("panel/missing.txt", 1024))
            assertNull(assets.read("../panel/index.html", 1024))
            assertNull(assets.read("/panel/index.html", 1024))
            assertNull(assets.read("panel\\index.html", 1024))
            assertNull(assets.read("panel//index.html", 1024))
            assertNull(assets.read("", 1024))
            // 测试 classpath 上存在该资源，但资产读取只认当前 jar 的精确条目。
            assertNull(assets.read("tserver/runtime/FakeGame.class", 1 shl 20))
        }
    }

    @Test
    fun `application loader exposes api but not runtime or game classes`() {
        PluginTestJars.write(
            root, id = "app-probe", main = ApplicationProbePlugin::class.java, lifecycle = "application",
        )
        ApplicationPluginHost(root, PluginCatalog.scan(root), FakeFactory()).use { host ->
            host.start()
            assertEquals(setOf("app-probe"), host.enabledPluginIds())
        }
        assertEquals("true", System.getProperty(ApplicationProbePlugin.API_VISIBLE))
        // 公共 API 由父加载器提供，插件 jar 不携带宿主类。
        assertEquals("true", System.getProperty(ApplicationProbePlugin.API_FROM_PARENT))
        assertEquals("true", System.getProperty(ApplicationProbePlugin.WEB_API_VISIBLE))
        assertEquals("false", System.getProperty(ApplicationProbePlugin.RUNTIME_VISIBLE))
        assertEquals("false", System.getProperty(ApplicationProbePlugin.RUNTIME_APPLICATION_VISIBLE))
        assertEquals("false", System.getProperty(ApplicationProbePlugin.GAME_VISIBLE))
    }

    @Test
    fun `cleanup failure keeps the lease and can be retried`() {
        System.setProperty(ApplicationFixturePlugin.FAIL_RESOURCE, "true")
        PluginTestJars.write(
            root, id = "app-retry", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val log = mutableListOf<String>()
        val factory = FakeFactory(log)
        val host = ApplicationPluginHost(root, PluginCatalog.scan(root), factory)
        host.start()
        val services = factory.created.getValue("app-retry")
        services.failCloses = 1
        assertEquals(setOf("app-retry"), host.enabledPluginIds())

        assertThrows(IllegalStateException::class.java) { host.close() }
        // 租约已撤销，但仍保留引用供重试。
        assertTrue(host.enabledPluginIds().isEmpty())
        assertEquals(1, services.closeAttempts)
        assertEquals("1", System.getProperty(ApplicationFixturePlugin.RESOURCE_ATTEMPTS))
        assertNull(System.getProperty(ApplicationFixturePlugin.RESOURCE_CLOSED))
        assertEquals("1", System.getProperty(ApplicationFixturePlugin.DISABLED_COUNT))
        // 先撤销租约并 onDisable，再关闭服务。
        assertEquals("services:active=false:disabled=1", log.single())
        assertTrue(
            System.getProperty(ApplicationFixturePlugin.CLEANUP_ORDER).startsWith("disable,services,resource"),
        )

        host.close()
        assertEquals(2, services.closeAttempts)
        assertTrue(services.closed)
        assertEquals("2", System.getProperty(ApplicationFixturePlugin.RESOURCE_ATTEMPTS))
        assertEquals("true", System.getProperty(ApplicationFixturePlugin.RESOURCE_CLOSED))
        assertEquals("1", System.getProperty(ApplicationFixturePlugin.DISABLED_COUNT))
        assertEquals(
            "disable,services,resource,services,resource",
            System.getProperty(ApplicationFixturePlugin.CLEANUP_ORDER),
        )

        // 清理确认后不再重复关闭。
        host.close()
        assertEquals(2, services.closeAttempts)
        assertEquals("2", System.getProperty(ApplicationFixturePlugin.RESOURCE_ATTEMPTS))
    }

    @Test
    fun `enable failure with failed rollback is not reported as enabled and can be retried`() {
        System.setProperty(ApplicationFixturePlugin.FAIL, "true")
        PluginTestJars.write(
            root, id = "app-rollback", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val log = mutableListOf<String>()
        val factory = FakeFactory(log)
        factory.failFirstClose = true
        val host = ApplicationPluginHost(root, PluginCatalog.scan(root), factory)
        host.start()

        // 启用失败且回滚未完成：租约已撤销，但不得出现在启用成功列表中。
        assertTrue(host.enabledPluginIds().isEmpty())
        assertEquals(1, retainedLeaseCount(host))
        val services = factory.created.getValue("app-rollback")
        assertEquals(1, services.closeAttempts)
        assertEquals("1", System.getProperty(ApplicationFixturePlugin.DISABLED_COUNT))
        assertEquals("true", System.getProperty(ApplicationFixturePlugin.RESOURCE_CLOSED))

        // 重试补齐服务与加载器清理；onDisable 不会重复执行。
        host.close()
        assertEquals(2, services.closeAttempts)
        assertTrue(services.closed)
        assertEquals("1", System.getProperty(ApplicationFixturePlugin.DISABLED_COUNT))
        assertTrue(host.enabledPluginIds().isEmpty())
        assertEquals(0, retainedLeaseCount(host))
    }

    @Test
    fun `static init assertion is isolated while constructor fatal error propagates`() {
        System.setProperty(ApplicationStaticInitPlugin.FAIL, "true")
        PluginTestJars.write(
            root.resolve("assertion"), id = "app-assert", main = ApplicationStaticInitPlugin::class.java,
            lifecycle = "application",
        )
        ApplicationPluginHost(root.resolve("assertion"), PluginCatalog.scan(root.resolve("assertion")), FakeFactory())
            .use { host ->
                host.start()
                assertTrue(host.enabledPluginIds().isEmpty())
            }
        assertNull(System.getProperty(ApplicationStaticInitPlugin.LOADED))

        System.setProperty(ApplicationConstructorPlugin.FATAL, "true")
        PluginTestJars.write(
            root.resolve("fatal"), id = "app-fatal", main = ApplicationConstructorPlugin::class.java,
            lifecycle = "application",
        )
        val fatalHost = ApplicationPluginHost(root.resolve("fatal"), PluginCatalog.scan(root.resolve("fatal")), FakeFactory())
        try {
            assertThrows(StackOverflowError::class.java) { fatalHost.start() }
        } finally {
            fatalHost.close()
        }
        // 致命错误透传前必须已关闭类加载器，否则 Windows 上 jar 句柄会阻止删除。
        assertTrue(Files.deleteIfExists(root.resolve("fatal").resolve("plugin.jar")))
    }

    @Test
    fun `cleanup retries repeated service and resource failures in order`() {
        System.setProperty(ApplicationFixturePlugin.FAIL_RESOURCE_ATTEMPTS, "2")
        PluginTestJars.write(
            root, id = "app-repeat", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val log = mutableListOf<String>()
        val factory = FakeFactory(log)
        val host = ApplicationPluginHost(root, PluginCatalog.scan(root), factory)
        host.start()
        val services = factory.created.getValue("app-repeat")
        services.failCloses = 2

        repeat(2) {
            assertThrows(IllegalStateException::class.java) { host.close() }
            assertTrue(host.enabledPluginIds().isEmpty())
        }
        assertEquals(2, services.closeAttempts)
        assertEquals("2", System.getProperty(ApplicationFixturePlugin.RESOURCE_ATTEMPTS))
        assertNull(System.getProperty(ApplicationFixturePlugin.RESOURCE_CLOSED))
        assertEquals("1", System.getProperty(ApplicationFixturePlugin.DISABLED_COUNT))
        // 每次尝试都先撤服务/路由，再回收资源；onDisable 只执行一次。
        assertEquals(
            "disable,services,resource,services,resource",
            System.getProperty(ApplicationFixturePlugin.CLEANUP_ORDER),
        )

        host.close()
        assertEquals(3, services.closeAttempts)
        assertEquals("3", System.getProperty(ApplicationFixturePlugin.RESOURCE_ATTEMPTS))
        assertEquals("true", System.getProperty(ApplicationFixturePlugin.RESOURCE_CLOSED))
        assertEquals("1", System.getProperty(ApplicationFixturePlugin.DISABLED_COUNT))
        assertEquals(
            "disable,services,resource,services,resource,services,resource",
            System.getProperty(ApplicationFixturePlugin.CLEANUP_ORDER),
        )
    }

    @Test
    fun `resource cleanup progresses while service close keeps failing`() {
        PluginTestJars.write(
            root, id = "app-service-stuck", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val factory = FakeFactory()
        val host = ApplicationPluginHost(root, PluginCatalog.scan(root), factory)
        host.start()
        val services = factory.created.getValue("app-service-stuck")
        // 服务持续失败，但资源可以在首轮成功释放；第二次 close 仍要重试服务。
        services.failCloses = Int.MAX_VALUE

        assertThrows(IllegalStateException::class.java) { host.close() }
        assertEquals("true", System.getProperty(ApplicationFixturePlugin.RESOURCE_CLOSED))
        assertEquals(1, services.closeAttempts)

        assertThrows(IllegalStateException::class.java) { host.close() }
        assertEquals(2, services.closeAttempts)
        assertEquals(1, retainedLeaseCount(host))

        services.failCloses = 2
        host.close()
        assertEquals(3, services.closeAttempts)
        assertEquals(0, retainedLeaseCount(host))
    }

    @Test
    fun `one failing lease does not block cleanup of other application plugins`() {
        PluginTestJars.write(
            root, "a.jar", id = "app-a", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        PluginTestJars.write(
            root, "b.jar", id = "app-b", main = ApplicationProbePlugin::class.java, lifecycle = "application",
        )
        val factory = FakeFactory()
        factory.failCloseIds += "app-a"
        val host = ApplicationPluginHost(root, PluginCatalog.scan(root), factory)
        host.start()
        assertEquals(setOf("app-a", "app-b"), host.enabledPluginIds())

        assertThrows(IllegalStateException::class.java) { host.close() }
        // 已撤销的租约不再报告；其余插件照常完成清理。
        assertTrue(host.enabledPluginIds().isEmpty())
        assertTrue(factory.created.getValue("app-b").closed)
        assertFalse(factory.created.getValue("app-a").closed)

        host.close()
        assertTrue(factory.created.getValue("app-a").closed)
    }

    @Test
    fun `service factory failure isolates that plugin`() {
        PluginTestJars.write(
            root, "a.jar", id = "app-factory-fail", main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
        )
        PluginTestJars.write(
            root, "b.jar", id = "app-probe", main = ApplicationProbePlugin::class.java, lifecycle = "application",
        )
        val factory = FakeFactory()
        factory.failCreateIds += "app-factory-fail"
        val host = ApplicationPluginHost(root, PluginCatalog.scan(root), factory)
        try {
            host.start()
            // 工厂失败只影响该插件；其他应用插件照常启用，宿主不抛出。
            assertEquals(setOf("app-probe"), host.enabledPluginIds())
            assertTrue("app-factory-fail" !in factory.created)
            assertNull(System.getProperty(ApplicationFixturePlugin.ENABLED))
        } finally {
            host.close()
        }
    }

    @Test
    fun `shared catalog selects host by lifecycle not by implemented interface`() {
        PluginTestJars.write(
            root.resolve("room"), id = "dual-room", main = ApplicationDualEntryPlugin::class.java,
        )
        PluginTestJars.write(
            root.resolve("app"), id = "dual-app", main = ApplicationDualEntryPlugin::class.java,
            lifecycle = "application",
        )

        SessionCommands(GameSession(FakeGame().ports())).use { commands ->
            PluginHost(root.resolve("room"), commands).use { host ->
                host.start()
                assertEquals(setOf("dual-room"), host.enabledPluginIds())
            }
        }
        assertEquals("true", System.getProperty(ApplicationDualEntryPlugin.ROOM_ENABLED))
        assertNull(System.getProperty(ApplicationDualEntryPlugin.APP_ENABLED))

        System.clearProperty(ApplicationDualEntryPlugin.ROOM_ENABLED)
        System.clearProperty(ApplicationDualEntryPlugin.APP_ENABLED)

        val factory = FakeFactory()
        ApplicationPluginHost(root.resolve("app"), PluginCatalog.scan(root.resolve("app")), factory).use { host ->
            host.start()
            assertEquals(setOf("dual-app"), host.enabledPluginIds())
        }
        assertEquals("true", System.getProperty(ApplicationDualEntryPlugin.APP_ENABLED))
        assertNull(System.getProperty(ApplicationDualEntryPlugin.ROOM_ENABLED))
    }

    @Test
    fun `disabled ids filter both lifecycles in a shared catalog`() {
        PluginTestJars.write(root, "room.jar", id = "room-one", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root, "app.jar", id = "app-one", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val catalog = PluginCatalog.scan(root, disabled = setOf("room-one", "app-one"))

        SessionCommands(GameSession(FakeGame().ports())).use { commands ->
            PluginHost(root, commands, catalog = catalog).use { host ->
                host.start()
                assertTrue(host.enabledPluginIds().isEmpty())
            }
        }
        val factory = FakeFactory()
        ApplicationPluginHost(root, catalog, factory).use { host ->
            host.start()
            assertTrue(host.enabledPluginIds().isEmpty())
        }
        assertTrue(factory.created.isEmpty())
    }

    @Test
    fun `room host applies its own disabled set to a shared catalog`() {
        PluginTestJars.write(root, "room.jar", id = "room-one", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root, "app.jar", id = "app-one", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val catalog = PluginCatalog.scan(root)

        SessionCommands(GameSession(FakeGame().ports())).use { commands ->
            PluginHost(root, commands, disabled = setOf("room-one"), catalog = catalog).use { host ->
                host.start()
                assertTrue(host.enabledPluginIds().isEmpty())
            }
        }
        // 共享目录本身没有被修改，应用宿主仍能加载自己的插件。
        val factory = FakeFactory()
        ApplicationPluginHost(root, catalog, factory).use { host ->
            host.start()
            assertEquals(setOf("app-one"), host.enabledPluginIds())
        }
    }

    @Test
    fun `catalog views stay separated by lifecycle`() {
        PluginTestJars.write(root, "room.jar", id = "room-one", main = FixturePlugin::class.java)
        PluginTestJars.write(
            root, "app.jar", id = "app-one", main = ApplicationFixturePlugin::class.java, lifecycle = "application",
        )
        val catalog = PluginCatalog.scan(root)
        assertEquals(listOf("app-one"), catalog.forLifecycle(PluginLifecycle.APPLICATION).map { it.id })
        assertEquals(listOf("room-one"), catalog.forLifecycle(PluginLifecycle.ROOM).map { it.id })
    }
}
