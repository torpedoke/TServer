package tserver.runtime.room

import example.plugin.UnifiedRoomPluginFixture
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
import tserver.api.gameplay.UnitGameplayFailure
import tserver.api.gameplay.UnitQueryResult
import tserver.api.io.*
import tserver.api.schedule.*
import tserver.api.service.*
import tserver.api.policy.PolicyId
import tserver.api.policy.PolicySelection
import tserver.api.room.*
import tserver.game.EnginePhase
import tserver.game.OperationResult
import tserver.room.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.PluginTestJars
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.plugin.*
import tserver.runtime.policy.RoomPolicyRuntime
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.util.UUID

/** Production catalog/classloaders and fake engine ports; deliberately independent of RoomSpec parsing. */
class UnifiedRoomPluginHostTest {
    private val server = ServerRef(ClusterId("test"), ServerId("unified-host"))
    private fun ref() = RoomRef(server, RoomInstanceId(UUID.randomUUID().toString()))

    @Test fun `ordinary consumer and contributor share the composed host and enable once`(@TempDir root: Path) {
        val directory = root.resolve("plugins")
        UnifiedSdkPluginJar.write(directory)
        fixture(directory, "consumer", requiredRoom = true,
            extra = "host-capabilities.required=core.commands,core.messages,core.room.view,core.gameplay\n")
        fixture(directory, "contributor", requiredRoom = true, contributor = true)
        val catalog = PluginCatalog.scan(directory)
        val native = PluginNativeServices()
        native.prepare(catalog)
        val game = FakeGame().apply { unitRead = { availableUnits() } }
        val room = gameRoom(root, catalog, game, setOf("ordinary", "consumer", "contributor"), native)
        try {
            assertEquals(OperationResult.Accepted, room.open())
            assertTrue(room.admissionOpen())
            val contexts = listOf("ordinary", "consumer", "contributor").associateWith { owner ->
                assertEquals(1, log(directory, owner, "enable.log").size, owner)
                assertNotSame(UnifiedRoomPluginFixture::class.java.classLoader, captured(directory, owner, "loader"), owner)
                context(directory, owner)
            }
            assertEquals("1", Files.readString(directory.resolve("contributor/contributions.txt")),
                "The enabled contributor must be the same object used during assembly")
            assertEquals("0", Files.readString(directory.resolve("consumer/contributions.txt")))
            assertNotSame(captured(directory, "ordinary", "loader"), captured(directory, "consumer", "loader"))
            game.phase = EnginePhase.IN_MATCH
            room.step() // Publish notifications before asserting the view and message services.
            val scopes = contexts.map { (owner, context) ->
                for (capability in listOf(HostCapability.ROOM_CAPABILITIES, HostCapability.COMMANDS, HostCapability.MESSAGES, HostCapability.ROOM_VIEW, HostCapability.GAMEPLAY)) {
                    assertTrue(context.supports(capability), "$owner: $capability")
                }
                assertTrue(context.io.targets.currentRoom() is CallbackTargetResult.Captured,
                    "$owner IO must use the official session room scope")
                context.commands.register(command("probe-" + owner), PluginCommandHandler { CommandResponse(ReplyStatus.SUCCESS, owner) })
                assertTrue(context.messages.toRoom(RoomMessage("probe", null)) is PluginMessageSubmission.Accepted,
                    "$owner messages must submit through official notification services")
                assertTrue(context.gameplay.readUnits() is UnitQueryResult.Available, "$owner gameplay must reach the fake backend")
                assertEquals(room.hosted!!.roomSnapshot()!!.context, capability(context).state().context, owner)
                context.roomView.subscribe { }
                val snapshot = context.roomView.snapshot()
                assertTrue(snapshot is RoomViewResult.Available, "$owner room view must be backed by official notifications")
                (snapshot as RoomViewResult.Available).snapshot.scope
            }
            assertEquals(1, scopes.distinct().size, "All plugin kinds must observe the same official session")
            val state = capability(contexts.getValue("consumer"))
            assertEquals(room.hosted!!.roomSnapshot()!!.context, state.state().context)
            val owned = mutableListOf<String>()
            contexts.forEach { (owner, context) -> context.resources.own(AutoCloseable { owned += owner }) }
            assertEquals(OperationResult.Accepted, room.close())
            assertEquals(setOf("ordinary", "consumer", "contributor"), owned.toSet())
            for (owner in contexts.keys) assertEquals(1, log(directory, owner, "disable.log").size, owner)
            assertThrows(RoomCapabilityRevokedException::class.java) { state.state() }
        } finally {
            room.close()
            native.close()
            forget(directory, "ordinary", "consumer", "contributor")
        }
    }

    @Test fun `selected contributor is assembled and enabled by the same instance`(@TempDir root: Path) {
        val directory = root.resolve("plugins")
        fixture(directory, "contributor", contributor = true)
        val builder = RoomCompositionBuilder()
        val expected = ref()
        val host = RoomCompositionPluginHost(directory, PluginCatalog.scan(directory), builder, server, StandardRoomTypes.ENTRY,
            components = setOf(RoomComponentId("contributor.probe")), includeDefaults = false,
            requiredPlugins = setOf("contributor"), roomRef = expected)
        try {
            assertTrue(host.open() is RoomResult.Value)
            assertEquals(setOf("contributor"), host.enabledPluginIds())
            assertEquals(expected, captured(directory, "contributor", "componentRoom"))
            assertEquals(expected, host.room!!.ref)
            assertEquals("1", Files.readString(directory.resolve("contributor/contributions.txt")))
            assertEquals(1, log(directory, "contributor", "enable.log").size)
            host.close()
            host.close()
            assertEquals(1, log(directory, "contributor", "disable.log").size)
        } finally { host.close(); forget(directory, "contributor") }
    }

    @Test fun `resource cleanup retries without enabling or disabling plugin again`(@TempDir root: Path) {
        val directory = root.resolve("plugins")
        fixture(directory, "consumer", requiredRoom = true)
        control(directory, "consumer", "fail-cleanup-once")
        val room = gameRoom(root, PluginCatalog.scan(directory), FakeGame(), setOf("consumer"))
        try {
            assertEquals(OperationResult.Accepted, room.open())
            val old = capability(context(directory, "consumer"))
            assertTrue(room.close() is OperationResult.Rejected)
            assertFalse(room.isCloseConfirmed())
            assertFalse(room.admissionOpen())
            assertEquals(1, log(directory, "consumer", "disable.log").size)
            assertThrows(RoomCapabilityRevokedException::class.java) { old.state() }
            assertEquals(OperationResult.Accepted, room.close())
            assertTrue(room.isCloseConfirmed())
            assertEquals(listOf("1", "2"), log(directory, "consumer", "cleanup.log"))
            assertEquals(1, log(directory, "consumer", "enable.log").size)
            assertEquals(1, log(directory, "consumer", "disable.log").size)
        } finally { room.close(); forget(directory, "consumer") }
    }

    @Test fun `pending official component cleanup does not repeat plugin disable`(@TempDir root: Path) {
        val directory = root.resolve("plugins")
        fixture(directory, "consumer", requiredRoom = true)
        val game = FakeGame()
        val room = gameRoom(root, PluginCatalog.scan(directory), game, setOf("consumer"))
        try {
            assertEquals(OperationResult.Accepted, room.open())
            game.deferDestroy = true
            assertTrue(room.close() is OperationResult.Rejected)
            assertTrue(room.isClosePending())
            assertEquals(1, log(directory, "consumer", "disable.log").size)
            assertEquals(1, log(directory, "consumer", "cleanup.log").size)
            assertTrue(room.pollClose() is OperationResult.Rejected)
            assertEquals(1, log(directory, "consumer", "disable.log").size)
            game.completeDeferredDestroy()
            assertEquals(OperationResult.Accepted, room.pollClose())
            assertTrue(room.isCloseConfirmed())
            assertEquals(1, log(directory, "consumer", "disable.log").size)
            assertEquals(1, log(directory, "consumer", "cleanup.log").size)
        } finally {
            if (!room.isCloseConfirmed()) { game.completeDeferredDestroy(); room.pollClose() }
            forget(directory, "consumer")
        }
    }

    @Test fun `required plugin enable failure never publishes open admission`(@TempDir root: Path) {
        val directory = root.resolve("plugins")
        fixture(directory, "required", requiredRoom = true)
        control(directory, "required", "fail-enable")
        var published = 0
        val room = gameRoom(root, PluginCatalog.scan(directory), FakeGame(), setOf("required"), onOpened = { published++ })
        try {
            assertTrue(room.open() is OperationResult.Rejected)
            assertFalse(room.admissionOpen())
            assertFalse(room.acceptsRegistration)
            assertEquals(0, published, "Session readiness must not escape before plugin enable succeeds")
            assertEquals(1, log(directory, "required", "enable.log").size)
            room.close()
            assertEquals(1, log(directory, "required", "disable.log").size)
        } finally { room.close(); forget(directory, "required") }
    }

    @Test fun `selected policy provider must enable and actually register before admission`(@TempDir root: Path) {
        for (failEnable in listOf(false, true)) {
            val directory = root.resolve(if (failEnable) "throws" else "missing-registration")
            fixture(directory, "provider")
            if (failEnable) control(directory, "provider", "fail-enable")
            val expected = ref()
            val policies = RoomPolicyRuntime(expected, PolicySelection(controller = PolicyId("provider", "chosen")))
            val builder = RoomCompositionBuilder()
            val host = RoomCompositionPluginHost(directory, PluginCatalog.scan(directory), builder, server, StandardRoomTypes.ENTRY,
                includeDefaults = false, roomRef = expected, policyRuntime = policies,
                selectedPolicyProviders = setOf("provider"))
            try {
                assertTrue(host.open() is RoomResult.Rejected, "Selected provider must not fall back to the built-in default")
                assertTrue(host.room == null || host.room!!.admissionDecision() != AdmissionDecision.OPEN)
                host.close()
                assertEquals(1, log(directory, "provider", "enable.log").size)
                assertEquals(1, log(directory, "provider", "disable.log").size)
            } finally { host.close(); policies.close(); forget(directory, "provider") }
        }
    }

    @Test fun `rebuild revokes old capability command view message and gameplay handles`(@TempDir root: Path) {
        val directory = root.resolve("plugins")
        fixture(directory, "consumer", requiredRoom = true)
        val catalog = PluginCatalog.scan(directory)
        val first = gameRoom(root, catalog, FakeGame(), setOf("consumer"))
        var second: ComposedGameRoom? = null
        try {
            assertEquals(OperationResult.Accepted, first.open())
            val oldContext = context(directory, "consumer")
            val oldCapability = capability(oldContext)
            val oldCommands = oldContext.commands
            val oldView = oldContext.roomView
            val oldMessages = oldContext.messages
            val oldGameplay = oldContext.gameplay
            val firstRef = first.roomInstanceRef
            assertEquals(OperationResult.Accepted, first.close())
            second = gameRoom(root, catalog, FakeGame(), setOf("consumer"))
            assertEquals(OperationResult.Accepted, second.open())
            assertNotEquals(firstRef, second.roomInstanceRef)
            val newContext = context(directory, "consumer")
            assertNotSame(oldContext, newContext)
            assertNotNull(capability(newContext).state())
            assertThrows(RoomCapabilityRevokedException::class.java) { oldCapability.state() }
            assertEquals(RoomCapabilityLookup.Stale, oldContext.roomCapabilities.find(StandardRoomCapabilityContracts.AUTHORITATIVE_GAME))
            assertEquals(RoomViewResult.Rejected(RoomViewFailure.OWNER_CLOSED), oldView.snapshot())
            assertEquals(UnitQueryResult.Rejected(UnitGameplayFailure.OWNER_CLOSED), oldGameplay.readUnits())
            assertEquals(PluginMessageSubmission.Rejected(PluginMessageFailure.OWNER_CLOSED),
                oldMessages.toRoom(RoomMessage("must not reach the new room", null)))
            assertThrows(IllegalStateException::class.java) {
                oldCommands.register(command("stale"), PluginCommandHandler { CommandResponse(ReplyStatus.SUCCESS, "stale") })
            }
            val enables = log(directory, "consumer", "enable.log")
            assertEquals(2, enables.size)
            assertNotEquals(enables[0], enables[1], "Rebuild must create a fresh plugin object")
        } finally { second?.close(); first.close(); forget(directory, "consumer") }
    }

    @Test fun `same plugin id in concurrent rooms keeps native owners isolated across close and rebuild`(@TempDir root: Path) {
        val directory = root.resolve("plugins")
        fixture(directory, "consumer", requiredRoom = true)
        val catalog = PluginCatalog.scan(directory)
        val native = PluginNativeServices()
        native.prepare(catalog)
        val first = gameRoom(root, catalog, FakeGame(), setOf("consumer"), native)
        val secondGame = FakeGame().apply { unitRead = { availableUnits() } }
        val second = gameRoom(root, catalog, secondGame, setOf("consumer"), native)
        var rebuilt: ComposedGameRoom? = null
        try {
            assertEquals(OperationResult.Accepted, first.open())
            val firstRef = first.roomInstanceRef
            val firstContext = context(directory, "consumer")
            val firstIo = firstContext.io
            val firstScheduler = firstContext.scheduler
            val firstTarget = (firstIo.targets.currentRoom() as CallbackTargetResult.Captured).target
            val firstServiceId = PluginServiceId("consumer.first", 1)
            firstContext.services.publish(firstServiceId) { _, call -> call.complete(IoValue.Text("first")) }

            assertEquals(OperationResult.Accepted, second.open())
            val secondContext = context(directory, "consumer")
            val secondTarget = (secondContext.io.targets.currentRoom() as CallbackTargetResult.Captured).target
            assertNotEquals(firstRef, second.roomInstanceRef)
            assertNotSame(firstContext, secondContext)
            assertNotSame(firstIo, secondContext.io, "Owner identity must not be keyed only by plugin ID")
            assertNotSame(firstTarget, secondTarget)
            assertEquals(ScheduleSubmission.Rejected(ScheduleFailure.STALE_TARGET),
                secondContext.scheduler.after(firstTarget, 0) { fail<Unit>("Cross-room scheduled callback") })
            assertEquals(IoSubmission.Rejected(IoFailure.STALE_TARGET), secondContext.io.submit(
                sink = firstTarget.sink<IoResult> { fail<Unit>("Cross-room IO callback") },
                work = IoWork { error("Rejected cross-room work must never execute") }))

            val secondServiceId = PluginServiceId("consumer.second", 1)
            secondContext.services.publish(secondServiceId) { _, call -> call.complete(IoValue.Text("second")) }
            val secondService = requireNotNull(secondContext.services.find(secondServiceId))
            val oldFirstServiceSeenBySecond = requireNotNull(secondContext.services.find(firstServiceId))
            assertEquals(IoSubmission.Rejected(IoFailure.STALE_TARGET), secondService.request(
                PluginServiceCall(secondServiceId, "probe"), firstTarget.sink<IoResult> { fail<Unit>("Cross-room service callback") }))
            var firstFires = 0
            var secondFires = 0
            assertTrue(firstScheduler.after(firstTarget, 0) { firstFires++ } is ScheduleSubmission.Accepted)
            assertTrue(secondContext.scheduler.after(secondTarget, 0) { secondFires++ } is ScheduleSubmission.Accepted)

            assertEquals(OperationResult.Accepted, first.close())
            native.drain()
            assertEquals(0, firstFires, "Closed room callbacks must be dropped")
            assertEquals(1, secondFires, "Closing the same plugin ID elsewhere must not revoke this room's timer")
            assertEquals(CallbackTargetResult.Rejected(CallbackTargetFailure.OWNER_CLOSED), firstIo.targets.currentRoom())
            assertEquals(IoSubmission.Rejected(IoFailure.OWNER_CLOSED), firstIo.submit(
                sink = firstTarget.sink<IoResult> { fail<Unit>("Revoked IO callback") },
                work = IoWork { error("Revoked owner work must never execute") }))
            assertEquals(ScheduleSubmission.Rejected(ScheduleFailure.OWNER_CLOSED),
                firstScheduler.after(firstTarget, 0) { firstFires++ })
            assertTrue(secondContext.io.targets.currentRoom() is CallbackTargetResult.Captured)
            assertTrue(second.admissionOpen())
            assertNotNull(capability(secondContext).state())
            assertNotNull(secondContext.services.find(secondServiceId), "Revocation must use the exact native owner, not owner ID")
            val responses = mutableListOf<IoResult>()
            assertTrue(secondService.request(PluginServiceCall(secondServiceId, "probe"),
                secondTarget.sink<IoResult> { responses += it }) is IoSubmission.Accepted)
            native.drain(); native.drain()
            assertEquals(listOf(IoResult.Completed(IoValue.Text("second"))), responses)
            secondGame.phase = EnginePhase.IN_MATCH
            second.step()
            assertTrue(secondContext.gameplay.readUnits() is UnitQueryResult.Available)

            rebuilt = gameRoom(root, catalog, FakeGame(), setOf("consumer"), native)
            assertEquals(OperationResult.Accepted, rebuilt.open())
            assertNotEquals(firstRef, rebuilt.roomInstanceRef)
            val rebuiltContext = context(directory, "consumer")
            val rebuiltTarget = (rebuiltContext.io.targets.currentRoom() as CallbackTargetResult.Captured).target
            assertNotSame(firstTarget, rebuiltTarget)
            assertEquals(IoSubmission.Rejected(IoFailure.STALE_TARGET), rebuiltContext.io.submit(
                sink = firstTarget.sink<IoResult> { fail<Unit>("Rebuilt room reused revoked target") },
                work = IoWork { error("Rebuilt room must reject the old native target") }))
            assertEquals(ScheduleSubmission.Rejected(ScheduleFailure.STALE_TARGET),
                rebuiltContext.scheduler.after(firstTarget, 0) { firstFires++ })
            rebuiltContext.services.publish(firstServiceId) { _, call -> call.complete(IoValue.Text("rebuilt")) }
            assertEquals(IoSubmission.Rejected(IoFailure.OWNER_CLOSED), oldFirstServiceSeenBySecond.request(
                PluginServiceCall(firstServiceId, "probe"), secondTarget.sink<IoResult> { responses += it }))
            val newFirstServiceSeenBySecond = requireNotNull(secondContext.services.find(firstServiceId))
            assertTrue(newFirstServiceSeenBySecond.request(PluginServiceCall(firstServiceId, "probe"),
                secondTarget.sink<IoResult> { responses += it }) is IoSubmission.Accepted)
            native.drain(); native.drain()
            assertEquals(listOf(IoResult.Completed(IoValue.Text("second")), IoResult.Completed(IoValue.Text("rebuilt"))), responses)
            assertEquals(0, firstFires)
            assertEquals(3, log(directory, "consumer", "enable.log").size)
        } finally {
            rebuilt?.close()
            second.close()
            first.close()
            native.close()
            forget(directory, "consumer")
        }
    }

    @Test fun `lightweight entry uses the composition host but exposes no session services`(@TempDir root: Path) {
        val directory = root.resolve("plugins")
        UnifiedSdkPluginJar.write(directory, "entry")
        val host = RoomCompositionPluginHost(directory, PluginCatalog.scan(directory), RoomCompositionBuilder(), server,
            StandardRoomTypes.ENTRY, includeDefaults = false, requiredPlugins = setOf("entry"))
        try {
            assertTrue(host.open() is RoomResult.Value)
            assertEquals(setOf("entry"), host.enabledPluginIds())
            val context = context(directory, "entry")
            for (capability in listOf(HostCapability.COMMANDS, HostCapability.GAMEPLAY, HostCapability.ROOM_VIEW)) {
                assertFalse(context.supports(capability), "ENTRY without a session must not advertise $capability")
            }
            val failure = assertThrows(UnsupportedCapabilityException::class.java) {
                context.commands.register(command("entry"), PluginCommandHandler { CommandResponse(ReplyStatus.SUCCESS, "entry") })
            }
            assertEquals(HostCapability.COMMANDS, failure.capability)
            assertEquals(RoomViewResult.Rejected(RoomViewFailure.UNSUPPORTED), context.roomView.snapshot())
            assertEquals(UnitQueryResult.Rejected(UnitGameplayFailure.UNSUPPORTED), context.gameplay.readUnits())
            assertThrows(UnsupportedCapabilityException::class.java) { context.roomView.subscribe { } }
            host.close()
            assertEquals(1, log(directory, "entry", "enable.log").size)
            assertEquals(1, log(directory, "entry", "disable.log").size)
        } finally { host.close(); forget(directory, "entry") }
    }

    @Test fun diagnosticCacheIsCrossThreadReadableAndIsolatedBetweenRooms(@TempDir root: Path) {
        val directory = root.resolve("plugins")
        fixture(directory, "consumer")
        val catalog = PluginCatalog.scan(directory)
        val first = gameRoom(root, catalog, FakeGame(), setOf("consumer"))
        val second = gameRoom(root, catalog, FakeGame(), setOf("consumer"))
        try {
            assertEquals(OperationResult.Accepted, first.open())
            assertEquals(OperationResult.Accepted, second.open())
            val initial = requireNotNull(first.roomDiagnostics())
            assertEquals("ACTIVE", initial.plugins.single().state)
            assertTrue(initial.plugins.single().enabled)
            assertTrue(initial.plugins.single().active)
            assertSame(initial, java.util.concurrent.CompletableFuture.supplyAsync { first.roomDiagnostics() }.get())
            assertThrows(UnsupportedOperationException::class.java) {
                (initial.plugins as MutableList<*>).clear()
            }
            assertEquals(OperationResult.Accepted, first.close())
            assertEquals("CLOSED", first.roomDiagnostics()!!.state)
            assertFalse(first.roomDiagnostics()!!.plugins.single().active)
            second.step()
            assertEquals("ACTIVE", second.roomDiagnostics()!!.plugins.single().state, "Shared catalog cannot overwrite room lease state")
            assertTrue(initial.plugins.single().active, "Prior publications must remain immutable")
            assertNotEquals(first.roomDiagnostics()!!.room, second.roomDiagnostics()!!.room)
        } finally { first.close(); second.close(); forget(directory, "consumer") }
    }

    private fun gameRoom(root: Path, catalog: PluginCatalog, game: FakeGame, required: Set<String>,
        native: PluginNativeServices? = null, onOpened: () -> Unit = {}): ComposedGameRoom =
        ComposedGameRoom(server, ::ref, OfficialRoomMode.GAME, OfficialRoomFactory { _, _ ->
            HostedGameRoom(GameSession(game.ports()), root, catalog, requiredPlugins = required,
                nativeServices = native, onOpened = onOpened)
        }, ComposedRoomPlugins(root.resolve("plugins"), catalog, required, nativeServices = native))

    private fun fixture(directory: Path, owner: String, requiredRoom: Boolean = false,
        contributor: Boolean = false, extra: String = "") {
        PluginTestJars.write(directory, "$owner.jar", owner, UnifiedRoomPluginFixture::class.java,
            messageAccess = "broadcast")
        val metadata = buildString {
            append("\n")
            if (requiredRoom) append("room-capabilities.required=core.game.authoritative@1\n")
            if (contributor) append("room-components=true\n")
            append(extra)
        }
        FileSystems.newFileSystem(URI.create("jar:" + directory.resolve("$owner.jar").toUri()), emptyMap<String, Any>()).use {
            Files.writeString(it.getPath("/tserver-plugin.properties"), metadata, APPEND)
        }
    }

    private fun control(directory: Path, owner: String, marker: String) {
        Files.createDirectories(directory.resolve(owner))
        Files.writeString(directory.resolve(owner).resolve(marker), "true")
    }

    private fun command(name: String) = PluginCommand(name, "unified host probe", CommandAccess.CONSOLE, setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH))
    private fun capability(context: PluginContext): RoomAuthoritativeGameCapability =
        (context.roomCapabilities.find(StandardRoomCapabilityContracts.AUTHORITATIVE_GAME) as RoomCapabilityLookup.Available).capability
    private fun captured(directory: Path, owner: String, suffix: String): Any? =
        System.getProperties()[directory.resolve(owner).toAbsolutePath().normalize().toString() + ".$suffix"]
    private fun context(directory: Path, owner: String) = requireNotNull(captured(directory, owner, "context") as? PluginContext) {
        "Plugin did not enable through the production host: $owner"
    }
    private fun log(directory: Path, owner: String, file: String): List<String> =
        directory.resolve(owner).resolve(file).let { if (Files.exists(it)) Files.readAllLines(it) else emptyList() }
    private fun forget(directory: Path, vararg owners: String) {
        for (owner in owners) for (suffix in listOf("context", "loader", "componentRoom")) {
            System.getProperties().remove(directory.resolve(owner).toAbsolutePath().normalize().toString() + ".$suffix")
        }
    }
}
