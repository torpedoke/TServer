package tserver.launcher.entry

import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.str
import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.AuthenticatedAccount
import tserver.api.room.*
import tserver.game.*
import tserver.room.*
import tserver.runtime.room.*
import tserver.runtime.room.entry.EntryAuthenticationSessions
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Real Entry TCP plus generic host session/transfer/admission; credential storage is tested by its independent provider. */
class AuthenticatedEntryIntegrationTest {
    private val server = ServerRef(ClusterId("entry-integration"), ServerId("server"))
    private val entry = RoomRef(server, RoomInstanceId("entry"))
    private val game = RoomRef(server, RoomInstanceId("game"))
    private val principal = AuthenticatedAccount("account-one", "fixture.oidc", "opaque-subject-not-a-name")
    private val gamePrincipal get() = AuthenticatedPlayerAccount(principal.accountId, principal.provider, principal.subject)
    private val generation = MatchGeneration(1)
    private val pool = PoolId("games")
    private val endpoint = RedirectEndpoint("127.0.0.1", 51230)
    private class Client(val socket: Socket, val identity: ConnectionIdentity) : AutoCloseable {
        lateinit var ref: ConnectionRef
        fun send(bytes: ByteArray) { socket.getOutputStream().write(bytes); socket.getOutputStream().flush() }
        override fun close() = socket.close()
    }
    private inner class Fixture : AutoCloseable {
        val port = ServerSocket(0).use { it.localPort }
        val backend = ProtocolEntryBackend(port, 8, serverNamespace = "integration-namespace")
        val builder = RoomCompositionBuilder()
        val clients = mutableListOf<Client>()
        val sessions = EntryAuthenticationSessions(entry,
            { backend.transport.snapshot()?.map { it.ref } }, backend::identity)
        val authority = AuthenticatedGameAdmission()
        var snapshot = MatchSnapshot(SessionId("game"), generation, 0, emptyList())
        var lobby = true
        var reconnect = true
        var issued = 0
        val ledger = RoomAdmissionLedger(game, CompatibilityKey("115", "base"), endpoint, 1,
            accepting = true, mode = AdmissionMode.OPEN)
        val admission = LedgerRegistrationAdmission(ledger, authentication = authority)
        val target = object : AuthenticatedRouteTarget {
            override val room = game
            override val endpoint = this@AuthenticatedEntryIntegrationTest.endpoint
            override fun available() = true
            override fun request(operation: String, body: JsonObject): CompletableFuture<JsonObject> {
                val p = AuthenticatedPlayerAccount(body.str("accountId"), body.str("provider"), body.str("subject"))
                val identity = ConnectionIdentity(body.str("name"), body.get("fingerprint")?.takeUnless { it.isJsonNull }?.asString)
                val response = when (operation) {
                    "auth-probe" -> authority.routeKind(p, identity)?.let { RoomWire.ok(RoomWire.obj("kind" to it)) }
                    "auth-ticket" -> authority.issue(p, identity)?.let { issued++; RoomWire.ok(RoomWire.obj("ticket" to it)) }
                    else -> null
                } ?: RoomWire.reject(if (authority.isReady()) RoomFailure.NOT_AUTHORIZED else RoomFailure.NOT_READY)
                return CompletableFuture.completedFuture(response)
            }
        }
        val transfer = AuthenticatedEntryTransfer(entry, { listOf(target) }, sessions::account, backend::identity, { backend.transport })
        val host: ComposedRoomHost
        init {
            builder.registerHostComponent(ProtocolEntryBackend.DEFINITION) { backend }
            host = ComposedRoomHost(server, builder.plan(StandardRoomTypes.ENTRY)) { entry }
            assertTrue(host.open() is RoomResult.Value)
            assertEquals(OperationResult.Accepted, host.room!!.activateAdmission())
            step()
        }
        fun step() {
            authority.publish(snapshot, lobby, true, joinInMatch = false, reconnectInMatch = reconnect)
            host.step(); sessions.prune()
        }
        fun until(condition: () -> Boolean) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            do { step(); if (condition()) return; Thread.sleep(3) } while (System.nanoTime() < end)
            fail<Unit>("Timed out waiting for local integration boundary")
        }
        fun frame(client: Client, type: Int): ByteArray {
            until { client.socket.getInputStream().available() >= 8 }
            return DataInputStream(client.socket.getInputStream()).let { input ->
                val size = input.readInt(); assertTrue(size in 0..10000); assertEquals(type, input.readInt())
                ByteArray(size).also(input::readFully)
            }
        }
        fun connect(name: String = "游戏昵称", fingerprint: String = "test-device"): Client {
            val before = backend.transport.snapshot().orEmpty().map { it.ref }.toSet()
            val client = Client(Socket("127.0.0.1", port).apply { soTimeout = 1000; tcpNoDelay = true }, ConnectionIdentity(name, fingerprint))
            clients += client
            client.send(ProtocolEntryBackend.packet(160) { writeUTF("com.corrodinggames.rts"); writeInt(4) })
            frame(client, 161)
            client.send(registration(client.identity))
            until { backend.transport.snapshot().orEmpty().any { it.ref !in before } }
            client.ref = backend.transport.snapshot()!!.single { it.ref !in before }.ref
            return client
        }
        /** Fixture is an explicitly trusted issuer; capability-grant isolation has separate assembly tests. */
        fun redirect(client: Client, account: AuthenticatedAccount = principal): String {
            assertEquals(RoomResult.Value(Unit), sessions.authenticate(client.ref, account))
            until { transfer.route(client.ref, pool) == RoomEntryRouteState.Redirected }
            val bytes = frame(client, 178)
            val address = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                assertEquals(0, input.readUnsignedByte()); assertEquals(3, input.readInt())
                assertFalse(input.readBoolean()); assertEquals(1, input.readInt()); input.readUTF()
            }
            assertFalse(address.contains(account.accountId)); assertFalse(address.contains(account.subject))
            return address.substringAfter('/')
        }
        fun attempt(token: String?, identity: ConnectionIdentity, suffix: String) =
            RegistrationAttempt(ConnectionId(suffix), token, identity.name, identity.clientFingerprint, "127.0.0.1")
        fun enter(attempt: RegistrationAttempt, slot: Int = 3) {
            val ticket = admission.enqueue(attempt)
            assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
            assertTrue(ticket.validateAllow()); assertNull(admission.beforeRegister(attempt.connection, attempt.query))
            assertTrue(admission.registeredSlot(attempt.connection, slot))
        }
        override fun close() {
            transfer.close(); sessions.close(); clients.forEach { it.close() }
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (host.shutdown() !is RoomResult.Value && System.nanoTime() < end) Thread.sleep(3)
            ledger.close(); authority.reset(); builder.close()
        }
    }
    private fun registration(identity: ConnectionIdentity) = ProtocolEntryBackend.packet(110) {
        writeUTF("com.corrodinggames.rts"); writeInt(5); writeInt(176); writeInt(176)
        writeUTF(identity.name); writeBoolean(false); writeUTF("PC"); writeUTF(identity.clientFingerprint!!)
        writeInt(123); writeUTF("one"); writeUTF("two")
    }
    @Test fun metadataDoesNotAuthenticateOrRoute() {
        Fixture().use { f ->
            val client = f.connect()
            assertEquals(client.identity, f.backend.identity(client.ref)); assertNull(f.sessions.account(client.ref))
            assertTrue(f.transfer.route(client.ref, pool) is RoomEntryRouteState.Rejected)
            assertEquals(0, f.issued)
        }
    }
    @Test fun opaqueProviderSubjectSurvivesRealEntryRedirectAndAdmission() {
        Fixture().use { f ->
            val client = f.connect(); val token = f.redirect(client); val attempt = f.attempt(token, client.identity, "first")
            f.enter(attempt)
            assertEquals(gamePrincipal, f.admission.authenticatedAccount(attempt.connection))
            assertFalse(f.admission.enqueue(f.attempt(token, client.identity, "replay")).validateAllow())
            assertEquals(1, f.issued)
        }
    }
    @Test fun originalParticipantRestoresWithoutClaimingANewSeat() {
        Fixture().use { f ->
            val first = f.connect(); val token = f.redirect(first); val attempt = f.attempt(token, first.identity, "first")
            f.enter(attempt)
            f.admission.closed(attempt.connection)
            val participant = PlayerView(PlayerId("original-player"), generation, 3, false, true, 1L,
                name = first.identity.name, participantId = MatchParticipantId("original-participant"),
                clientFingerprint = first.identity.clientFingerprint, authenticatedAccount = gamePrincipal)
            f.snapshot = MatchSnapshot(SessionId("game"), generation, 100L, emptyList(), participants = listOf(participant), startParticipants = listOf(participant),
                startFacts = MatchStartFacts(MatchTimeOrigin("original-match", java.time.Instant.EPOCH, 0L), generation, 0L))
            f.lobby = false; f.ledger.publish(accepting = true, existingOccupancy = 1); f.step()
            first.close(); f.until { f.backend.identity(first.ref) == null }; f.transfer.forget(first.ref)
            val again = f.connect(); val retry = f.redirect(again); val reconnect = f.attempt(retry, again.identity, "reconnect")
            f.enter(reconnect)
            assertTrue(f.authority.reconnect(reconnect.connection)); assertEquals(gamePrincipal, f.admission.authenticatedAccount(reconnect.connection))
            assertEquals(0, f.ledger.capacitySnapshot().available)
        }
    }
    @Test fun directGameRegistrationCannotUseADeclaredNameAsCredentials() {
        Fixture().use { f ->
            val ticket = f.admission.enqueue(f.attempt(null, ConnectionIdentity("游戏昵称", "test-device"), "direct"))
            assertFalse(ticket.validateAllow()); assertTrue(ticket.poll() is DeferredRegistrationDecision.Deny)
        }
    }
}
