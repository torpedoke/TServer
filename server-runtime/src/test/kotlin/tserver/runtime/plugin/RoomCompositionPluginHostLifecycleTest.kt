package tserver.runtime.plugin

import example.plugin.RoomLifecycleProbePlugin
import example.plugin.RoomLifecycleContributorPlugin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
import tserver.api.io.CallbackTargetResult
import tserver.api.policy.*
import tserver.api.room.*
import tserver.api.service.*
import tserver.room.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.PluginTestJars
import tserver.runtime.command.SessionCommands
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.io.PluginWorkDrainingException
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.runtime.notification.SessionNotifications
import tserver.runtime.policy.RoomPolicyRuntime
import tserver.runtime.room.RoomCompositionBuilder
import tserver.runtime.room.RoomPluginBudget
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Engine regression coverage using a real catalog and private plugin JAR classloaders. */
class RoomCompositionPluginHostLifecycleTest {
    private val server = ServerRef(ClusterId("test"), ServerId("plugin-lifecycle"))
    private fun ref() = RoomRef(server, RoomInstanceId(UUID.randomUUID().toString()))
    private fun fixture(root: Path, required: String? = null) {
        PluginTestJars.write(root, id = "probe", main = RoomLifecycleProbePlugin::class.java,
            hostCapabilities = required, messageAccess = "broadcast")
        acceptedCatalog(root)
    }
    private fun acceptedCatalog(root: Path): PluginCatalog = PluginCatalog.scan(root).also { catalog ->
        assertEquals(listOf("probe"), catalog.forLifecycle(PluginLifecycle.ROOM).map { it.id },
            "The isolated fixture must be accepted before lifecycle assertions: " + catalog.diagnostics.snapshot())
    }
    private fun context(root: Path): PluginContext {
        val key = root.resolve("probe").toAbsolutePath().toString() + ".context"
        return requireNotNull(System.getProperties()[key] as? PluginContext) { "Plugin did not publish its enabled context: " + key }
    }
    private fun forget(root: Path) { System.getProperties().remove(root.resolve("probe").toAbsolutePath().toString() + ".context") }

    @Test fun `protocol lease has room IO but no fabricated session capabilities`(@TempDir root: Path) {
        fixture(root)
        val catalog = acceptedCatalog(root)
        val native = PluginNativeServices()
        native.prepare(catalog)
        val instance = ref()
        val host = RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
            roomRef = instance, nativeServices = native)
        try {
            assertEquals(RoomResult.Value(instance), host.open())
            val context = context(root)
            for (capability in listOf(HostCapability.COMMANDS, HostCapability.GAMEPLAY, HostCapability.UNIT_OPERATIONS,
                HostCapability.ROOM_VIEW, HostCapability.MESSAGES, HostCapability.EVENTS, HostCapability.ROOM_AUTOMATION,
                HostCapability.ANNOUNCEMENTS)) assertFalse(context.supports(capability), capability.toString())
            assertSame(PluginCommands.Unsupported, context.commands)
            assertSame(PluginRoomView.Unsupported, context.roomView)
            assertTrue(context.supports(HostCapability.ROOM_CAPABILITIES))
            assertTrue(context.io.targets.currentRoom() is CallbackTargetResult.Captured)
            host.close()
            assertTrue(context.io.targets.currentRoom() is CallbackTargetResult.Rejected)
            assertThrows(IllegalStateException::class.java) { context.resources.own(AutoCloseable { }) }
            assertTrue(Files.deleteIfExists(root.resolve("plugin.jar")))
        } finally { host.close(); native.finishClose(1000); forget(root) }
    }

    @Test fun `task capability runs through the composed room owner and closes with it`(@TempDir root: Path) {
        fixture(root, HostCapability.TASKS.id)
        val catalog = acceptedCatalog(root)
        var now = 0L
        val native = PluginNativeServices(runtime = tserver.runtime.io.PluginIoRuntime(nanoTime = { now }))
        native.prepare(catalog)
        val instance = ref()
        val host = RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
            roomRef = instance, nativeServices = native,
            availableHostCapabilities = roomPluginHostCapabilities(nativeServicesAvailable = true))
        try {
            assertEquals(RoomResult.Value(instance), host.open())
            val context = context(root)
            assertTrue(context.supports(HostCapability.TASKS))
            val target = (context.io.targets.currentRoom() as CallbackTargetResult.Captured).target
            context.tasks.register(tserver.api.task.TaskDefinitions.awaitSignal("wait", "done"))
            val task = (context.tasks.start("root", target, tserver.api.task.TaskSpec("wait")) as tserver.api.task.TaskStart.Accepted).task
            now += 100_000_000L; native.drain()
            val snapshot = (context.tasks.snapshot(task) as tserver.api.task.TaskLookup.Found).snapshot
            context.tasks.signal(snapshot.address, "done")
            now += 100_000_000L; native.drain()
            assertEquals(tserver.api.task.TaskStatus.FINISHED, (context.tasks.snapshot(task) as tserver.api.task.TaskLookup.Found).snapshot.status)
            (context.io as tserver.runtime.io.PluginIoRuntime.Owner).close()
            assertFalse(context.supports(HostCapability.TASKS), "Native owner revocation must revoke task capability before the outer room lease closes")
            host.close()
            assertFalse(context.supports(HostCapability.TASKS))
            assertEquals(tserver.api.task.TaskLookup.Rejected(tserver.api.task.TaskFailure.OWNER_CLOSED), context.tasks.snapshot(task))
        } finally { host.close(); native.finishClose(1000); forget(root) }
    }

    @Test fun `preflight promise cannot replace actual capability validation`(@TempDir root: Path) {
        fixture(root, HostCapability.COMMANDS.id)
        val catalog = acceptedCatalog(root)
        RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
            requiredPlugins = setOf("probe"), availableHostCapabilities = roomPluginHostCapabilities(true)).use { host ->
            assertTrue(host.open() is RoomResult.Rejected)
            assertTrue(host.enabledPluginIds().isEmpty())
            assertFalse(Files.exists(root.resolve("probe/enabled.txt")))
            assertEquals("CAPABILITY_MISSING", catalog.diagnostics.snapshot().single().code)
            assertNotNull(host.lastFailure)
        }
        forget(root)
    }

    @Test fun `lazy session services and required checks run after component startup`(@TempDir root: Path) {
        fixture(root, HostCapability.COMMANDS.id)
        val commands = SessionCommands(GameSession(FakeGame().ports()))
        val builder = RoomCompositionBuilder()
        var started = false
        builder.registerHostComponent(RoomComponentDefinition(RoomComponentId("core.session"), emptySet()), RoomComponentFactory {
            object : RoomComponent {
                override fun start(context: RoomComponentContext) { started = true }
                override fun close(context: RoomCleanupContext) { started = false }
            }
        })
        val host = RoomCompositionPluginHost(root, acceptedCatalog(root), builder, server, StandardRoomTypes.ROOM,
            components = setOf(RoomComponentId("core.session")), requiredPlugins = setOf("probe"),
            sessionServices = { check(started); RoomPluginSessionServices(commands) },
            availableHostCapabilities = roomPluginHostCapabilities(true))
        try {
            assertTrue(host.open() is RoomResult.Value)
            assertTrue(context(root).supports(HostCapability.COMMANDS))
            assertEquals("1", Files.readString(root.resolve("probe/enabled.txt")))
        } finally { host.close(); commands.close(); forget(root) }
        assertFalse(started)
    }

    @Test fun `closing same id in one room does not revoke another rooms service publication`(@TempDir root: Path) {
        val first = root.resolve("first"); val second = root.resolve("second")
        fixture(first); fixture(second)
        val catalog = PluginCatalog.scan(first)
        val native = PluginNativeServices()
        native.prepare(catalog)
        val a = RoomCompositionPluginHost(first, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM, nativeServices = native)
        val b = RoomCompositionPluginHost(second, PluginCatalog.scan(second), RoomCompositionBuilder(), server, StandardRoomTypes.ROOM, nativeServices = native)
        try {
            assertTrue(a.open() is RoomResult.Value); assertTrue(b.open() is RoomResult.Value)
            val firstId = PluginServiceId("probe.first", 1); val secondId = PluginServiceId("probe.second", 1)
            context(first).services.publish(firstId) { _, _ -> }
            context(second).services.publish(secondId) { _, _ -> }
            a.close()
            assertNotNull(context(second).services.find(secondId))
            assertNull(context(second).services.find(firstId))
            assertTrue(b.enabledPluginIds().contains("probe"))
        } finally { a.close(); b.close(); native.finishClose(1000); forget(first); forget(second) }
    }

    @Test fun `commands events and explicit resources share a quota and registration close returns slots`(@TempDir root: Path) {
        fixture(root)
        val session = GameSession(FakeGame().ports())
        SessionMessages(SessionMessageTransport(session)).use { messages ->
            SessionCommands(session, messages).use { commands ->
                SessionNotifications(session, messages).use { notifications ->
                    val host = RoomCompositionPluginHost(root, acceptedCatalog(root), RoomCompositionBuilder(), server,
                        StandardRoomTypes.ROOM, pluginBudgets = mapOf("probe" to RoomPluginBudget(maxResources = 1)),
                        sessionServices = { RoomPluginSessionServices(commands, notifications) },
                        availableHostCapabilities = roomPluginHostCapabilities(true))
                    try {
                        assertTrue(host.open() is RoomResult.Value)
                        val context = context(root)
                        val resource = context.resources.own(AutoCloseable { })
                        assertThrows(IllegalStateException::class.java) { context.events.subscribe { } }
                        resource.close()
                        val subscription = context.events.subscribe { }
                        assertThrows(IllegalStateException::class.java) {
                            context.commands.register(PluginCommand("budgetprobe", "probe", CommandAccess.CONSOLE,
                                setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH)), PluginCommandHandler { CommandResponse(ReplyStatus.SUCCESS, "ok") })
                        }
                        assertNull(commands.registry.resolve(listOf("budgetprobe")))
                        subscription.close()
                        context.roomView.subscribe { }.close()
                        context.announcements.claimReturnAnnouncements().close()
                        context.resources.own(AutoCloseable { }).close()
                    } finally { host.close(); forget(root) }
                }
            }
        }
    }

    @Test fun `policy domains and request admission default deny when explicit grants omit owner`(@TempDir root: Path) {
        fixture(root)
        val instance = ref()
        val policies = RoomPolicyRuntime(instance)
        val admission = tserver.runtime.room.ConnectionAdmissionRuntime(instance, supported = true)
        val host = RoomCompositionPluginHost(root, acceptedCatalog(root), RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
            roomRef = instance, policyRuntime = policies, connectionAdmission = admission,
            policyGrants = mapOf("probe" to setOf(PolicyDomain.START_GATE)), connectionAdmissionGrants = emptySet())
        try {
            assertTrue(host.open() is RoomResult.Value)
            val context = context(root)
            context.policies.registerStartGate("allowed") { GateDecision.Allow }
            assertThrows(IllegalStateException::class.java) { context.policies.registerController("denied") { ControllerDecision.UseDefault } }
            assertSame(PluginConnectionAdmission.Unsupported, context.connectionAdmission)
            assertFalse(context.supports(HostCapability.CONNECTION_ADMISSION))
        } finally { host.close(); policies.close(); admission.close(); forget(root) }
    }

    @Test fun `selected provider missing registration fails before admission`(@TempDir root: Path) {
        fixture(root)
        val instance = ref()
        val policies = RoomPolicyRuntime(instance, PolicySelection(startGates = setOf(PolicyId("probe", "gate"))))
        val host = RoomCompositionPluginHost(root, acceptedCatalog(root), RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
            roomRef = instance, policyRuntime = policies, selectedPolicyProviders = setOf("probe"))
        try {
            assertTrue(host.open() is RoomResult.Rejected)
            assertNotEquals(AdmissionDecision.OPEN, host.room?.admissionDecision())
            assertEquals("1", Files.readString(root.resolve("probe/enabled.txt")))
            assertEquals("1", Files.readString(root.resolve("probe/disabled.txt")))
        } finally { host.close(); policies.close(); forget(root) }
    }

    @Test fun `revoked selected policy fails step and closes admission immediately`(@TempDir root: Path) {
        fixture(root)
        val instance = ref()
        val policies = RoomPolicyRuntime(instance)
        val host = RoomCompositionPluginHost(root, acceptedCatalog(root), RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
            roomRef = instance, policyRuntime = policies, selectedPolicyProviders = setOf("probe"))
        try {
            assertTrue(host.open() is RoomResult.Value)
            val registration = context(root).policies.registerStartGate("gate") { GateDecision.Allow }
            policies.select(PolicySelection(startGates = setOf(PolicyId("probe", "gate"))))
            registration.close()
            assertTrue(host.step() is RoomResult.Rejected)
            assertEquals("SELECTED_POLICY_REVOKED", host.lastFailure)
            assertEquals(AdmissionDecision.CLOSED, host.room!!.admissionDecision())
            assertTrue(host.enabledPluginIds().isEmpty())
        } finally { host.close(); policies.close(); forget(root) }
    }
    @Test fun `running IO keeps components and plugin loader alive until explicit close retry`(@TempDir root: Path) {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        System.getProperties()["tserver.test.async.entered"] = entered
        System.getProperties()["tserver.test.async.release"] = release
        PluginTestJars.write(root, id = "async-fixture", main = example.plugin.AsyncFixturePlugin::class.java,
            resources = mapOf("probe.txt" to "alive".toByteArray()))
        val catalog = PluginCatalog.scan(root)
        val native = PluginNativeServices()
        native.prepare(catalog)
        val builder = RoomCompositionBuilder()
        var componentCloses = 0
        builder.registerHostComponent(RoomComponentDefinition(RoomComponentId("core.retained"), emptySet()), RoomComponentFactory {
            object : RoomComponent {
                override fun start(context: RoomComponentContext) {}
                override fun close(context: RoomCleanupContext) { componentCloses++ }
            }
        })
        val host = RoomCompositionPluginHost(root, catalog, builder, server, StandardRoomTypes.ROOM,
            components = setOf(RoomComponentId("core.retained")), nativeServices = native)
        try {
            assertTrue(host.open() is RoomResult.Value)
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertThrows(PluginWorkDrainingException::class.java) { host.close() }
            assertTrue(host.isClosePending)
            assertEquals(0, componentCloses)
            assertEquals(AdmissionDecision.CLOSED, host.room!!.admissionDecision())
            release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (native.runtime.stats().outstanding > 0 && System.nanoTime() < deadline) Thread.sleep(1)
            assertEquals("true", System.getProperty("tserver.test.async.loader"))
            assertNull(System.getProperty("tserver.test.async.callback"))
            host.close()
            assertTrue(host.isCloseConfirmed)
            assertEquals(1, componentCloses)
            assertTrue(Files.deleteIfExists(root.resolve("plugin.jar")))
        } finally {
            release.countDown()
            native.finishClose(1000)
            host.close()
            listOf("entered", "release", "loader", "callback").forEach { System.getProperties().remove("tserver.test.async." + it) }
        }
    }

    @Test fun `component quota rejects second contribution before any selected factory starts`(@TempDir root: Path) {
        PluginTestJars.write(root, id = "probe", main = RoomLifecycleContributorPlugin::class.java)
        val jar = root.resolve("plugin.jar")
        java.nio.file.FileSystems.newFileSystem(jar).use { zip ->
            val descriptor = zip.getPath("/tserver-plugin.properties")
            Files.writeString(descriptor, Files.readString(descriptor) + "room-components=true\n")
        }
        val catalog = acceptedCatalog(root)
        val host = RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
            components = setOf(RoomComponentId("probe.first")),
            pluginBudgets = mapOf("probe" to RoomPluginBudget(maxComponents = 1)))
        try {
            assertTrue(host.open() is RoomResult.Rejected)
            assertTrue(host.enabledPluginIds().isEmpty())
            assertEquals("ENABLE_FAILED", catalog.diagnostics.snapshot().single().code)
        } finally { host.close() }
    }

}
