package tserver.runtime.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.OperationFailure
import tserver.api.application.OperationId
import tserver.api.application.OperationLookup
import tserver.api.application.OperationState
import tserver.api.application.OperationSubmission
import tserver.api.application.RoomContext
import tserver.api.application.RoomSnapshot
import tserver.api.application.RoomState
import tserver.api.application.ServerAccessDeniedException
import tserver.api.application.ServerAction
import tserver.api.application.ServerRequestAccess
import tserver.api.web.WebAccess
import tserver.api.web.WebPrincipal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ApplicationOperationsTest {
    // ---------------------------------------------------------------- 测试夹具

    private class FakeBackend : ApplicationBackend {
        var current: ApplicationSnapshot = ApplicationSnapshot(
            HostContext("app-1", 1),
            ApplicationState.READY,
            RoomSnapshot(RoomContext("room-1", 1), RoomState.LOBBY, emptyList()),
        )
        var snapshots = 0
            private set
        /** 非 null 时 [snapshot] 抛出，用于验证执行前采样失败的处理。 */
        var snapshotFailure: Exception? = null
        /** 在采样返回前执行，用于构造租约关闭、插件失效或授权撤销与采样交错的窗口。 */
        var snapshotHook: (() -> Unit)? = null
        val executed = ArrayList<ServerAction>()
        var execution: (ServerAction) -> BackendExecution = {
            BackendExecution.Finished(BackendResult(OperationState.COMPLETED))
        }

        override fun snapshot(): ApplicationSnapshot {
            snapshots += 1
            snapshotFailure?.let { throw it }
            snapshotHook?.invoke()
            return current
        }

        override fun execute(action: ServerAction): BackendExecution {
            executed += action
            return execution(action)
        }
    }

    private class MutableClock(private var current: Instant = Instant.parse("2026-01-01T00:00:00Z")) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current
        fun advance(duration: Duration) {
            current = current.plus(duration)
        }
    }

    private class TestPrincipal(
        override val subject: String,
        override val permissions: Set<String>,
    ) : WebPrincipal

    /** 主体在引用存续期间可被宿主修改，用于验证实时授权复查。 */
    private class MutablePrincipal(
        override var subject: String,
        override var permissions: Set<String>,
    ) : WebPrincipal

    private class Harness(
        maxPending: Int = 64,
        maxRecords: Int = 1024,
        retention: Duration = Duration.ofMinutes(10),
        executionTimeout: Duration = Duration.ofSeconds(30),
        startNanos: Long = 0L,
    ) {
        val backend = FakeBackend()
        private val clock = MutableClock()
        private var nanos = startNanos
        val operations = ApplicationOperations(
            backend = backend,
            maxPending = maxPending,
            maxRecords = maxRecords,
            retention = retention,
            executionTimeout = executionTimeout,
            clock = clock,
            nanoTime = { nanos },
        )

        val hostContext: HostContext
            get() = backend.current.context
        val roomContext: RoomContext
            get() = backend.current.room!!.context

        fun advance(duration: Duration) {
            nanos += duration.toNanos()
            clock.advance(duration)
        }

        fun advanceSeconds(seconds: Long) = advance(Duration.ofSeconds(seconds))

        /** 模拟宿主推进 revision 后发布新快照。 */
        fun publishRevision(revision: Long, room: RoomContext? = roomContext) {
            backend.current = ApplicationSnapshot(
                HostContext(backend.current.context.applicationId, revision),
                ApplicationState.READY,
                room?.let { RoomSnapshot(it, RoomState.LOBBY, emptyList()) },
            )
            operations.publish()
        }

        fun access(
            pluginId: String = "plugin-a",
            grants: Set<String> = setOf("server.read", "room.manage"),
            subject: String = "admin",
            permissions: Set<String> = setOf("*"),
            route: WebAccess = WebAccess.Permission("room.manage"),
            requestActive: () -> Boolean = { true },
            authorizationActive: () -> Boolean = { true },
        ): Pair<ApplicationOperationOwner, ServerRequestAccess> {
            val owner = operations.owner(pluginId, grants)
            return owner to owner.request(
                TestPrincipal(subject, permissions),
                route,
                requestActive,
                authorizationActive,
            )
        }

        fun openRoom() = ServerAction.OpenRoom(hostContext)
    }

    private fun accepted(submission: OperationSubmission): OperationId {
        assertTrue(submission is OperationSubmission.Accepted, "预期受理，实际 $submission")
        return (submission as OperationSubmission.Accepted).id
    }

    private fun stateOf(access: ServerRequestAccess, id: OperationId): OperationState {
        val lookup = access.operation(id)
        assertTrue(lookup is OperationLookup.Found, "预期可查询，实际 $lookup")
        return (lookup as OperationLookup.Found).operation.state
    }

    private fun failureOf(access: ServerRequestAccess, id: OperationId): OperationFailure? =
        (access.operation(id) as OperationLookup.Found).operation.failure

    // ---------------------------------------------------------------- 权限与路由

    @Test
    fun `public route cannot borrow administrator permissions`() {
        val harness = Harness()
        val owner = harness.operations.owner("plugin-a", setOf("server.read", "room.manage"))
        val access = owner.request(TestPrincipal("admin", setOf("*")), WebAccess.Public, { true })

        assertThrows(ServerAccessDeniedException::class.java) { access.snapshot() }
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            access.submit("k1", harness.openRoom()),
        )
    }

    @Test
    fun `business permission route has no core capability`() {
        val harness = Harness()
        val owner = harness.operations.owner("plugin-a", setOf("server.read", "room.manage"))
        val access = owner.request(
            TestPrincipal("admin", setOf("*")),
            WebAccess.Permission("example.custom"),
            { true },
        )

        assertThrows(ServerAccessDeniedException::class.java) { access.snapshot() }
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            access.submit("k1", harness.openRoom()),
        )
    }

    @Test
    fun `host grants must intersect route and principal permissions`() {
        val harness = Harness()
        val noGrants = harness.operations.owner("plugin-a", emptySet())
        val denied = noGrants.request(TestPrincipal("admin", setOf("*")), WebAccess.Permission("room.manage"), { true })
        assertThrows(ServerAccessDeniedException::class.java) { denied.snapshot() }
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            denied.submit("k1", harness.openRoom()),
        )

        // 宿主只授予读取：读取成立，管理仍被拒绝。
        val readOnly = harness.operations.owner("plugin-b", setOf("server.read"))
        val reader = readOnly.request(
            TestPrincipal("guest", setOf("server.read")),
            WebAccess.Permission("room.manage"),
            { true },
        )
        assertEquals(harness.operations.snapshot(), reader.snapshot())
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            reader.submit("k1", harness.openRoom()),
        )
    }

    @Test
    fun `server read route grants read only`() {
        val harness = Harness()
        val owner = harness.operations.owner("plugin-a", setOf("server.read"))
        val access = owner.request(
            TestPrincipal("viewer", setOf("server.read")),
            WebAccess.Permission("server.read"),
            { true },
        )

        assertEquals(harness.operations.snapshot(), access.snapshot())
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            access.submit("k1", harness.openRoom()),
        )
    }

    @Test
    fun `room manage route still needs server read grant for reads`() {
        val harness = Harness()
        val manageOnly = harness.operations.owner("plugin-a", setOf("room.manage"))
        val manager = manageOnly.request(TestPrincipal("admin", setOf("*")), WebAccess.Permission("room.manage"), { true })

        assertThrows(ServerAccessDeniedException::class.java) { manager.snapshot() }
        accepted(manager.submit("k1", harness.openRoom()))

        val readOnlyGrant = harness.operations.owner("plugin-b", setOf("server.read"))
        val reader = readOnlyGrant.request(TestPrincipal("admin", setOf("*")), WebAccess.Permission("room.manage"), { true })
        assertEquals(harness.operations.snapshot(), reader.snapshot())
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            reader.submit("k1", harness.openRoom()),
        )
    }

    @Test
    fun `room manage route does not substitute server read for the subject`() {
        val harness = Harness()
        val owner = harness.operations.owner("plugin-a", setOf("server.read", "room.manage"))
        // 路由声明 room.manage 只允许读取，主体自己仍须持有 server.read。
        val operator = owner.request(
            TestPrincipal("operator", setOf("room.manage")),
            WebAccess.Permission("room.manage"),
            { true },
        )
        assertThrows(ServerAccessDeniedException::class.java) { operator.snapshot() }
        accepted(operator.submit("k1", harness.openRoom()))

        // 主体只有 server.read：可读，但没有管理能力。
        val viewer = owner.request(
            TestPrincipal("viewer", setOf("server.read")),
            WebAccess.Permission("room.manage"),
            { true },
        )
        assertEquals(harness.operations.snapshot(), viewer.snapshot())
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            viewer.submit("k2", harness.openRoom()),
        )
    }

    @Test
    fun `plugin server view requires the server read grant`() {
        val harness = Harness()
        val denied = harness.operations.owner("plugin-a", setOf("room.manage"))
        assertThrows(ServerAccessDeniedException::class.java) { denied.server.snapshot() }

        val allowed = harness.operations.owner("plugin-b", setOf("server.read"))
        assertEquals(harness.operations.snapshot(), allowed.server.snapshot())

        // 租约失效后常驻视图也不再放行。
        var enabled = true
        val inactive = harness.operations.owner("plugin-c", setOf("server.read")) { enabled }
        assertEquals(harness.operations.snapshot(), inactive.server.snapshot())
        enabled = false
        assertThrows(ServerAccessDeniedException::class.java) { inactive.server.snapshot() }
    }

    // ---------------------------------------------------------------- 受理与执行

    @Test
    fun `accepted operation runs once and reports the backend result`() {
        val harness = Harness()
        val (_, access) = harness.access()
        val action = harness.openRoom()
        val id = accepted(access.submit("k1", action))

        assertEquals(OperationState.PENDING, stateOf(access, id))
        assertEquals(1, harness.operations.drain())
        assertEquals(listOf(action), harness.backend.executed)

        val done = (access.operation(id) as OperationLookup.Found).operation
        assertEquals(OperationState.COMPLETED, done.state)
        assertNull(done.failure)
        assertEquals(action, done.action)
        assertEquals(0, harness.operations.drain())
        assertEquals(1, harness.backend.executed.size)
    }

    @Test
    fun `backend failure is preserved with its failure kind`() {
        val harness = Harness()
        harness.backend.execution = {
            BackendExecution.Finished(
                BackendResult(OperationState.FAILED, OperationFailure.EXECUTION_FAILED, "引擎拒绝"),
            )
        }
        val (_, access) = harness.access()
        val id = accepted(access.submit("k1", harness.openRoom()))

        assertEquals(1, harness.operations.drain())
        assertEquals(OperationState.FAILED, stateOf(access, id))
        assertEquals(OperationFailure.EXECUTION_FAILED, failureOf(access, id))
    }

    @Test
    fun `backend exception is reported as unknown without retry`() {
        val harness = Harness()
        harness.backend.execution = { throw IllegalStateException("boom") }
        val (_, access) = harness.access()
        val id = accepted(access.submit("k1", harness.openRoom()))

        assertEquals(1, harness.operations.drain())
        assertEquals(OperationState.UNKNOWN, stateOf(access, id))
        assertEquals(OperationFailure.OUTCOME_UNKNOWN, failureOf(access, id))
        assertEquals(0, harness.operations.drain())
        assertEquals(1, harness.backend.executed.size)
    }

    @Test
    fun `pending execution is polled without resubmitting`() {
        val harness = Harness()
        var polls = 0
        val results = ArrayDeque<BackendResult?>()
        harness.backend.execution = {
            BackendExecution.Pending {
                polls += 1
                results.removeFirstOrNull()
            }
        }
        val (_, access) = harness.access()
        val id = accepted(access.submit("k1", harness.openRoom()))

        assertEquals(1, harness.operations.drain())
        assertEquals(OperationState.RUNNING, stateOf(access, id))
        results.addLast(null)
        assertEquals(0, harness.operations.drain())
        results.addLast(null)
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.RUNNING, stateOf(access, id))

        results.addLast(BackendResult(OperationState.COMPLETED))
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.COMPLETED, stateOf(access, id))
        assertEquals(3, polls)
        assertEquals(1, harness.backend.executed.size)
    }

    @Test
    fun `execution timeout marks the operation unknown`() {
        val harness = Harness(executionTimeout = Duration.ofSeconds(30))
        harness.backend.execution = { BackendExecution.Pending { null } }
        val (_, access) = harness.access()
        val id = accepted(access.submit("k1", harness.openRoom()))

        assertEquals(1, harness.operations.drain())
        harness.advanceSeconds(29)
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.RUNNING, stateOf(access, id))

        harness.advanceSeconds(2)
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.UNKNOWN, stateOf(access, id))
        assertEquals(OperationFailure.OUTCOME_UNKNOWN, failureOf(access, id))
        assertEquals(1, harness.backend.executed.size)
    }

    @Test
    fun `drain resamples the host context before every execution`() {
        val harness = Harness()
        val (_, access) = harness.access()
        val action = harness.openRoom()
        val first = accepted(access.submit("k1", action))
        val second = accepted(access.submit("k2", action))
        // 首条操作推进 revision，等价于同一批里 Restart 之后紧跟的 Close。
        harness.backend.execution = {
            harness.backend.current = ApplicationSnapshot(
                HostContext("app-1", 2),
                ApplicationState.READY,
                RoomSnapshot(RoomContext("room-1", 1), RoomState.LOBBY, emptyList()),
            )
            BackendExecution.Finished(BackendResult(OperationState.COMPLETED))
        }

        assertEquals(1, harness.operations.drain())
        assertEquals(1, harness.backend.executed.size)
        assertEquals(OperationState.COMPLETED, stateOf(access, first))
        assertEquals(OperationState.FAILED, stateOf(access, second))
        assertEquals(OperationFailure.STALE_CONTEXT, failureOf(access, second))
        // 执行前采样已发布，缓存里是推进后的 revision。
        assertEquals(2, harness.operations.snapshot().context.revision)
    }

    @Test
    fun `sampling failure rejects the operation without executing`() {
        val harness = Harness()
        val (_, access) = harness.access()
        val id = accepted(access.submit("k1", harness.openRoom()))
        harness.backend.snapshotFailure = IllegalStateException("backend down")

        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.FAILED, stateOf(access, id))
        assertEquals(OperationFailure.UNAVAILABLE, failureOf(access, id))
        assertTrue(harness.backend.executed.isEmpty())
    }

    @Test
    fun `owner close during pre execution snapshot prevents backend execution`() {
        val harness = Harness(maxPending = 1, maxRecords = 1)
        val (owner, access) = harness.access()
        accepted(access.submit("k1", harness.openRoom()))
        harness.backend.snapshotHook = { owner.close() }

        assertEquals(0, harness.operations.drain())
        assertTrue(harness.backend.executed.isEmpty())

        // close 已收敛该租约的全部未终态记录，配额可立即交给新租约。
        val (_, next) = harness.access(pluginId = "plugin-b")
        accepted(next.submit("k1", harness.openRoom()))
    }

    @Test
    fun `authorization revocation during pre execution snapshot prevents backend execution`() {
        val harness = Harness()
        var authorized = true
        val owner = harness.operations.owner("plugin-a", setOf("server.read", "room.manage"))
        val access = owner.request(
            TestPrincipal("admin", setOf("*")),
            WebAccess.Permission("room.manage"),
            { true },
            { authorized },
        )
        val id = accepted(access.submit("k1", harness.openRoom()))
        harness.backend.snapshotHook = { authorized = false }

        assertEquals(0, harness.operations.drain())
        assertTrue(harness.backend.executed.isEmpty())
        // 原引用已随授权撤销失效，用同租约的新请求读取最终结果。
        val observer = owner.request(
            TestPrincipal("admin", setOf("*")),
            WebAccess.Permission("room.manage"),
            { true },
        )
        assertEquals(OperationState.FAILED, stateOf(observer, id))
        assertEquals(OperationFailure.NOT_AUTHORIZED, failureOf(observer, id))
    }

    @Test
    fun `lease invalidation during pre execution snapshot prevents backend execution`() {
        val harness = Harness()
        var enabled = true
        val owner = harness.operations.owner("plugin-a", setOf("server.read", "room.manage")) { enabled }
        val access = owner.request(
            TestPrincipal("admin", setOf("*")),
            WebAccess.Permission("room.manage"),
            { true },
        )
        accepted(access.submit("k1", harness.openRoom()))
        harness.backend.snapshotHook = { enabled = false }

        assertEquals(0, harness.operations.drain())
        assertTrue(harness.backend.executed.isEmpty())
    }

    @Test
    fun `return to lobby deadline includes the requested delay`() {
        val harness = Harness(executionTimeout = Duration.ofSeconds(30))
        harness.backend.execution = { BackendExecution.Pending { null } }
        val (_, access) = harness.access()
        val action = ServerAction.ReturnToLobby(harness.hostContext, harness.roomContext, delaySeconds = 3600)
        val id = accepted(access.submit("k1", action))

        assertEquals(1, harness.operations.drain())
        harness.advanceSeconds(3599)
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.RUNNING, stateOf(access, id))

        harness.advanceSeconds(32)
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.UNKNOWN, stateOf(access, id))
        assertEquals(OperationFailure.OUTCOME_UNKNOWN, failureOf(access, id))
    }

    @Test
    fun `return to lobby delay must stay within one hour`() {
        val harness = Harness()
        val (_, access) = harness.access()

        assertEquals(
            OperationSubmission.Rejected(OperationFailure.INVALID_ARGUMENT),
            access.submit("k1", ServerAction.ReturnToLobby(harness.hostContext, harness.roomContext, 3601)),
        )
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.INVALID_ARGUMENT),
            access.submit("k2", ServerAction.ReturnToLobby(harness.hostContext, harness.roomContext, -1)),
        )
        accepted(access.submit("k3", ServerAction.ReturnToLobby(harness.hostContext, harness.roomContext, 3600)))
    }

    @Test
    fun `return to lobby binds the room context`() {
        val harness = Harness()
        val (_, access) = harness.access()

        assertEquals(
            OperationSubmission.Rejected(OperationFailure.STALE_CONTEXT),
            access.submit(
                "k1",
                ServerAction.ReturnToLobby(harness.hostContext, RoomContext("room-x", 1)),
            ),
        )
    }

    @Test
    fun `request key is validated before acceptance`() {
        val harness = Harness()
        val (_, access) = harness.access()
        val action = harness.openRoom()

        assertEquals(OperationSubmission.Rejected(OperationFailure.INVALID_ARGUMENT), access.submit("", action))
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.INVALID_ARGUMENT),
            access.submit("a".repeat(129), action),
        )
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.INVALID_ARGUMENT),
            access.submit("bad\nkey", action),
        )
        accepted(access.submit("a".repeat(128), action))
    }

    // ---------------------------------------------------------------- 幂等

    @Test
    fun `idempotent replay returns the original id before context checks`() {
        val harness = Harness()
        val (_, access) = harness.access()
        val action = harness.openRoom()
        val first = accepted(access.submit("k1", action))

        harness.publishRevision(2)
        assertEquals(OperationSubmission.Accepted(first), access.submit("k1", action))
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.KEY_CONFLICT),
            access.submit("k1", ServerAction.CloseRoom(action.expectedHost)),
        )
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.STALE_CONTEXT),
            access.submit("k2", action),
        )
    }

    @Test
    fun `idempotency is isolated between subjects`() {
        val harness = Harness()
        val (owner, admin) = harness.access(subject = "admin")
        val guest = owner.request(TestPrincipal("guest", setOf("*")), WebAccess.Permission("room.manage"), { true })
        val action = harness.openRoom()

        val adminId = accepted(admin.submit("k1", action))
        val guestId = accepted(guest.submit("k1", action))
        assertNotEquals(adminId, guestId)
        assertEquals(OperationLookup.Denied, guest.operation(adminId))
        assertEquals(OperationLookup.Denied, admin.operation(guestId))
    }

    @Test
    fun `expired terminal records release their idempotency key`() {
        val harness = Harness(retention = Duration.ofMinutes(10))
        val (_, access) = harness.access()
        val action = harness.openRoom()
        val first = accepted(access.submit("k1", action))
        assertEquals(1, harness.operations.drain())

        harness.advance(Duration.ofMinutes(10).plusSeconds(1))
        // 提交会先淘汰过期终态记录，随后同一 key 可以建立新操作。
        val second = accepted(access.submit("k1", action))
        assertNotEquals(first, second)
        assertEquals(OperationLookup.Missing, access.operation(first))
    }

    // ---------------------------------------------------------------- 租约

    @Test
    fun `closing an owner revokes reads and submissions`() {
        val harness = Harness(maxPending = 1, maxRecords = 1)
        val (owner, access) = harness.access()
        val action = harness.openRoom()
        val id = accepted(access.submit("k1", action))

        owner.close()
        assertFalse(owner.isActive)
        // 关闭后的旧引用不能再读新状态，也不能再提交。
        assertThrows(ServerAccessDeniedException::class.java) { access.snapshot() }
        assertThrows(ServerAccessDeniedException::class.java) { owner.server.snapshot() }
        assertEquals(OperationLookup.Denied, access.operation(id))
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.OWNER_CLOSED),
            access.submit("k2", action),
        )
        assertEquals(0, harness.operations.drain())
        assertTrue(harness.backend.executed.isEmpty())
        // 未终态记录已收敛为终态，因此新租约可以继续使用全部配额。
        val (_, next) = harness.access(pluginId = "plugin-b")
        accepted(next.submit("k1", action))
    }

    @Test
    fun `closing an owner finalizes running and queued operations`() {
        val harness = Harness(maxPending = 2, maxRecords = 2)
        harness.backend.execution = { BackendExecution.Pending { null } }
        val (owner, access) = harness.access()
        val running = accepted(access.submit("k1", harness.openRoom()))
        val queued = accepted(access.submit("k2", harness.openRoom()))

        assertEquals(1, harness.operations.drain(1))
        assertEquals(OperationState.RUNNING, stateOf(access, running))
        owner.close()

        assertEquals(OperationLookup.Denied, access.operation(running))
        assertEquals(OperationLookup.Denied, access.operation(queued))
        assertThrows(ServerAccessDeniedException::class.java) { access.snapshot() }
        assertEquals(0, harness.operations.drain())
        assertEquals(1, harness.backend.executed.size)
        // 两条记录都已收敛为终态，新租约能占满全部配额。
        val (_, next) = harness.access(pluginId = "plugin-b")
        val action = harness.openRoom()
        accepted(next.submit("k1", action))
        accepted(next.submit("k2", action))
    }

    @Test
    fun `same plugin id restarts with a fresh lease identity`() {
        val harness = Harness()
        val first = harness.operations.owner("plugin-a", setOf("server.read", "room.manage"))
        val firstAccess = first.request(TestPrincipal("admin", setOf("*")), WebAccess.Permission("room.manage"), { true })
        val action = harness.openRoom()
        val firstId = accepted(firstAccess.submit("k1", action))

        assertThrows(IllegalStateException::class.java) {
            harness.operations.owner("plugin-a", setOf("server.read", "room.manage"))
        }

        first.close()
        val second = harness.operations.owner("plugin-a", setOf("server.read", "room.manage"))
        val secondAccess =
            second.request(TestPrincipal("admin", setOf("*")), WebAccess.Permission("room.manage"), { true })

        // 新租约不继承旧租约的幂等记录，也看不到旧租约的操作结果。
        val secondId = accepted(secondAccess.submit("k1", action))
        assertNotEquals(firstId, secondId)
        assertEquals(OperationLookup.Denied, secondAccess.operation(firstId))
        // 旧租约不会复活。
        assertFalse(first.isActive)
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.OWNER_CLOSED),
            firstAccess.submit("k9", action),
        )
    }

    @Test
    fun `inactive lease cancels queued operations before execution`() {
        val harness = Harness(maxPending = 1, maxRecords = 1)
        var enabled = true
        val owner = harness.operations.owner("plugin-a", setOf("server.read", "room.manage")) { enabled }
        val access =
            owner.request(TestPrincipal("admin", setOf("*")), WebAccess.Permission("room.manage"), { true })
        val id = accepted(access.submit("k1", harness.openRoom()))
        assertTrue(owner.isActive)

        enabled = false
        assertFalse(owner.isActive)
        assertEquals(0, harness.operations.drain())
        // 租约失效后旧引用立即失去读取与提交能力。
        assertEquals(OperationLookup.Denied, access.operation(id))
        assertThrows(ServerAccessDeniedException::class.java) { access.snapshot() }
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.OWNER_CLOSED),
            access.submit("k2", harness.openRoom()),
        )
        assertTrue(harness.backend.executed.isEmpty())
        // 未终态记录已收敛，配额释放给其他租约。
        val (_, next) = harness.access(pluginId = "plugin-b")
        accepted(next.submit("k1", harness.openRoom()))
    }

    // ---------------------------------------------------------------- 执行前复查

    @Test
    fun `execution rechecks the host context`() {
        val harness = Harness()
        val (_, access) = harness.access()
        val id = accepted(access.submit("k1", harness.openRoom()))

        harness.publishRevision(2)
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.FAILED, stateOf(access, id))
        assertEquals(OperationFailure.STALE_CONTEXT, failureOf(access, id))
        assertTrue(harness.backend.executed.isEmpty())
    }

    @Test
    fun `execution rechecks authorization`() {
        val harness = Harness()
        var authorized = true
        val (owner, access) = harness.access(authorizationActive = { authorized })
        val id = accepted(access.submit("k1", harness.openRoom()))
        // 同一租约与主体的另一个请求范围引用，用于观察最终结果。
        val reader = owner.request(TestPrincipal("admin", setOf("*")), WebAccess.Permission("room.manage"), { true })

        authorized = false
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.FAILED, stateOf(reader, id))
        assertEquals(OperationFailure.NOT_AUTHORIZED, failureOf(reader, id))
        assertTrue(harness.backend.executed.isEmpty())
        // 原引用已撤销。
        assertEquals(OperationLookup.Denied, access.operation(id))
        assertThrows(ServerAccessDeniedException::class.java) { access.snapshot() }
    }

    @Test
    fun `request activity only constrains new submissions`() {
        val harness = Harness()
        var requestActive = true
        val (owner, access) = harness.access(requestActive = { requestActive })
        val id = accepted(access.submit("k1", harness.openRoom()))
        val reader = owner.request(TestPrincipal("admin", setOf("*")), WebAccess.Permission("room.manage"), { true })

        requestActive = false
        assertEquals(1, harness.operations.drain())
        assertEquals(OperationState.COMPLETED, stateOf(reader, id))
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            access.submit("k2", harness.openRoom()),
        )
        // 请求结束后旧引用不能再读后续状态。
        assertEquals(OperationLookup.Denied, access.operation(id))
        assertThrows(ServerAccessDeniedException::class.java) { access.snapshot() }
    }

    // ---------------------------------------------------------------- 容量与保留

    @Test
    fun `non terminal operations are bounded by maxPending`() {
        val harness = Harness(maxPending = 2, maxRecords = 2)
        val (_, access) = harness.access()
        val first = accepted(access.submit("k1", harness.openRoom()))
        val second = accepted(access.submit("k2", harness.openRoom()))

        assertEquals(
            OperationSubmission.Rejected(OperationFailure.QUEUE_FULL),
            access.submit("k3", harness.openRoom()),
        )
        // 未终态记录绝不静默淘汰。
        assertEquals(OperationState.PENDING, stateOf(access, first))
        assertEquals(OperationState.PENDING, stateOf(access, second))
    }

    @Test
    fun `record capacity evicts only the oldest terminal record`() {
        val harness = Harness(maxPending = 2, maxRecords = 2)
        val (_, access) = harness.access()
        val action = harness.openRoom()
        val first = accepted(access.submit("k1", action))
        val second = accepted(access.submit("k2", action))
        assertEquals(2, harness.operations.drain())

        val third = accepted(access.submit("k3", action))
        assertEquals(OperationLookup.Missing, access.operation(first))
        assertEquals(OperationState.COMPLETED, stateOf(access, second))
        assertEquals(OperationState.PENDING, stateOf(access, third))
    }

    @Test
    fun `record capacity frees the idempotency key of the evicted operation`() {
        val harness = Harness(maxPending = 2, maxRecords = 2)
        val (_, access) = harness.access()
        val action = harness.openRoom()
        val first = accepted(access.submit("k1", action))
        accepted(access.submit("k2", action))
        assertEquals(2, harness.operations.drain())

        // 容量满时淘汰最老终态记录，并释放它的幂等键。
        val third = accepted(access.submit("k3", action))
        assertEquals(OperationLookup.Missing, access.operation(first))
        val reused = accepted(access.submit("k1", action))
        assertNotEquals(first, reused)
        // 未被淘汰的记录仍复用原编号。
        assertEquals(OperationSubmission.Accepted(third), access.submit("k3", action))
    }

    @Test
    fun `pending operations keep their idempotency entries under capacity pressure`() {
        val harness = Harness(maxPending = 2, maxRecords = 2)
        val (_, access) = harness.access()
        val action = harness.openRoom()
        val first = accepted(access.submit("k1", action))
        val second = accepted(access.submit("k2", action))

        assertEquals(
            OperationSubmission.Rejected(OperationFailure.QUEUE_FULL),
            access.submit("k3", action),
        )
        // 未终态记录不会被静默淘汰，幂等仍然命中。
        assertEquals(OperationSubmission.Accepted(first), access.submit("k1", action))
        assertEquals(OperationSubmission.Accepted(second), access.submit("k2", action))
        assertEquals(OperationState.PENDING, stateOf(access, first))
    }

    @Test
    fun `timeout comparison survives nanoTime wraparound`() {
        // 从回绕前 1 秒开始，推进 5 秒后 nanoTime 变为负数。
        val harness = Harness(
            startNanos = Long.MAX_VALUE - 1_000_000_000L,
            executionTimeout = Duration.ofSeconds(30),
        )
        harness.backend.execution = { BackendExecution.Pending { null } }
        val (_, access) = harness.access()
        val id = accepted(access.submit("k1", harness.openRoom()))

        assertEquals(1, harness.operations.drain())
        harness.advanceSeconds(5)
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.RUNNING, stateOf(access, id))

        harness.advanceSeconds(26)
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.UNKNOWN, stateOf(access, id))
        assertEquals(OperationFailure.OUTCOME_UNKNOWN, failureOf(access, id))
    }

    @Test
    fun `extreme durations saturate instead of overflowing`() {
        val harness = Harness(
            retention = Duration.ofSeconds(Long.MAX_VALUE),
            executionTimeout = Duration.ofSeconds(Long.MAX_VALUE),
        )
        harness.backend.execution = { BackendExecution.Pending { null } }
        val (_, access) = harness.access()
        val id = accepted(access.submit("k1", harness.openRoom()))

        assertEquals(1, harness.operations.drain())
        harness.advance(Duration.ofDays(3650))
        assertEquals(0, harness.operations.drain())
        assertEquals(OperationState.RUNNING, stateOf(access, id))
    }

    // ---------------------------------------------------------------- 查询

    @Test
    fun `lookup requires read capability and matching identity`() {
        val harness = Harness()
        val (owner, admin) = harness.access()
        val id = accepted(admin.submit("k1", harness.openRoom()))

        val publicAccess = owner.request(TestPrincipal("admin", setOf("*")), WebAccess.Public, { true })
        assertEquals(OperationLookup.Denied, publicAccess.operation(id))
        assertEquals(OperationLookup.Missing, admin.operation(OperationId("other-app", id.sequence)))
        assertEquals(OperationLookup.Missing, admin.operation(OperationId(id.applicationId, 9999)))
    }

    // ---------------------------------------------------------------- 线程模型

    @Test
    fun `snapshot never touches the backend`() {
        val harness = Harness()
        val afterConstruction = harness.backend.snapshots

        harness.operations.snapshot()
        harness.operations.snapshot()
        assertEquals(afterConstruction, harness.backend.snapshots)

        harness.operations.publish()
        assertEquals(afterConstruction + 1, harness.backend.snapshots)
    }

    @Test
    fun `publish and drain reject foreign threads`() {
        val harness = Harness()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val publish = pool.submit(Callable {
                try {
                    harness.operations.publish()
                    null
                } catch (error: IllegalStateException) {
                    error
                }
            })
            val drain = pool.submit(Callable {
                try {
                    harness.operations.drain()
                    null
                } catch (error: IllegalStateException) {
                    error
                }
            })
            assertTrue(publish.get(5, TimeUnit.SECONDS) is IllegalStateException)
            assertTrue(drain.get(5, TimeUnit.SECONDS) is IllegalStateException)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `backend execution does not hold the internal lock`() {
        val harness = Harness()
        val submitted = CountDownLatch(1)
        harness.backend.execution = {
            assertTrue(submitted.await(2, TimeUnit.SECONDS), "后端执行期间内部锁未释放")
            BackendExecution.Finished(BackendResult(OperationState.COMPLETED))
        }
        val (_, access) = harness.access()
        accepted(access.submit("k1", harness.openRoom()))

        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit {
                access.submit("k2", harness.openRoom())
                submitted.countDown()
            }
            assertTrue(harness.operations.drain() >= 1)
            future.get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `concurrent submissions keep one operation per key`() {
        val harness = Harness(maxPending = 256, maxRecords = 256)
        val (_, access) = harness.access()
        val action = harness.openRoom()
        val threads = 8
        val perThread = 10
        val ids = ConcurrentHashMap.newKeySet<OperationId>()
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until threads).map { thread ->
                pool.submit {
                    start.await()
                    repeat(perThread) { index ->
                        val submission = access.submit("k-${thread * perThread + index}", action)
                        if (submission is OperationSubmission.Accepted) ids.add(submission.id)
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(threads * perThread, ids.size)
    }

    @Test
    fun `concurrent submissions of the same key share one operation`() {
        val harness = Harness(maxPending = 64, maxRecords = 64)
        val (_, access) = harness.access()
        val action = harness.openRoom()
        val ids = ConcurrentHashMap.newKeySet<OperationId>()
        val acceptedCount = AtomicInteger()
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until 8).map {
                pool.submit {
                    start.await()
                    val submission = access.submit("shared", action)
                    if (submission is OperationSubmission.Accepted) {
                        acceptedCount.incrementAndGet()
                        ids.add(submission.id)
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        // 8 个并发请求全部得到受理，但只产生一个操作编号。
        assertEquals(8, acceptedCount.get())
        assertEquals(1, ids.size)
        val id = ids.single()
        // 只执行一次，重复 drain 不重发。
        assertEquals(1, harness.operations.drain())
        assertEquals(0, harness.operations.drain())
        assertEquals(1, harness.backend.executed.size)
        // 完成后的重放仍返回原编号。
        assertEquals(OperationSubmission.Accepted(id), access.submit("shared", action))
    }

    /**
     * 复现“外层检查通过 → owner.close 先完成清理 → submit 再拿锁”的窗口。
     *
     * 授权回调在锁外调用，正好用来在入口检查之后关闭租约；若锁内只检查全局关闭，
     * 这里会受理一条归属已删除租约的 pending，并占住容量直到 drain。
     */
    @Test
    fun `submission racing an owner close never accepts after revocation`() {
        val harness = Harness(maxPending = 1, maxRecords = 1)
        var closeOnCheck = false
        var closedByCallback = false
        val owner = harness.operations.owner("plugin-a", setOf("server.read", "room.manage"))
        val access = owner.request(
            TestPrincipal("admin", setOf("*")),
            WebAccess.Permission("room.manage"),
            { true },
            {
                if (closeOnCheck && !closedByCallback) {
                    closedByCallback = true
                    owner.close()
                }
                true
            },
        )
        closeOnCheck = true

        assertEquals(
            OperationSubmission.Rejected(OperationFailure.OWNER_CLOSED),
            access.submit("k1", harness.openRoom()),
        )
        assertEquals(0, harness.operations.drain())
        assertTrue(harness.backend.executed.isEmpty())
        // 没有留下幽灵记录：新租约立刻能用满全部容量。
        val (_, next) = harness.access(pluginId = "plugin-b")
        accepted(next.submit("k1", harness.openRoom()))
    }

    @Test
    fun `concurrent submissions racing owner close leave no runnable work`() {
        val harness = Harness(maxPending = 256, maxRecords = 256)
        val (owner, access) = harness.access()
        val action = harness.openRoom()
        // 先放几条确定在撤销前入队的操作，保证并发场景非平凡。
        val queued = (0 until 4).map { accepted(access.submit("pre-$it", action)) }
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until 4).map { thread ->
                pool.submit {
                    start.await()
                    repeat(50) { index ->
                        access.submit("k-$thread-$index", action)
                    }
                }
            }
            start.countDown()
            owner.close()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        // 撤销后不允许再有可执行工作：已入队的被收敛，后到的被拒绝。
        assertEquals(0, harness.operations.drain())
        assertTrue(harness.backend.executed.isEmpty())
        assertTrue(queued.isNotEmpty())
        assertEquals(OperationLookup.Denied, access.operation(queued.first()))
    }

    // ---------------------------------------------------------------- 全局关闭

    @Test
    fun `global close rejects submissions and revokes reads`() {
        val harness = Harness()
        harness.backend.execution = { BackendExecution.Pending { null } }
        val (_, access) = harness.access()
        val running = accepted(access.submit("k1", harness.openRoom()))
        val queued = accepted(access.submit("k2", harness.openRoom()))
        assertEquals(1, harness.operations.drain(1))

        harness.operations.close()
        assertThrows(ServerAccessDeniedException::class.java) { access.snapshot() }
        assertEquals(OperationLookup.Denied, access.operation(running))
        assertEquals(OperationLookup.Denied, access.operation(queued))
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.OWNER_CLOSED),
            access.submit("k3", harness.openRoom()),
        )
        assertEquals(0, harness.operations.drain())
        assertEquals(1, harness.backend.executed.size)
        assertThrows(IllegalStateException::class.java) {
            harness.operations.owner("plugin-b", setOf("server.read"))
        }
    }

    @Test
    fun `submission rechecks authorization before accepting`() {
        val harness = Harness()
        var authorized = true
        val (_, access) = harness.access(authorizationActive = { authorized })
        authorized = false

        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            access.submit("k1", harness.openRoom()),
        )
        assertEquals(0, harness.operations.drain())
        assertTrue(harness.backend.executed.isEmpty())
    }

    @Test
    fun `request scoped reads follow live identity and permissions`() {
        val harness = Harness()
        val principal = MutablePrincipal("admin", setOf("*"))
        val owner = harness.operations.owner("plugin-a", setOf("server.read", "room.manage"))
        val access = owner.request(principal, WebAccess.Permission("room.manage"), { true })
        val id = accepted(access.submit("k1", harness.openRoom()))
        assertEquals(OperationState.PENDING, stateOf(access, id))

        // 主体权限被撤销：读取、查询和提交都立即失效。
        principal.permissions = emptySet()
        assertEquals(OperationLookup.Denied, access.operation(id))
        assertThrows(ServerAccessDeniedException::class.java) { access.snapshot() }
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            access.submit("k2", harness.openRoom()),
        )

        // 主体身份变化同样按撤销处理。
        principal.permissions = setOf("*")
        principal.subject = "someone-else"
        assertEquals(OperationLookup.Denied, access.operation(id))
        assertThrows(ServerAccessDeniedException::class.java) { access.snapshot() }
        assertEquals(
            OperationSubmission.Rejected(OperationFailure.NOT_AUTHORIZED),
            access.submit("k3", harness.openRoom()),
        )
    }
}
