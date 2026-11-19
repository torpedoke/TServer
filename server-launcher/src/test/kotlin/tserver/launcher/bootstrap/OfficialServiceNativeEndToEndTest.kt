package tserver.launcher.bootstrap

import example.official.OfficialServiceFixture
import example.official.OfficialServiceFixtureCorePlugin
import example.official.OfficialServiceFixtureRoomPlugin
import example.official.OfficialServiceFixtureWebPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.ServerAction
import tserver.api.application.ServerRequestAccess
import tserver.api.application.ServerView
import tserver.api.application.OperationFailure
import tserver.api.application.OperationId
import tserver.api.application.OperationLookup
import tserver.api.application.OperationSubmission
import tserver.api.web.PluginWeb
import tserver.api.web.WebAccess
import tserver.api.web.WebHandler
import tserver.api.web.WebRoute
import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.GamePorts
import tserver.game.HostLifecycle
import tserver.game.LockstepSubmitter
import tserver.game.MatchGeneration
import tserver.game.MatchObservation
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.game.RoomControl
import tserver.game.SessionId
import tserver.game.SimulationEpoch
import tserver.game.UnitActionSubmission
import tserver.game.UnitCountResult
import tserver.game.UnitGameplay
import tserver.game.UnitGameplayFailure
import tserver.game.UnitQueryResult
import tserver.runtime.GameSession
import tserver.runtime.command.SessionCommands
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.plugin.ApplicationPluginHost
import tserver.runtime.plugin.ApplicationPluginServiceFactory
import tserver.runtime.plugin.ApplicationPluginServices
import tserver.runtime.plugin.PluginAssets
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginDescriptor
import tserver.runtime.plugin.PluginHost
import tserver.storage.jdbc.SqliteStorageBackend
import tserver.web.registry.WebOwnerLease
import tserver.web.registry.WebRouteRegistry
import tserver.web.transport.PluginHttpServer
import tserver.web.transport.WebAsset
import tserver.web.transport.WebAssetResolver
import tserver.web.transport.WebRequestAccessFactory
import tserver.web.transport.WebServerConfig
import java.lang.reflect.Proxy
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class OfficialServiceNativeEndToEndTest {
    @TempDir
    lateinit var root: Path

    @AfterEach
    fun clearProperties() {
        OfficialServiceFixture.clearProperties()
    }

    @Test
    fun `official core provider completes room and real web worker transactions then leases expire`() {
        val plugins = root.resolve("plugins")
        OfficialServiceFixture.writeJars(plugins)
        val catalog = PluginCatalog.scan(plugins, storageImports = OfficialServiceFixture.storageImports())
        assertEquals(setOf(OfficialServiceFixture.CORE, OfficialServiceFixture.ROOM, OfficialServiceFixture.WEB),
            catalog.descriptors.mapTo(linkedSetOf()) { it.id })

        val backend = SqliteStorageBackend(root.resolve("storage")) { committed ->
            if (committed) {
                System.setProperty(OfficialServiceFixture.KEY_DB_COMMIT_THREAD, Thread.currentThread().name)
            }
        }
        val native = PluginNativeServices(backend)
        val registry = WebRouteRegistry()
        val services = RegistryApplicationServices(registry)
        val appHost = ApplicationPluginHost(plugins, catalog, services, native)
        val commands = SessionCommands(GameSession(fakePorts()))
        val roomHost = PluginHost(
            plugins,
            commands,
            catalog = catalog,
            requiredPlugins = setOf(OfficialServiceFixture.ROOM),
            nativeServices = native,
        )
        var server: PluginHttpServer? = null
        var roomClosed = false
        var appClosed = false
        try {
            native.prepare(catalog)
            appHost.start()
            roomHost.start()
            assertEquals(setOf(OfficialServiceFixture.CORE, OfficialServiceFixture.WEB), appHost.enabledPluginIds())
            assertEquals(setOf(OfficialServiceFixture.ROOM), roomHost.enabledPluginIds())

            val http = PluginHttpServer(
                registry,
                RequestAccessFactory,
                EmptyAssets,
                WebServerConfig(
                    bindAddress = "127.0.0.1",
                    port = 0,
                    token = TOKEN,
                    requestTimeout = Duration.ofSeconds(10),
                    workerThreads = 2,
                    queuedRequests = 8,
                    maxConcurrentPerOwner = 2,
                ),
            )
            server = http
            val address = http.start()
            val request = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:${address.port}/plugins/${OfficialServiceFixture.WEB}/api/v1/transact"),
            ).timeout(Duration.ofSeconds(15)).GET().build()
            val response = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build()
                .sendAsync(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))

            drainUntil(native, response)
            val completed = response.get(5, TimeUnit.SECONDS)
            assertEquals(200, completed.statusCode())
            assertEquals("COMMITTED:1", completed.body())

            assertEquals("ACCEPTED", property(OfficialServiceFixture.KEY_ROOM_SUBMISSION))
            assertEquals("COMMITTED:1", property(OfficialServiceFixture.KEY_ROOM_RESULT))
            assertEquals(Thread.currentThread().name, property(OfficialServiceFixture.KEY_PROVIDER_THREAD))
            assertEquals(Thread.currentThread().name, property(OfficialServiceFixture.KEY_PROVIDER_CALLBACK_THREAD))
            assertEquals("ACCEPTED", property(OfficialServiceFixture.KEY_STORAGE_SUBMISSION))
            assertTrue(property(OfficialServiceFixture.KEY_DB_COMMIT_THREAD).startsWith("tserver-db-"))
            assertTrue(property(OfficialServiceFixture.KEY_WEB_REQUEST_THREAD).startsWith("tserver-web-worker-"))
            assertEquals(Thread.currentThread().name, property(OfficialServiceFixture.KEY_WEB_CALLBACK_THREAD))

            roomHost.close()
            roomClosed = true
            assertEquals("OWNER_CLOSED", property(OfficialServiceFixture.KEY_ROOM_DISABLE_SERVICE))
            assertEquals("OWNER_CLOSED", property(OfficialServiceFixture.KEY_ROOM_DISABLE_STORAGE))

            http.close()
            server = null
            appHost.close()
            appClosed = true
            assertEquals("OWNER_CLOSED", property(OfficialServiceFixture.KEY_WEB_DISABLE_SERVICE))
            assertEquals("OWNER_CLOSED", property(OfficialServiceFixture.KEY_WEB_DISABLE_STORAGE))
            assertTrue(registry.activePluginIds().isEmpty())
        } finally {
            server?.close()
            if (!roomClosed) runCatching { roomHost.close() }
            if (!appClosed) runCatching { appHost.close() }
            runCatching { commands.close() }
            assertTrue(native.finishClose(5000))
        }

        DriverManager.getConnection("jdbc:sqlite:${root.resolve("storage/${OfficialServiceFixture.CORE}/plugin.sqlite")}").use { db ->
            db.createStatement().executeQuery("SELECT COUNT(*) FROM fixture_probe").use { rows ->
                assertTrue(rows.next())
                assertEquals(2, rows.getInt(1))
            }
        }
    }

    private fun drainUntil(native: PluginNativeServices, response: CompletableFuture<HttpResponse<String>>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!response.isDone && System.nanoTime() < deadline) {
            native.drain()
            if (!response.isDone) Thread.sleep(1)
        }
        assertTrue(response.isDone, "HTTP request did not complete through broker and storage drains")
    }

    private fun property(name: String): String = requireNotNull(System.getProperty(name)) { "缺少属性 $name" }

    private fun fakePorts(): GamePorts {
        fun <T : Any> fake(type: Class<T>): T {
            val handler = java.lang.reflect.InvocationHandler { _, method, _ ->
                when {
                    method.name == "report" -> EngineReport(
                        EnginePhase.LOBBY,
                        SessionId("fixture-room"),
                        MatchGeneration(1),
                        null,
                        SimulationEpoch(0),
                    )
                    method.name == "snapshot" ->
                        MatchSnapshot(SessionId("fixture-room"), MatchGeneration(1), null, emptyList())
                    method.returnType == OperationResult::class.java -> OperationResult.Accepted
                    method.returnType == UnitQueryResult::class.java ->
                        UnitQueryResult.Rejected(UnitGameplayFailure.UNSUPPORTED)
                    method.returnType == UnitCountResult::class.java ->
                        UnitCountResult.Rejected(UnitGameplayFailure.UNSUPPORTED)
                    method.returnType == UnitActionSubmission::class.java ->
                        UnitActionSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED)
                    method.returnType == Boolean::class.javaPrimitiveType -> false
                    method.returnType == Int::class.javaPrimitiveType -> 0
                    method.returnType == Long::class.javaPrimitiveType -> 0L
                    method.returnType == List::class.java -> emptyList<Any>()
                    else -> null
                }
            }
            return Proxy.newProxyInstance(type.classLoader, arrayOf(type), handler) as T
        }
        return GamePorts(
            fake(HostLifecycle::class.java),
            fake(MatchObservation::class.java),
            fake(LockstepSubmitter::class.java),
            fake(RoomControl::class.java),
            fake(UnitGameplay::class.java),
        )
    }

    private class RegistryApplicationServices(private val registry: WebRouteRegistry) :
        ApplicationPluginServiceFactory {
        override fun create(
            descriptor: PluginDescriptor,
            assets: PluginAssets,
            active: () -> Boolean,
        ): ApplicationPluginServices {
            val lease = registry.owner(descriptor.id)
            return object : ApplicationPluginServices {
                override val web: PluginWeb = lease
                override val server: ServerView = object : ServerView {
                    override fun snapshot(): ApplicationSnapshot =
                        ApplicationSnapshot(HostContext("fixture", 1), ApplicationState.READY, null)
                }

                override fun close() {
                    lease.close()
                }
            }
        }
    }

    private object RequestAccessFactory : WebRequestAccessFactory {
        override fun create(
            owner: WebOwnerLease,
            principal: tserver.api.web.WebPrincipal?,
            access: WebAccess,
            requestActive: () -> Boolean,
        ): ServerRequestAccess = object : ServerRequestAccess {
            override fun snapshot(): ApplicationSnapshot =
                ApplicationSnapshot(HostContext("fixture", 1), ApplicationState.READY, null)

            override fun submit(requestKey: String, action: ServerAction): OperationSubmission =
                OperationSubmission.Rejected(OperationFailure.UNAVAILABLE)

            override fun operation(id: OperationId): OperationLookup = OperationLookup.Missing
        }
    }

    private object EmptyAssets : WebAssetResolver {
        override fun read(match: tserver.web.registry.WebResolution.AssetMatch, maxBytes: Int): WebAsset? = null
    }

    private companion object {
        const val TOKEN = "official-service-e2e-token"
    }
}
