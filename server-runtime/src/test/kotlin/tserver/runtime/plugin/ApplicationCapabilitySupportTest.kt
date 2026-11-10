package tserver.runtime.plugin

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.HostCapability
import tserver.api.PluginApiLevel
import tserver.api.Registration
import tserver.api.UnsupportedCapabilityException
import tserver.api.application.*
import tserver.api.io.*
import tserver.api.schedule.PluginScheduler
import tserver.api.schedule.ScheduleFailure
import tserver.api.schedule.ScheduleSubmission
import tserver.api.service.*
import tserver.api.storage.*
import tserver.api.web.*
import tserver.runtime.application.ApplicationBackend
import tserver.runtime.application.ApplicationOperationOwner
import tserver.runtime.application.ApplicationOperations
import tserver.runtime.application.BackendExecution
import tserver.runtime.io.PluginIoRuntime
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.storage.StorageBackend
import tserver.runtime.storage.StorageDatabase
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.function.Consumer
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider

/** Real catalog/private JAR loaders; the fixture compiles against the public SDK only. */
class ApplicationCapabilitySupportTest {
    @TempDir lateinit var root: Path
    private val prefixes = mutableSetOf<String>()
    private val fixtureClasses: Path by lazy { compileFixture() }

    private enum class NativeMode { NONE, NO_BACKEND, BACKEND_ONLY, STORAGE }

    private val baseCapabilities = setOf(HostCapability.APPLICATION_CONTEXT, HostCapability.RESOURCES)
    private val nativeCapabilities = setOf(
        HostCapability.IO, HostCapability.STORAGE, HostCapability.SCHEDULER, HostCapability.SERVICES, HostCapability.TASKS,
    )
    private val allApplicationCapabilities = baseCapabilities + nativeCapabilities +
        setOf(HostCapability.WEB, HostCapability.SERVER)

    @Test
    fun `application task instances execute through the native service boundary`() {
        val jar = fixture(root, required = setOf(HostCapability.TASKS))
        val catalog = catalog(root)
        var now = 0L
        val native = PluginNativeServices(runtime = PluginIoRuntime(nanoTime = { now }))
        val host = ApplicationPluginHost(root, catalog, ProbeFactory(), native)
        try {
            native.prepare(catalog); host.start()
            val context = context(jar)
            val target = (context.io.targets.application() as CallbackTargetResult.Captured).target
            context.tasks.register(tserver.api.task.TaskDefinitions.awaitSignal("wait", "done"))
            val ref = (context.tasks.start("root", target, tserver.api.task.TaskSpec("wait")) as tserver.api.task.TaskStart.Accepted).task
            now += 100_000_000L; native.drain()
            val snapshot = (context.tasks.snapshot(ref) as tserver.api.task.TaskLookup.Found).snapshot
            context.tasks.signal(snapshot.address, "done", IoValue.Text("saved"))
            now += 100_000_000L; native.drain()
            assertEquals(IoValue.Text("saved"), (context.tasks.snapshot(ref) as tserver.api.task.TaskLookup.Found).snapshot.result?.value)
            host.close()
            assertEquals(tserver.api.task.TaskLookup.Rejected(tserver.api.task.TaskFailure.OWNER_CLOSED), context.tasks.snapshot(ref))
        } finally { host.close(); assertTrue(native.finishClose(2000)) }
    }

    @Test
    fun `all capabilities follow actual injection during onEnable and after close`()  {
        for (mode in NativeMode.entries) for (web in listOf(false, true)) for (server in listOf(false, true)) {
            val expected = buildSet {
                addAll(baseCapabilities)
                if (web) add(HostCapability.WEB)
                if (server) add(HostCapability.SERVER)
                if (mode != NativeMode.NONE) addAll(nativeCapabilities - HostCapability.STORAGE)
                if (mode == NativeMode.STORAGE) add(HostCapability.STORAGE)
            }
            val directory = root.resolve("$mode-$web-$server")
            // The same truth table must also satisfy descriptor preflight, not just runtime probes.
            val jar = fixture(directory, required = expected, namespace = mode == NativeMode.STORAGE)
            val catalog = catalog(directory)
            val backend = if (mode in setOf(NativeMode.BACKEND_ONLY, NativeMode.STORAGE)) ProbeStorageBackend() else null
            val native = if (mode == NativeMode.NONE) null else PluginNativeServices(backend)
            val factory = ProbeFactory(web, server)
            val host = ApplicationPluginHost(directory, catalog, factory, native)
            try {
                native?.prepare(catalog)
                setting(jar, "enableHook", Consumer<ApplicationPluginContext> { context ->
                    assertTrue(host.enabledPluginIds().isEmpty(), "onEnable is active but has not succeeded yet")
                    assertMatrix(context, expected)
                    assertSame(factory.created.getValue("probe").webAdapter, context.web)
                    assertSame(factory.created.getValue("probe").serverAdapter, context.server)
                })
                host.start()
                assertEquals(setOf("probe"), host.enabledPluginIds(), "$mode/$web/$server")
                val context = context(jar)
                repeat(3) { assertMatrix(context, expected) }
                assertEquals(expected.mapTo(linkedSetOf()) { it.id }, value(jar, "enableCapabilities"))
                assertSame(value(jar, "storage"), context.storage, "Storage binding must not be recreated by a getter")
                assertEquals(HostCapability.IO in expected, context.io !== PluginIo.Unsupported)
                assertEquals(HostCapability.STORAGE in expected, context.storage !== PluginStorage.Unsupported)
                assertEquals(HostCapability.SCHEDULER in expected, context.scheduler !== PluginScheduler.Unsupported)
                assertEquals(HostCapability.TASKS in expected, context.tasks !== tserver.api.task.PluginTasks.Unsupported)
                assertEquals(HostCapability.SERVICES in expected, context.services !== PluginServiceRegistry.Unsupported)
                val services = factory.created.getValue("probe")
                assertEquals(1, services.webReads)
                assertEquals(1, services.serverReads)
                assertEquals(0, services.registrations)
                assertEquals(0, services.snapshots, "supports(SERVER) must not request a snapshot")
                assertEquals(0, backend?.dataCalls ?: 0)
                if (backend != null) assertEquals(if (mode == NativeMode.STORAGE) 1 else 0, backend.prepareCount)
                host.close()
                assertMatrix(context, emptySet())
                assertEquals(emptySet<String>(), value(jar, "disableCapabilities"))
                assertEquals(emptySet<String>(), value(jar, "cleanupCapabilities"))
                assertEquals(true, value(jar, "ownRejected"))
                assertNull(value(jar, "rejectedResourceClosed"))
                assertEquals(true, value(jar, "resourceClosed"))
                assertEquals(listOf(false), services.activeAtClose)
                assertEquals(0, retainedLeaseCount(host))
                assertEquals(0, native?.runtime?.stats()?.owners ?: 0)
                assertTrue(Files.deleteIfExists(jar), "Closed loader must release its JAR")
            } finally {
                host.close()
                if (native != null) assertTrue(native.finishClose(2000))
            }
        }
    }

    @Test
    fun `missing injected capabilities reject before initialization and clean assembled services`() {
        for (capability in allApplicationCapabilities - baseCapabilities) {
            val directory = root.resolve(capability.name)
            val jar = fixture(directory, required = setOf(capability))
            setting(jar, "failInitialization", "true")
            val catalog = catalog(directory)
            // A native runtime without a database is not STORAGE support.
            val native = if (capability == HostCapability.STORAGE) PluginNativeServices() else null
            val factory = ProbeFactory(webAvailable = capability != HostCapability.WEB,
                serverAvailable = capability != HostCapability.SERVER)
            val host = ApplicationPluginHost(directory, catalog, factory, native)
            try {
                native?.prepare(catalog)
                host.start()
                assertTrue(host.enabledPluginIds().isEmpty(), capability.id)
                assertNoPluginCode(jar)
                val diagnostic = catalog.diagnostics.snapshot().single()
                assertEquals(PluginState.FAILED, diagnostic.state)
                assertEquals("CAPABILITY_MISSING", diagnostic.code)
                assertTrue(diagnostic.detail.contains(capability.id))
                val services = factory.created.getValue("probe")
                assertTrue(services.closed)
                assertEquals(listOf(false), services.activeAtClose)
                assertEquals(0, native?.runtime?.stats()?.owners ?: 0)
                assertEquals(0, retainedLeaseCount(host))
                assertTrue(Files.deleteIfExists(jar))
            } finally {
                host.close()
                if (native != null) assertTrue(native.finishClose(2000))
            }
        }
    }

    @Test
    fun `mandatory rejection retains failed cleanup for retry without calling plugin code`() {
        val jar = fixture(root, required = setOf(HostCapability.WEB))
        val catalog = catalog(root)
        val factory = ProbeFactory(webAvailable = false).apply { failCloses = 1 }
        val native = PluginNativeServices()
        val host = ApplicationPluginHost(root, catalog, factory, native)
        try {
            native.prepare(catalog)
            host.start()
            assertNoPluginCode(jar)
            assertTrue(host.enabledPluginIds().isEmpty())
            assertEquals("CAPABILITY_MISSING", catalog.diagnostics.snapshot().single().code)
            assertEquals(1, retainedLeaseCount(host))
            val services = factory.created.getValue("probe")
            assertEquals(listOf(false), services.activeAtClose)
            host.close()
            assertEquals(2, services.closeAttempts)
            assertTrue(services.closed)
            assertEquals(0, retainedLeaseCount(host))
            assertEquals("CAPABILITY_MISSING", catalog.diagnostics.snapshot().single().code)
            assertTrue(Files.deleteIfExists(jar))
        } finally { host.close(); assertTrue(native.finishClose(2000)) }
    }

    @Test
    fun `native owner and runtime revocation remove dependent capabilities while application lease stays active`() {
        for (wholeRuntime in listOf(false, true)) {
            val directory = root.resolve("revoke-$wholeRuntime")
            val jar = fixture(directory, namespace = true, required = allApplicationCapabilities)
            val catalog = catalog(directory)
            val backend = ProbeStorageBackend()
            val native = PluginNativeServices(backend)
            val factory = ProbeFactory()
            val host = ApplicationPluginHost(directory, catalog, factory, native)
            try {
                native.prepare(catalog)
                host.start()
                val context = context(jar)
                val storage = context.storage
                val target = (context.io.targets.application() as CallbackTargetResult.Captured).target
                var providerCalls = 0
                context.services.publish(PluginServiceId("probe.echo", 1)) { _, _ -> providerCalls++ }
                repeat(3) { assertMatrix(context, allApplicationCapabilities) }
                assertEquals(0, providerCalls)
                if (wholeRuntime) native.close() else (context.io as PluginIoRuntime.Owner).close()
                assertTrue(factory.created.getValue("probe").active(), "Outer lease has not closed")
                assertEquals(setOf("probe"), host.enabledPluginIds())
                assertMatrix(context, allApplicationCapabilities - nativeCapabilities)
                assertSame(storage, context.storage)
                assertEquals(CallbackTargetResult.Rejected(CallbackTargetFailure.OWNER_CLOSED), context.io.targets.application())
                assertEquals(ScheduleSubmission.Rejected(ScheduleFailure.OWNER_CLOSED), context.scheduler.after(target, 0) { })
                assertEquals(IoSubmission.Rejected(IoFailure.OWNER_CLOSED),
                    storage.read(QuerySpec("SELECT 1"), target.sink { }))
                assertNull(context.services.find(PluginServiceId("probe.echo", 1)))
                assertEquals(0, providerCalls)
                assertEquals(0, backend.dataCalls)
            } finally { host.close(); assertTrue(native.finishClose(2000)) }
        }
    }

    @Test
    fun `native revoked during assembly fails actual mandatory check before plugin initialization`() {
        val ownerJar = fixture(root, id = "storage-owner", namespace = true)
        val importerJar = fixture(root, id = "probe", storageImport = "storage-owner", required = nativeCapabilities)
        val catalog = catalog(root, mapOf("probe" to StorageImportGrant("storage-owner", PluginLifecycle.APPLICATION)))
        val native = PluginNativeServices(ProbeStorageBackend())
        val owner = catalog.descriptors.single { it.id == "storage-owner" }
        val factory = ProbeFactory().apply {
            onCreate = { descriptor, active ->
                if (descriptor.id == "probe") {
                    // storage() has already registered the importing IO lease; closing its owner revokes it.
                    native.beginClose(owner)
                    assertTrue(active())
                }
            }
        }
        val host = ApplicationPluginHost(root, catalog, factory, native)
        try {
            native.prepare(catalog)
            host.start()
            assertEquals(setOf("storage-owner"), host.enabledPluginIds())
            assertNoPluginCode(importerJar)
            assertEquals(true, value(ownerJar, "enabled"))
            val diagnostic = catalog.diagnostics.snapshot().single { it.id == "probe" }
            assertEquals("CAPABILITY_MISSING", diagnostic.code)
            nativeCapabilities.forEach { assertTrue(diagnostic.detail.contains(it.id)) }
            assertTrue(factory.created.getValue("probe").closed)
            assertEquals(1, retainedLeaseCount(host), "Only the enabled owner may remain")
            assertTrue(Files.deleteIfExists(importerJar))
        } finally { host.close(); assertTrue(native.finishClose(2000)) }
    }

    @Test
    fun `enable failure and close failure revoke probes before disable and resource retry`() {
        for (failEnable in listOf(false, true)) {
            val directory = root.resolve("rollback-$failEnable")
            val jar = fixture(directory, namespace = true, required = allApplicationCapabilities)
            setting(jar, "failEnable", failEnable.toString())
            setting(jar, "failResource", "true")
            val catalog = catalog(directory)
            val native = PluginNativeServices(ProbeStorageBackend())
            val factory = ProbeFactory().apply { failCloses = 1 }
            val host = ApplicationPluginHost(directory, catalog, factory, native)
            try {
                native.prepare(catalog)
                host.start()
                val context = context(jar)
                if (!failEnable) {
                    assertMatrix(context, allApplicationCapabilities)
                    assertThrows(IllegalStateException::class.java) { host.close() }
                }
                assertTrue(host.enabledPluginIds().isEmpty())
                assertEquals(1, retainedLeaseCount(host))
                assertMatrix(context, emptySet())
                assertEquals(emptySet<String>(), value(jar, "disableCapabilities"))
                assertEquals(emptySet<String>(), value(jar, "cleanupCapabilities"))
                assertEquals(1, value(jar, "disabled"))
                assertEquals(1, value(jar, "resourceAttempts"))
                assertEquals(true, value(jar, "ownRejected"))
                assertNull(value(jar, "rejectedResourceClosed"))
                var callerResourceClosed = false
                assertThrows(IllegalStateException::class.java) {
                    context.resources.own(AutoCloseable { callerResourceClosed = true })
                }
                assertFalse(callerResourceClosed)
                host.close()
                assertMatrix(context, emptySet())
                assertEquals(0, retainedLeaseCount(host))
                assertEquals(1, value(jar, "disabled"))
                assertEquals(2, value(jar, "resourceAttempts"))
                assertEquals(true, value(jar, "resourceClosed"))
                assertEquals(listOf(false, false), factory.created.getValue("probe").activeAtClose)
                assertTrue(Files.deleteIfExists(jar))
            } finally { host.close(); assertTrue(native.finishClose(2000)) }
        }
    }

    @Test
    fun `constructor and partial adapter failures clean services and native owner without disable`() {
        for (failure in listOf("failConstructor", "fatalConstructor", "failInitialization", "failServerGetter")) {
            val directory = root.resolve(failure)
            val jar = fixture(directory, namespace = true, required = allApplicationCapabilities)
            setting(jar, failure, "true")
            val catalog = catalog(directory)
            val backend = ProbeStorageBackend()
            val native = PluginNativeServices(backend)
            val factory = ProbeFactory().apply { failServerGetter = failure == "failServerGetter" }
            val host = ApplicationPluginHost(directory, catalog, factory, native)
            try {
                native.prepare(catalog)
                if (failure == "fatalConstructor") assertThrows(StackOverflowError::class.java) { host.start() }
                else host.start()
                assertTrue(host.enabledPluginIds().isEmpty())
                assertNull(value(jar, "disabled"))
                assertNull(value(jar, "enabled"))
                if (failure == "failServerGetter") assertNoPluginCode(jar)
                else assertEquals(true, value(jar, "initialized"))
                assertTrue(factory.created.getValue("probe").closed)
                assertEquals(listOf(false), factory.created.getValue("probe").activeAtClose)
                assertEquals(0, backend.dataCalls)
                assertEquals(0, native.runtime.stats().owners, "Partial assembly/constructor failure must release its IO owner")
                assertEquals(0, retainedLeaseCount(host))
                assertTrue(Files.deleteIfExists(jar))
            } finally { host.close(); assertTrue(native.finishClose(2000)) }
        }
    }

    @Test
    fun `server support does not imply readiness read authorization or room management`() {
        for (readGranted in listOf(false, true)) {
            val directory = root.resolve("read-$readGranted")
            val jar = fixture(directory, required = setOf(HostCapability.SERVER))
            var samples = 0
            var executions = 0
            val snapshot = ApplicationSnapshot(HostContext("starting", 1), ApplicationState.STARTING, null)
            val operations = ApplicationOperations(object : ApplicationBackend {
                override fun snapshot(): ApplicationSnapshot { samples++; return snapshot }
                override fun execute(action: ServerAction): BackendExecution {
                    executions++
                    error("Capability probing must not execute engine work")
                }
            })
            lateinit var owner: ApplicationOperationOwner
            val factory = ApplicationPluginServiceFactory { descriptor, _, active ->
                owner = operations.owner(descriptor.id, if (readGranted) setOf("server.read") else emptySet(), active)
                object : ApplicationPluginServices {
                    override val web = PluginWeb.Unsupported
                    override val server = owner.server
                    override fun close() = owner.close()
                }
            }
            val host = ApplicationPluginHost(directory, catalog(directory), factory)
            try {
                host.start()
                val context = context(jar)
                assertMatrix(context, baseCapabilities + HostCapability.SERVER)
                assertEquals(1, samples, "Only ApplicationOperations construction may sample")
                if (readGranted) assertEquals(snapshot, context.server.snapshot())
                else assertThrows(ServerAccessDeniedException::class.java) { context.server.snapshot() }
                assertFalse(context.server is ServerRequestAccess)
                val principal = object : WebPrincipal {
                    override val subject = "operator"
                    override val permissions = setOf("server.read", "room.manage")
                }
                val request = owner.request(principal, WebAccess.Permission("room.manage"), { true })
                assertEquals(OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
                    request.submit("no-management-grant", ServerAction.OpenRoom(snapshot.context)))
                assertEquals(0, executions)
                assertEquals(1, samples)
            } finally { host.close(); operations.close() }
        }
    }

    @Test
    fun `SDK default context and service registry remain unsupported`() {
        val context = object : ApplicationPluginContext {
            override val pluginId = "default"
            override val dataDirectory = root
            override val logger = Logger.getLogger("application-capability-default")
        }
        assertMatrix(context, emptySet())
        assertSame(PluginIo.Unsupported, context.io)
        assertSame(PluginStorage.Unsupported, context.storage)
        assertSame(PluginScheduler.Unsupported, context.scheduler)
        assertSame(PluginServiceRegistry.Unsupported, context.services)
        assertSame(PluginWeb.Unsupported, context.web)
        assertSame(ServerView.Unsupported, context.server)
        assertSame(PluginResources.Unsupported, context.resources)
        assertNull(context.services.find(PluginServiceId("probe.missing", 1)))
        val error = assertThrows(UnsupportedCapabilityException::class.java) {
            context.services.publish(PluginServiceId("probe.echo", 1)) { _, _ -> }
        }
        assertEquals(HostCapability.SERVICES, error.capability)
        assertEquals(HostCapability.SERVICES.id, error.capabilityId)
    }

    @Test
    fun `factory reentrant close drains assembly and owns the returned service for cleanup retry`() {
        for (hasNative in listOf(false, true)) for (requiresWeb in listOf(false, true)) for (failFirstClose in listOf(false, true)) {
            val directory = root.resolve("factory-close-$hasNative-$requiresWeb-$failFirstClose")
            val jar = fixture(directory, required = if (requiresWeb) setOf(HostCapability.WEB) else emptySet())
            val laterJar = fixture(directory, id = "z-later")
            val catalog = catalog(directory)
            val native = if (hasNative) PluginNativeServices() else null
            val factory = ProbeFactory().apply { failCloses = if (failFirstClose) 1 else 0 }
            val host = ApplicationPluginHost(directory, catalog, factory, native)
            var callbackCompleted = false
            factory.onCreate = { descriptor, active ->
                assertEquals("probe", descriptor.id)
                val created = factory.created.getValue(descriptor.id)
                repeat(2) {
                    assertThrows(IllegalStateException::class.java) { host.close() }
                    assertFalse(active(), "Nested close must revoke the lease immediately")
                    assertEquals(1, retainedLeaseCount(host), "Factory has not returned: the lease must stay reachable")
                    assertFalse(retainedLeaseFullyClosed(host), "In-flight assembly cannot finalize its loader")
                    assertEquals(PluginState.DRAINING, catalog.diagnostics.snapshot().single { it.id == "probe" }.state)
                    assertEquals(0, created.closeAttempts, "Unreturned services still belong to the factory")
                    assertNoPluginCode(jar)
                }
                callbackCompleted = true // The factory will return normally after observing the close signal.
            }
            try {
                native?.prepare(catalog)
                host.start()
                assertTrue(callbackCompleted, "The reentrant close assertions must have completed inside create")
                assertTrue(host.enabledPluginIds().isEmpty())
                assertEquals(setOf("probe"), factory.created.keys, "Shutdown must not continue enabling later descriptors")
                assertNoPluginCode(jar)
                assertNoPluginCode(laterJar)
                val services = factory.created.getValue("probe")
                assertEquals(0, services.webReads, "Revoked factory result must not be probed or attached for use")
                assertEquals(0, services.serverReads)
                assertEquals(1, services.closeAttempts, "A normally returned object must enter host-owned rollback")
                assertEquals(listOf(false), services.activeAtClose)
                assertEquals(!failFirstClose, services.closed)
                assertEquals(if (failFirstClose) 1 else 0, retainedLeaseCount(host))
                if (failFirstClose) assertFalse(retainedLeaseFullyClosed(host))
                assertEquals(0, native?.runtime?.stats()?.owners ?: 0)
                host.close()
                assertTrue(services.closed)
                assertEquals(if (failFirstClose) 2 else 1, services.closeAttempts)
                assertEquals(0, retainedLeaseCount(host))
                assertNoPluginCode(jar)
                host.close()
                assertEquals(if (failFirstClose) 2 else 1, services.closeAttempts, "Completed cleanup is idempotent")
                assertTrue(Files.deleteIfExists(jar))
            } finally {
                host.close()
                if (native != null) assertTrue(native.finishClose(2000))
            }
        }
    }

    @Test
    fun `adapter getter reentrant close waits for return and never enters the next getter or plugin`() {
        for (getter in listOf("web", "server")) for (failFirstClose in listOf(false, true)) {
            val directory = root.resolve("getter-close-$getter-$failFirstClose")
            val jar = fixture(directory, required = setOf(HostCapability.WEB, HostCapability.SERVER))
            val catalog = catalog(directory)
            val native = PluginNativeServices()
            val factory = ProbeFactory().apply { failCloses = if (failFirstClose) 1 else 0 }
            val host = ApplicationPluginHost(directory, catalog, factory, native)
            var callbackCompleted = false
            factory.onCreate = { descriptor, active ->
                val created = factory.created.getValue(descriptor.id)
                val closeInGetter: () -> Unit = {
                    assertTrue(active())
                    assertThrows(IllegalStateException::class.java) { host.close() }
                    assertFalse(active())
                    assertEquals(1, retainedLeaseCount(host))
                    assertFalse(retainedLeaseFullyClosed(host))
                    assertEquals(PluginState.DRAINING, catalog.diagnostics.snapshot().single().state)
                    assertEquals(0, created.closeAttempts, "Do not close an adapter while its getter is executing")
                    assertNoPluginCode(jar)
                    callbackCompleted = true
                }
                if (getter == "web") created.onWebRead = closeInGetter else created.onServerRead = closeInGetter
            }
            try {
                native.prepare(catalog)
                host.start()
                assertTrue(callbackCompleted)
                assertTrue(host.enabledPluginIds().isEmpty())
                assertNoPluginCode(jar)
                val services = factory.created.getValue("probe")
                assertEquals(1, services.webReads)
                assertEquals(if (getter == "web") 0 else 1, services.serverReads)
                assertEquals(1, services.closeAttempts)
                assertEquals(!failFirstClose, services.closed)
                assertEquals(listOf(false), services.activeAtClose)
                assertEquals(if (failFirstClose) 1 else 0, retainedLeaseCount(host))
                assertEquals(0, native.runtime.stats().owners)
                host.close()
                assertTrue(services.closed)
                assertEquals(if (failFirstClose) 2 else 1, services.closeAttempts)
                assertEquals(0, retainedLeaseCount(host))
                assertNoPluginCode(jar)
                assertTrue(Files.deleteIfExists(jar))
            } finally { host.close(); assertTrue(native.finishClose(2000)) }
        }
    }

    @AfterEach
    fun forgetFixtureReferences() {
        val properties = System.getProperties()
        synchronized(properties) {
            properties.keys.filterIsInstance<String>()
                .filter { key -> prefixes.any { key.startsWith(it) } }.forEach { properties.remove(it) }
        }
    }

    private fun prefix(jar: Path): String = jar.toUri().toURL().toExternalForm() + ".capability."
    private fun value(jar: Path, name: String): Any? = System.getProperties()[prefix(jar) + name]
    private fun setting(jar: Path, name: String, value: Any) {
        System.getProperties()[prefix(jar) + name] = value
    }
    private fun context(jar: Path): ApplicationPluginContext =
        requireNotNull(value(jar, "context") as? ApplicationPluginContext) { "onEnable did not publish a context: $jar" }

    private fun assertMatrix(context: ApplicationPluginContext, expected: Set<HostCapability>) {
        HostCapability.entries.forEach { capability ->
            assertEquals(capability in expected, context.supports(capability), capability.id)
        }
    }

    private fun assertNoPluginCode(jar: Path) {
        listOf("initialized", "constructed", "enabled", "disabled", "context").forEach {
            assertNull(value(jar, it), "Unexpected plugin execution: $it")
        }
    }

    private fun retainedLeaseCount(host: ApplicationPluginHost): Int {
        val field = ApplicationPluginHost::class.java.getDeclaredField("leases").apply { isAccessible = true }
        return (field.get(host) as List<*>).size
    }

    private fun retainedLeaseFullyClosed(host: ApplicationPluginHost): Boolean {
        val leases = ApplicationPluginHost::class.java.getDeclaredField("leases").apply { isAccessible = true }
        val lease = requireNotNull((leases.get(host) as List<*>).single())
        val closed = lease.javaClass.getDeclaredField("fullyClosed").apply { isAccessible = true }
        return closed.getBoolean(lease)
    }

    private fun catalog(directory: Path, imports: Map<String, StorageImportGrant> = emptyMap()): PluginCatalog =
        PluginCatalog.scan(directory, storageImports = imports).also {
            assertTrue(it.descriptors.isNotEmpty(), it.diagnostics.snapshot().toString())
            assertTrue(it.diagnostics.snapshot().all { health -> health.state == PluginState.DISCOVERED })
        }

    private fun fixture(
        directory: Path,
        required: Set<HostCapability> = emptySet(),
        namespace: Boolean = false,
        id: String = "probe",
        storageImport: String? = null,
    ): Path {
        Files.createDirectories(directory)
        val target = directory.resolve("$id.jar")
        prefixes += prefix(target)
        JarOutputStream(Files.newOutputStream(target)).use { jar ->
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            val descriptor = buildString {
                append("id=$id\nname=Application capability probe\nversion=1\nauthor=Tests\n")
                append("api-version=").append(PluginApiLevel.CURRENT).append('\n')
                append("main=independent.ApplicationCapabilityProbe\nlifecycle=application\n")
                if (required.isNotEmpty()) append("host-capabilities.required=")
                    .append(required.joinToString(",") { it.id }).append('\n')
                if (namespace) append("storage.namespace=$id\nstorage.migrations=migrations.properties\n")
                if (storageImport != null) append("storage.import=$storageImport\n")
            }
            jar.write(descriptor.toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            Files.walk(fixtureClasses).use { paths ->
                paths.filter { Files.isRegularFile(it) }.forEach { file ->
                    jar.putNextEntry(JarEntry(fixtureClasses.relativize(file).toString().replace(File.separatorChar, '/')))
                    Files.copy(file, jar)
                    jar.closeEntry()
                }
            }
        }
        return target
    }

    private fun compileFixture(): Path {
        val scratch = Files.createDirectories(root.resolve("sdk-fixture"))
        val source = scratch.resolve("ApplicationCapabilityProbe.java")
        Files.writeString(source, """
            package independent;
            import java.util.*;
            import java.util.function.Consumer;
            import tserver.api.*;
            import tserver.api.application.*;
            public final class ApplicationCapabilityProbe implements ApplicationPlugin {
                private static final String KEY = ApplicationCapabilityProbe.class.getProtectionDomain()
                    .getCodeSource().getLocation().toExternalForm() + ".capability.";
                private ApplicationPluginContext context;
                static {
                    put("initialized", true);
                    if (Boolean.getBoolean(KEY + "failInitialization")) throw new AssertionError("fixture initialization");
                }
                public ApplicationCapabilityProbe() {
                    put("constructed", true);
                    if (Boolean.getBoolean(KEY + "fatalConstructor")) throw new StackOverflowError("fixture constructor");
                    if (Boolean.getBoolean(KEY + "failConstructor")) throw new IllegalStateException("fixture constructor");
                }
                private static void put(String name, Object value) { System.getProperties().put(KEY + name, value); }
                private static int increment(String name) {
                    int count = ((Number) System.getProperties().getOrDefault(KEY + name, 0)).intValue() + 1;
                    put(name, count); return count;
                }
                private Set<String> supported() {
                    Set<String> result = new LinkedHashSet<>();
                    for (HostCapability capability : HostCapability.values()) {
                        if (context.supports(capability)) result.add(capability.getId());
                    }
                    return result;
                }
                @SuppressWarnings("unchecked")
                public void onEnable(ApplicationPluginContext context) {
                    this.context = context;
                    put("context", context);
                    put("enableCapabilities", supported());
                    put("storage", context.getStorage());
                    put("enabled", true);
                    Object hook = System.getProperties().get(KEY + "enableHook");
                    if (hook != null) ((Consumer<ApplicationPluginContext>) hook).accept(context);
                    context.getResources().own(() -> {
                        put("cleanupCapabilities", supported());
                        int attempt = increment("resourceAttempts");
                        if (Boolean.getBoolean(KEY + "failResource") && attempt == 1) {
                            throw new IllegalStateException("fixture resource close");
                        }
                        put("resourceClosed", true);
                    });
                    if (Boolean.getBoolean(KEY + "failEnable")) throw new IllegalStateException("fixture onEnable");
                }
                public void onDisable() {
                    increment("disabled");
                    put("disableCapabilities", supported());
                    try {
                        context.getResources().own(() -> put("rejectedResourceClosed", true));
                        put("ownRejected", false);
                    } catch (IllegalStateException expected) { put("ownRejected", true); }
                }
            }
        """.trimIndent(), Charsets.UTF_8)
        val classes = Files.createDirectories(scratch.resolve("classes"))
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) { "SDK fixture requires a JDK" }
        compiler.getStandardFileManager(diagnostics, null, Charsets.UTF_8).use { manager ->
            val classpath = listOf(ApplicationPlugin::class.java, tserver.room.RoomRef::class.java, Unit::class.java)
                .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
                .distinct().joinToString(File.pathSeparator)
            val result = compiler.getTask(null, manager, diagnostics,
                listOf("-encoding", "UTF-8", "-proc:none", "-classpath", classpath, "-d", classes.toString()),
                null, manager.getJavaFileObjects(source.toFile())).call()
            check(result) { diagnostics.diagnostics.joinToString("\n") }
        }
        return classes
    }

    private class ProbeFactory(
        private val webAvailable: Boolean = true,
        private val serverAvailable: Boolean = true,
    ) : ApplicationPluginServiceFactory {
        val created = linkedMapOf<String, ProbeServices>()
        var failCloses = 0
        var failServerGetter = false
        var onCreate: (PluginDescriptor, () -> Boolean) -> Unit = { _, _ -> }
        override fun create(descriptor: PluginDescriptor, assets: PluginAssets, active: () -> Boolean): ApplicationPluginServices {
            assertTrue(active(), "Service assembly must have an active lease")
            return ProbeServices(active, webAvailable, serverAvailable).also {
                created[descriptor.id] = it
                it.failCloses = failCloses
                it.failServerGetter = failServerGetter
                onCreate(descriptor, active)
            }
        }
    }

    private class ProbeServices(
        val active: () -> Boolean,
        webAvailable: Boolean,
        serverAvailable: Boolean,
    ) : ApplicationPluginServices {
        var webReads = 0
        var serverReads = 0
        var registrations = 0
        var snapshots = 0
        var closeAttempts = 0
        var failCloses = 0
        var failServerGetter = false
        var onWebRead: () -> Unit = { }
        var onServerRead: () -> Unit = { }
        var closed = false
        val activeAtClose = mutableListOf<Boolean>()
        val webAdapter: PluginWeb = if (!webAvailable) PluginWeb.Unsupported else object : PluginWeb {
            override fun register(route: WebRoute, handler: WebHandler): Registration {
                check(active())
                registrations++
                return Registration { }
            }
            override fun assets(path: String, resourceRoot: String, access: WebAccess): Registration {
                check(active())
                registrations++
                return Registration { }
            }
        }
        val serverAdapter: ServerView = if (!serverAvailable) ServerView.Unsupported else object : ServerView {
            override fun snapshot(): ApplicationSnapshot {
                snapshots++
                return ApplicationSnapshot(HostContext("capabilities", 1), ApplicationState.STARTING, null)
            }
        }
        override val web: PluginWeb get() { webReads++; onWebRead(); return webAdapter }
        override val server: ServerView get() {
            serverReads++
            onServerRead()
            check(!failServerGetter) { "fixture adapter getter" }
            return serverAdapter
        }
        override fun close() {
            closeAttempts++
            activeAtClose += active()
            if (closeAttempts <= failCloses) error("fixture service close")
            closed = true
        }
    }

    /** Any data operation would be a probe side effect; merely preparing an adapter is permitted. */
    private class ProbeStorageBackend : StorageBackend, StorageDatabase {
        var prepareCount = 0
        var closeCount = 0
        var dataCalls = 0
        override val lane = "application-capability-probe"
        override fun prepare(descriptor: PluginDescriptor): StorageDatabase {
            prepareCount++
            return this
        }
        override fun close() { closeCount++ }
        private fun unexpected(): Nothing { dataCalls++; error("Capability probing must not execute storage") }
        override fun read(query: QuerySpec, signal: CancellationSignal): StorageReadResult = unexpected()
        override fun write(key: MutationKey, commands: List<SqlCommand>, signal: CancellationSignal): StorageWriteResult = unexpected()
        override fun transact(request: TransactionRequest, signal: CancellationSignal): TransactionResult = unexpected()
        override fun findCommit(key: MutationKey, signal: CancellationSignal): CommitLookup = unexpected()
    }
}
