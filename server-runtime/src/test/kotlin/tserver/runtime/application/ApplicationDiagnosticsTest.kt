package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.application.*
import tserver.api.web.*
import tserver.room.*
import java.time.Instant
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class ApplicationDiagnosticsTest {
    private fun report(sequence: Long): RoomDiagnosticsReport = RoomDiagnosticsReport(
        DiagnosticsAvailability.AVAILABLE, listOf(RoomDiagnosticsSnapshot(
            RoomRef(ServerRef(ClusterId("local"), ServerId("server")), RoomInstanceId("room-$sequence")),
            "OPEN", Instant.EPOCH, sequence, null, emptyList(), emptyList(), emptyList(),
            emptyList(), emptyList(), emptyList())))

    private class Backend : ApplicationBackend {
        var revision = 1L
        val snapshots = AtomicInteger()
        val diagnostics = AtomicInteger()
        var diagnosticsHook: (() -> Unit)? = null
        override fun snapshot(): ApplicationSnapshot {
            snapshots.incrementAndGet()
            return ApplicationSnapshot(HostContext("app", revision), ApplicationState.READY, null)
        }
        override fun roomDiagnostics(): RoomDiagnosticsReport {
            diagnostics.incrementAndGet()
            diagnosticsHook?.invoke()
            return ApplicationDiagnosticsTest().report(revision)
        }
        override fun execute(action: ServerAction): BackendExecution = error("must not execute")
    }

    private class Principal(override var subject: String = "admin",
        override var permissions: Set<String> = setOf("server.read")) : WebPrincipal

    @Test
    fun otherThreadsReadOnlyPublishedValues() {
        val backend = Backend()
        val operations = ApplicationOperations(backend)
        val owner = operations.owner("viewer", setOf("server.read"))
        val request = owner.request(Principal(), WebAccess.Permission("server.read"), { true })
        val pool = Executors.newSingleThreadExecutor()
        try {
            pool.submit { repeat(100) {
                assertEquals(1L, operations.snapshot().context.revision)
                assertEquals(1L, owner.server.roomDiagnostics().rooms.single().sequence)
                assertEquals(1L, request.roomDiagnostics().rooms.single().sequence)
            } }.get(5, TimeUnit.SECONDS)
            assertEquals(1, backend.snapshots.get())
            assertEquals(1, backend.diagnostics.get())
            backend.revision = 2
            operations.publish()
            assertEquals(2L, request.roomDiagnostics().rooms.single().sequence)
        } finally { operations.close(); pool.shutdownNow() }
    }

    @Test
    fun publicationWaitsForBothValuesAndFailureKeepsPreviousPair() {
        val executor = Executors.newSingleThreadExecutor()
        val backend = Backend()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val operations = executor.submit<ApplicationOperations> { ApplicationOperations(backend) }.get(5, TimeUnit.SECONDS)
        try {
            val publishing = executor.submit {
                backend.revision = 2
                backend.diagnosticsHook = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                operations.publish()
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(100) {
                assertEquals(1L, operations.snapshot().context.revision)
                assertEquals(1L, operations.roomDiagnostics().rooms.single().sequence)
            }
            release.countDown()
            publishing.get(5, TimeUnit.SECONDS)
            assertEquals(2L, operations.snapshot().context.revision)
            assertEquals(2L, operations.roomDiagnostics().rooms.single().sequence)
            executor.submit {
                backend.revision = 3
                backend.diagnosticsHook = { error("private failure text") }
                assertThrows(IllegalStateException::class.java) { operations.publish() }
            }.get(5, TimeUnit.SECONDS)
            assertEquals(2L, operations.snapshot().context.revision)
            assertEquals(2L, operations.roomDiagnostics().rooms.single().sequence)
        } finally { release.countDown(); operations.close(); executor.shutdownNow() }
    }

    @Test
    fun readsEnforceGrantsRoutePrincipalRequestAndLiveLease() {
        val operations = ApplicationOperations(Backend())
        val denied = operations.owner("no-read", emptySet())
        assertThrows(ServerAccessDeniedException::class.java) { denied.server.roomDiagnostics() }
        var live = true
        val owner = operations.owner("viewer", setOf("server.read")) { live }
        val principal = Principal()
        var requestLive = true
        var authorized = true
        val request = owner.request(principal, WebAccess.Permission("server.read"), { requestLive }, { authorized })
        assertEquals(DiagnosticsAvailability.AVAILABLE, request.roomDiagnostics().availability)
        for (route in listOf(WebAccess.Public, WebAccess.Permission("other"))) {
            assertThrows(ServerAccessDeniedException::class.java) {
                owner.request(principal, route, { true }).roomDiagnostics()
            }
        }
        principal.permissions = emptySet()
        assertThrows(ServerAccessDeniedException::class.java) { request.roomDiagnostics() }
        principal.permissions = setOf("server.read")
        principal.subject = "changed"
        assertThrows(ServerAccessDeniedException::class.java) { request.roomDiagnostics() }
        principal.subject = "admin"
        requestLive = false
        assertThrows(ServerAccessDeniedException::class.java) { request.roomDiagnostics() }
        requestLive = true; authorized = false
        assertThrows(ServerAccessDeniedException::class.java) { request.roomDiagnostics() }
        authorized = true; live = false
        assertThrows(ServerAccessDeniedException::class.java) { request.roomDiagnostics() }
        assertThrows(ServerAccessDeniedException::class.java) { owner.server.roomDiagnostics() }
        live = true; owner.close()
        val renewed = operations.owner("viewer", setOf("server.read"))
        assertThrows(ServerAccessDeniedException::class.java) { request.roomDiagnostics() }
        assertThrows(ServerAccessDeniedException::class.java) { owner.server.roomDiagnostics() }
        assertEquals(DiagnosticsAvailability.AVAILABLE, renewed.server.roomDiagnostics().availability)
        operations.close()
        assertThrows(ServerAccessDeniedException::class.java) { renewed.server.roomDiagnostics() }
    }

    @Test
    fun reportListsAreFrozen() {
        val source = report(1).rooms.toMutableList()
        val frozen = RoomDiagnosticsReport(DiagnosticsAvailability.AVAILABLE, source)
        source.clear()
        assertEquals(1, frozen.rooms.size)
        assertThrows(UnsupportedOperationException::class.java) { (frozen.rooms as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (frozen.rooms.single().plugins as MutableList<*>).clear() }
        val grants = mutableListOf("room.view")
        val plugin = PluginRuntimeDiagnostic("probe", true, true, false, "ACTIVE", grants, emptyList(), emptyList())
        val plugins = mutableListOf(plugin)
        val nested = RoomDiagnosticsSnapshot(report(1).rooms.single().room, "OPEN", Instant.EPOCH, 1, null,
            plugins, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        grants.clear(); plugins.clear()
        assertEquals(listOf("room.view"), nested.plugins.single().consume)
        assertThrows(UnsupportedOperationException::class.java) { (nested.plugins.single().consume as MutableList<*>).clear() }
    }

    @Test
    fun drainAlsoPublishesBothValuesWhenContextIsRejected() {
        val backend = Backend()
        val operations = ApplicationOperations(backend)
        val owner = operations.owner("manager", setOf("server.read", "room.manage"))
        val request = owner.request(Principal(permissions = setOf("server.read", "room.manage")),
            WebAccess.Permission("room.manage"), { true })
        val submitted = request.submit("open", ServerAction.OpenRoom(operations.snapshot().context)) as OperationSubmission.Accepted
        backend.revision = 2
        assertEquals(0, operations.drain())
        assertEquals(2L, request.snapshot().context.revision)
        assertEquals(2L, request.roomDiagnostics().rooms.single().sequence)
        val result = request.operation(submitted.id) as OperationLookup.Found
        assertEquals(OperationFailure.STALE_CONTEXT, result.operation.failure)
        operations.close()
    }

    @Test
    fun legacyBackendDefaultsToUnsupported() {
        val backend = object : ApplicationBackend {
            override fun snapshot() = ApplicationSnapshot(HostContext("legacy", 0), ApplicationState.READY, null)
            override fun execute(action: ServerAction): BackendExecution = error("unused")
        }
        assertSame(RoomDiagnosticsReport.Unsupported, ApplicationOperations(backend).roomDiagnostics())
    }
}
