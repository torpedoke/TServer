package tserver.launcher.entry

import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.str
import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.AuthenticatedAccount
import tserver.api.room.RoomEntryRouteState
import tserver.room.*
import java.time.Duration
import java.util.concurrent.CompletableFuture

class AuthenticatedEntryTransferTest {
    private val server = ServerRef(ClusterId("transfer"), ServerId("server"))
    private val entry = RoomRef(server, RoomInstanceId("entry"))
    private val connection = ConnectionRef(entry, ConnectionId("client"))
    private val pool = PoolId("games")
    private fun room(id: String) = RoomRef(server, RoomInstanceId(id))
    private fun reject(failure: RoomFailure) = RoomEntryRouteState.Rejected(failure)
    private fun probe(kind: String) = RoomWire.ok(RoomWire.obj("kind" to kind))
    private fun ticket(value: String = "ticket") = RoomWire.ok(RoomWire.obj("ticket" to value))

    private inner class Target(id: String) : AuthenticatedRouteTarget {
        override var room = this@AuthenticatedEntryTransferTest.room(id)
        override val endpoint = RedirectEndpoint("127.0.0.1", 5123)
        var ready = true
        var onRequest: ((String) -> Unit)? = null
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val replies = mutableListOf<CompletableFuture<JsonObject>>()
        override fun available() = ready
        override fun request(operation: String, body: JsonObject): CompletableFuture<JsonObject> {
            calls += operation to body.deepCopy()
            val future = CompletableFuture<JsonObject>().also { replies += it }
            onRequest?.invoke(operation)
            return future
        }
        fun reply(value: JsonObject) { replies.last().complete(value) }
        fun count(operation: String) = calls.count { it.first == operation }
    }
    private inner class Fixture {
        val first = Target("first")
        val second = Target("second")
        var candidates: List<AuthenticatedRouteTarget> = listOf(first, second)
        var account: AuthenticatedAccount? = AuthenticatedAccount("account", "external-oidc", "opaque-subject")
        var identity: ConnectionIdentity? = ConnectionIdentity("display-name", "fingerprint")
        var live = true
        var transportReady = true
        var now = 0L
        var redirectResult: RedirectSubmission = RedirectSubmission.Submitted
        var onRedirect: (() -> Unit)? = null
        val redirects = mutableListOf<RedirectEndpoint>()
        val source = object : ConnectionTransport {
            override val capabilities = setOf(RoomCapability.REDIRECT)
            override fun connection(ref: ConnectionRef): ConnectionState? =
                if (live && ref == connection) ConnectionState(ref, RoomRole.ENTRY, null) else null
            override fun redirect(ref: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission {
                assertEquals(connection, ref)
                redirects += endpoint
                onRedirect?.invoke()
                return redirectResult
            }
        }
        val router = AuthenticatedEntryTransfer(entry, { requested ->
            assertEquals(pool, requested)
            candidates
        }, { account }, { identity }, { if (transportReady) source else null }, { now })
        fun route() = router.route(connection, pool)
        fun state() = router.state(connection)
        fun seconds(value: Long) { now = Duration.ofSeconds(value).toNanos() }
        fun selectFirst() {
            assertEquals(RoomEntryRouteState.InFlight, route())
            first.reply(probe("NEW")); second.reply(RoomWire.reject(RoomFailure.FULL))
            assertEquals(RoomEntryRouteState.InFlight, state())
            assertEquals(1, first.count("auth-ticket"))
        }
    }

    @Test fun `multi room waits for all probes and prefers unique original match`() {
        val f = Fixture()
        assertEquals(RoomEntryRouteState.Idle, f.state())
        assertEquals(RoomEntryRouteState.InFlight, f.route())
        f.first.reply(probe("NEW"))
        repeat(5) { assertEquals(RoomEntryRouteState.InFlight, f.route()) }
        assertEquals(0, f.first.count("auth-ticket"))
        f.second.reply(probe("RECONNECT"))
        assertEquals(RoomEntryRouteState.InFlight, f.state())
        assertEquals(0, f.first.count("auth-ticket"))
        assertEquals(1, f.second.count("auth-ticket"))
        val body = f.second.calls.last().second
        assertEquals("account", body.str("accountId"))
        assertEquals("external-oidc", body.str("provider"))
        assertEquals("opaque-subject", body.str("subject"))
        assertEquals("display-name", body.str("name"))
        assertEquals("fingerprint", body.str("fingerprint"))
        assertEquals(f.second.calls.first().second, body)
        f.second.reply(ticket("reconnect-ticket"))
        assertEquals(RoomEntryRouteState.Redirected, f.state())
        repeat(5) { assertEquals(RoomEntryRouteState.Redirected, f.route()) }
        assertEquals("reconnect-ticket", f.redirects.single().query)
        assertEquals(1, f.second.count("auth-ticket"))
    }

    @Test fun boundOriginalNeverFallsBackToAnotherLobby() {
        for (other in listOf("NEW", "RECONNECT")) {
            val f = Fixture(); f.route()
            f.first.reply(probe(other)); f.second.reply(probe("BOUND"))
            repeat(3) { assertEquals(reject(RoomFailure.NOT_AUTHORIZED), f.route()) }
            assertEquals(0, f.first.count("auth-ticket") + f.second.count("auth-ticket"))
            assertTrue(f.redirects.isEmpty())
        }
    }

    @Test fun `multiple reconnects are explicit conflict without tickets`() {
        val f = Fixture(); f.route()
        f.first.reply(probe("RECONNECT")); f.second.reply(probe("RECONNECT"))
        repeat(5) { assertEquals(reject(RoomFailure.KEY_CONFLICT), f.route()) }
        assertTrue(f.redirects.isEmpty())
        assertEquals(0, f.first.count("auth-ticket") + f.second.count("auth-ticket"))
    }

    @Test fun `unknown malformed and failed probes never fall back or replay`() {
        for (reply in listOf(RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN), RoomWire.obj("status" to "unexpected"),
            RoomWire.ok(RoomWire.obj("kind" to "unexpected")), RoomWire.ok())) {
            val f = Fixture(); f.route(); f.first.reply(probe("NEW")); f.second.reply(reply)
            repeat(5) { assertEquals(RoomEntryRouteState.Unknown, f.route()) }
            assertEquals(1, f.second.count("auth-probe"))
            assertEquals(0, f.first.count("auth-ticket"))
        }
        val f = Fixture(); f.route(); f.first.reply(probe("NEW"))
        f.second.replies.single().completeExceptionally(IllegalStateException("rpc"))
        assertEquals(RoomEntryRouteState.Unknown, f.state())
        assertTrue(f.redirects.isEmpty())
    }

    @Test fun `unfinished probes expire unknown and late replies are inert`() {
        val f = Fixture(); f.route(); f.first.reply(probe("NEW")); f.seconds(30)
        assertEquals(RoomEntryRouteState.Unknown, f.state())
        f.second.reply(probe("RECONNECT"))
        repeat(5) { assertEquals(RoomEntryRouteState.Unknown, f.route()) }
        assertTrue(f.redirects.isEmpty())
        assertEquals(0, f.second.count("auth-ticket"))
    }

    @Test fun `unknown and unfinished ticket issuance never replay`() {
        for (mode in 0..3) {
            val f = Fixture(); f.selectFirst()
            when (mode) {
                0 -> f.first.reply(RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN))
                1 -> f.first.replies.last().completeExceptionally(IllegalStateException("rpc"))
                2 -> f.first.reply(RoomWire.ok(RoomWire.obj("ticket" to "invalid/ticket")))
                else -> f.seconds(30)
            }
            assertEquals(RoomEntryRouteState.Unknown, f.state())
            f.first.reply(ticket("late")); f.seconds(100)
            repeat(5) { assertEquals(RoomEntryRouteState.Unknown, f.route()) }
            assertEquals(1, f.first.count("auth-ticket"))
            assertEquals(0, f.second.count("auth-ticket"))
            assertTrue(f.redirects.isEmpty())
        }
    }

    @Test fun `definitely unsent ticket is reused and uses two expiry bounds`() {
        val f = Fixture(); f.selectFirst(); f.transportReady = false
        f.first.reply(ticket("old"))
        assertEquals(reject(RoomFailure.NOT_READY), f.state())
        f.seconds(28); f.transportReady = true
        f.redirectResult = RedirectSubmission.Rejected(RoomFailure.NOT_READY)
        assertEquals(reject(RoomFailure.NOT_READY), f.route())
        assertEquals("old", f.redirects.single().query)
        f.seconds(29); f.redirectResult = RedirectSubmission.Submitted
        repeat(5) { assertEquals(reject(RoomFailure.NOT_READY), f.route()) }
        assertEquals(1, f.first.count("auth-ticket"))
        assertEquals(1, f.redirects.size)
        f.seconds(30)
        assertEquals(RoomEntryRouteState.InFlight, f.route())
        assertEquals(2, f.first.count("auth-ticket"))
        f.first.reply(ticket("new"))
        assertEquals(RoomEntryRouteState.Redirected, f.state())
        assertEquals(listOf("old", "new"), f.redirects.map { it.query })
    }

    @Test fun `delayed observation cannot send old ticket or renew before observation plus ttl`() {
        val f = Fixture(); f.selectFirst(); f.seconds(40); f.first.reply(ticket("old"))
        assertEquals(reject(RoomFailure.NOT_READY), f.state())
        assertTrue(f.redirects.isEmpty())
        f.seconds(70); f.now--
        assertEquals(reject(RoomFailure.NOT_READY), f.route())
        assertEquals(1, f.first.count("auth-ticket"))
        f.now++
        assertEquals(RoomEntryRouteState.InFlight, f.route())
        f.first.reply(ticket("new"))
        assertEquals(RoomEntryRouteState.Redirected, f.state())
        assertEquals("new", f.redirects.single().query)
    }

    @Test fun `unknown redirect and thrown request or transport never replay`() {
        for (mode in 0..3) {
            val f = Fixture()
            if (mode == 3) f.first.onRequest = { if (it == "auth-ticket") error("after issuance") }
            f.route(); f.first.reply(probe("NEW")); f.second.reply(RoomWire.reject(RoomFailure.FULL))
            if (mode == 3) assertEquals(RoomEntryRouteState.Unknown, f.state()) else {
                assertEquals(RoomEntryRouteState.InFlight, f.state())
                if (mode == 0) f.redirectResult = RedirectSubmission.Unknown
                if (mode == 1) f.redirectResult = RedirectSubmission.Rejected(RoomFailure.OUTCOME_UNKNOWN)
                if (mode == 2) f.onRedirect = { error("after submission") }
                f.first.reply(ticket())
                assertEquals(RoomEntryRouteState.Unknown, f.state())
            }
            repeat(5) { assertEquals(RoomEntryRouteState.Unknown, f.route()) }
            assertEquals(1, f.first.count("auth-ticket"))
            assertTrue(f.redirects.size <= 1)
        }
    }

    @Test fun `removed replaced or changed room target is stale never another lobby`() {
        for (mode in 0..2) {
            val f = Fixture(); f.selectFirst()
            when (mode) {
                0 -> f.candidates = listOf(f.second)
                1 -> f.candidates = listOf(Target("first"), f.second)
                else -> f.first.room = room("new-generation")
            }
            f.first.reply(ticket())
            repeat(5) { assertEquals(reject(RoomFailure.STALE_ROOM), f.route()) }
            assertTrue(f.redirects.isEmpty())
            assertEquals(0, f.second.count("auth-ticket"))
        }
    }

    @Test fun `temporarily unavailable selected target waits and reuses exact ticket`() {
        val f = Fixture(); f.selectFirst(); f.first.ready = false; f.first.reply(ticket())
        assertEquals(reject(RoomFailure.NOT_READY), f.state())
        f.candidates = listOf(f.second, f.first)
        repeat(5) { assertEquals(reject(RoomFailure.NOT_READY), f.route()) }
        f.first.ready = true
        assertEquals(RoomEntryRouteState.Redirected, f.route())
        assertEquals(1, f.first.count("auth-ticket"))
        assertEquals(0, f.second.count("auth-ticket"))
    }

    @Test fun `identity provider subject account and connection changes invalidate pending tickets`() {
        for (mode in 0..6) {
            val f = Fixture(); f.selectFirst()
            when (mode) {
                0 -> f.account = f.account!!.copy(provider = "another-provider")
                1 -> f.account = f.account!!.copy(subject = "another-subject")
                2 -> f.account = f.account!!.copy(accountId = "another-account")
                3 -> f.account = null
                4 -> f.identity = f.identity!!.copy(name = "renamed")
                5 -> f.identity = f.identity!!.copy(clientFingerprint = "changed")
                else -> f.live = false
            }
            f.first.reply(ticket())
            val reason = if (mode < 4) RoomFailure.NOT_AUTHORIZED else RoomFailure.STALE_CONNECTION
            repeat(5) { assertEquals(reject(reason), f.route()) }
            assertTrue(f.redirects.isEmpty())
        }
    }

    @Test fun `forget discards late replies and reentrant forget never redirects`() {
        val f = Fixture(); f.selectFirst(); f.router.forget(connection); f.first.reply(ticket())
        assertEquals(RoomEntryRouteState.Idle, f.state())
        assertTrue(f.redirects.isEmpty())
        val g = Fixture()
        g.first.onRequest = { if (it == "auth-ticket") g.router.forget(connection) }
        g.route(); g.first.reply(probe("NEW")); g.second.reply(RoomWire.reject(RoomFailure.FULL)); g.state()
        g.first.reply(ticket())
        assertEquals(RoomEntryRouteState.Idle, g.state())
        assertTrue(g.redirects.isEmpty())
    }

    @Test fun `request and redirect reentrancy cannot duplicate work`() {
        val f = Fixture()
        f.first.onRequest = {
            assertEquals(RoomEntryRouteState.InFlight, f.route())
            assertEquals(RoomEntryRouteState.InFlight, f.state())
        }
        f.selectFirst()
        f.onRedirect = {
            assertEquals(RoomEntryRouteState.InFlight, f.route())
            assertEquals(RoomEntryRouteState.InFlight, f.state())
        }
        f.first.reply(ticket())
        assertEquals(RoomEntryRouteState.Redirected, f.state())
        assertEquals(1, f.first.count("auth-probe"))
        assertEquals(1, f.first.count("auth-ticket"))
        assertEquals(1, f.redirects.size)
    }

    @Test fun `candidate cap refuses truncation and old entry ref is rejected`() {
        val f = Fixture(); f.candidates = (0..64).map { Target("game-" + it) }
        assertEquals(reject(RoomFailure.LIMIT_REACHED), f.route())
        assertTrue(f.candidates.all { (it as Target).calls.isEmpty() })
        assertEquals(reject(RoomFailure.STALE_ROOM),
            f.router.route(ConnectionRef(room("old-entry"), connection.id), pool))
    }

    @Test fun `pool cannot change and definite ticket rejection retries only pinned target`() {
        val f = Fixture(); f.selectFirst(); f.first.reply(RoomWire.reject(RoomFailure.FULL))
        assertEquals(reject(RoomFailure.FULL), f.state())
        assertEquals(reject(RoomFailure.INVALID_ARGUMENT), f.router.route(connection, PoolId("other")))
        f.candidates = listOf(f.second, f.first)
        assertEquals(RoomEntryRouteState.InFlight, f.route())
        assertEquals(2, f.first.count("auth-ticket"))
        assertEquals(0, f.second.count("auth-ticket"))
    }

    @Test fun `close revokes pending probes tickets and reusable unsent credentials`() {
        for (mode in 0..2) {
            val f = Fixture()
            if (mode == 0) f.route() else f.selectFirst()
            if (mode == 2) {
                f.transportReady = false
                f.first.reply(ticket())
                assertEquals(reject(RoomFailure.NOT_READY), f.state())
            }
            f.router.close(); f.router.close()
            f.first.reply(if (mode == 0) probe("NEW") else ticket("late"))
            f.second.reply(probe("RECONNECT"))
            f.transportReady = true
            repeat(5) {
                assertEquals(reject(RoomFailure.UNAVAILABLE), f.route())
                assertEquals(reject(RoomFailure.UNAVAILABLE), f.state())
            }
            assertTrue(f.redirects.isEmpty())
        }
    }

    @Test fun `reentrant close during request or redirect fails closed without replay`() {
        for (mode in 0..2) {
            val f = Fixture()
            f.first.onRequest = { op ->
                if (mode == 0 || mode == 1 && op == "auth-ticket") {
                    f.router.close()
                    assertEquals(reject(RoomFailure.UNAVAILABLE), f.route())
                }
            }
            if (mode == 0) assertEquals(reject(RoomFailure.UNAVAILABLE), f.route()) else {
                if (mode == 1) {
                    f.route(); f.first.reply(probe("NEW")); f.second.reply(RoomWire.reject(RoomFailure.FULL))
                    assertEquals(reject(RoomFailure.UNAVAILABLE), f.state())
                } else f.selectFirst()
                if (mode == 2) f.onRedirect = { f.router.close() }
                f.first.reply(ticket())
                assertEquals(reject(RoomFailure.UNAVAILABLE), f.state())
            }
            assertEquals(reject(RoomFailure.UNAVAILABLE), f.route())
            assertEquals(if (mode == 2) 1 else 0, f.redirects.size)
        }
    }

    @Test fun `close during initial metadata lookup cannot publish a new route`() {
        lateinit var router: AuthenticatedEntryTransfer
        val f = Fixture()
        router = AuthenticatedEntryTransfer(entry, { f.candidates }, { f.account }, {
            router.close()
            f.identity
        }, { f.source }, { 0L })
        assertEquals(reject(RoomFailure.UNAVAILABLE), router.route(connection, pool))
        assertEquals(reject(RoomFailure.UNAVAILABLE), router.state(connection))
        assertTrue(f.first.calls.isEmpty())
    }

    @Test fun `unready probe is not evidence of absence and may safely be probed again`() {
        val f = Fixture(); f.route(); f.first.reply(probe("NEW"))
        f.second.reply(RoomWire.reject(RoomFailure.NOT_READY))
        assertEquals(reject(RoomFailure.NOT_READY), f.state())
        assertEquals(0, f.first.count("auth-ticket"))
        assertEquals(RoomEntryRouteState.InFlight, f.route())
        f.first.reply(probe("NEW")); f.second.reply(probe("RECONNECT"))
        assertEquals(RoomEntryRouteState.InFlight, f.state())
        assertEquals(1, f.second.count("auth-ticket"))
    }

    @Test fun `explicit stale room probe never falls back to another new lobby`() {
        val f = Fixture(); f.route(); f.first.reply(probe("NEW"))
        f.second.reply(RoomWire.reject(RoomFailure.STALE_ROOM))
        assertEquals(reject(RoomFailure.STALE_ROOM), f.state())
        assertEquals(0, f.first.count("auth-ticket"))
    }

    @Test fun `route ledger is bounded and forget releases its slot`() {
        val f = Fixture()
        for (i in 0 until 1024) {
            assertEquals(reject(RoomFailure.STALE_CONNECTION),
                f.router.route(ConnectionRef(entry, ConnectionId("client-" + i)), pool))
        }
        assertEquals(reject(RoomFailure.LIMIT_REACHED), f.route())
        f.router.forget(ConnectionRef(entry, ConnectionId("client-0")))
        assertEquals(RoomEntryRouteState.InFlight, f.route())
    }

    @Test fun `published redirect state is invalidated by account revocation`() {
        val f = Fixture(); f.selectFirst(); f.first.reply(ticket())
        assertEquals(RoomEntryRouteState.Redirected, f.state())
        f.account = null
        assertEquals(reject(RoomFailure.NOT_AUTHORIZED), f.state())
        assertEquals(1, f.redirects.size)
    }

    @Test fun `new pool member during probes cannot be silently omitted`() {
        val f = Fixture(); f.route()
        f.first.reply(probe("NEW")); f.second.reply(RoomWire.reject(RoomFailure.FULL))
        f.candidates = listOf(f.first, f.second, Target("discovered-original"))
        assertEquals(reject(RoomFailure.STALE_ROOM), f.state())
        assertEquals(0, f.first.count("auth-ticket"))
        assertTrue(f.redirects.isEmpty())
    }
}
