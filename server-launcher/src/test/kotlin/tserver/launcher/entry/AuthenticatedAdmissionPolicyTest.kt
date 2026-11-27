package tserver.launcher.entry

import tserver.launcher.cluster.RoomControlClient
import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.str
import tserver.launcher.deployment.WorkerControl
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.*
import tserver.room.*
import tserver.runtime.room.LedgerRegistrationAdmission
import tserver.runtime.room.RoomAdmissionLedger
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Generic subjects and policy boundaries only; no account repository or login product. */
class AuthenticatedAdmissionPolicyTest {
    private val account = AuthenticatedPlayerAccount("account-a", "oidc.example", "opaque-subject-a")
    private val newcomer = AuthenticatedPlayerAccount("account-b", "another-provider", "opaque-subject-b")
    private val identity = ConnectionIdentity("Game Alice", "fingerprint-a")
    private val newIdentity = ConnectionIdentity("Game Bob", "fingerprint-b")
    private val connection = ConnectionId("reconnecting")
    private val room = RoomRef(ServerRef(ClusterId("generic-auth"), ServerId("server")), RoomInstanceId("game"))
    private val key = CompatibilityKey("115", "base")
    private val endpoint = RedirectEndpoint("127.0.0.1", 51230)
    private val generation = MatchGeneration(1)
    private val secret = "generic-auth-control-secret-123456"

    private fun participant() = PlayerView(PlayerId("original-player"), generation, 3, false, true, 1L,
        name = identity.name, participantId = MatchParticipantId("original-participant"),
        clientFingerprint = identity.clientFingerprint, authenticatedAccount = account)

    private fun snapshot(inLobby: Boolean = false, originals: List<PlayerView> = listOf(participant()),
        players: List<PlayerView> = emptyList()) = MatchSnapshot(SessionId("generic-auth"), generation, 1L, players,
        participants = if (inLobby) emptyList() else originals,
        startFacts = if (inLobby) null else MatchStartFacts(MatchTimeOrigin("original-match", Instant.EPOCH, 0L), generation, 0L))

    private fun attempt(ticket: String, client: ConnectionIdentity = identity, id: ConnectionId = connection) =
        RegistrationAttempt(id, ticket, client.name, client.clientFingerprint, "127.0.0.1")

    @Test fun `explicit policies independently authorize new entrants and original reconnect`() {
        for (join in listOf(false, true)) for (reconnect in listOf(false, true)) {
            val authority = AuthenticatedGameAdmission()
            authority.publish(snapshot(), false, true, joinInMatch = join, reconnectInMatch = reconnect)
            assertTrue(authority.isReady())
            assertEquals(if (join) "NEW" else null, authority.routeKind(newcomer, newIdentity))
            assertEquals(if (reconnect) "RECONNECT" else null, authority.routeKind(account, identity))
            assertEquals(join, authority.issue(newcomer, newIdentity) != null)
            assertEquals(reconnect, authority.issue(account, identity) != null)
        }
    }

    @Test fun `probe neither issues tickets nor refreshes publication or grant deadlines`() {
        var now = 0L
        val authority = AuthenticatedGameAdmission { now }
        authority.publish(snapshot(inLobby = true), true, true)
        repeat(200) { assertEquals("NEW", authority.routeKind(account, identity)) }
        val token = requireNotNull(authority.issue(account, identity))
        repeat(200) { assertNull(authority.routeKind(account, identity)) }
        assertNull(authority.issue(account, identity)) // probe did not release or replace the original ticket
        now = Duration.ofSeconds(5).toNanos()
        assertNull(authority.routeKind(account, identity))
        assertFalse(authority.isReady())
        authority.publish(snapshot(inLobby = true), true, true)
        assertNull(authority.claim(attempt(token)))
        now = Duration.ofSeconds(30).toNanos()
        authority.publish(snapshot(inLobby = true), true, true)
        assertFalse(authority.valid(connection))
        assertNotNull(authority.issue(account, identity))
    }

    @Test fun `reconnect requires exact trusted subject not just stable account id`() {
        val authority = AuthenticatedGameAdmission()
        authority.publish(snapshot(), false, true, joinInMatch = true, reconnectInMatch = true)
        for (changed in listOf(account.copy(provider = "other"), account.copy(subject = "other"))) {
            assertNull(authority.routeKind(changed, identity))
            assertNull(authority.issue(changed, identity))
        }
        val token = requireNotNull(authority.issue(account, identity))
        assertNull(authority.claim(attempt(token)))
        authority.publish(snapshot(originals = listOf(participant().copy(authenticatedAccount = account.copy(subject = "other")))),
            false, true, joinInMatch = true, reconnectInMatch = true)
        assertFalse(authority.valid(connection))
        assertFalse(authority.registered(connection))
    }

    @Test fun `new entrants cannot overwrite disconnected original slots even if no trusted account exists`() {
        for (original in listOf(participant(), participant().copy(authenticatedAccount = null),
            participant().copy(participantId = null))) {
            val authority = AuthenticatedGameAdmission()
            authority.publish(snapshot(originals = listOf(original)), false, true, joinInMatch = true, reconnectInMatch = true)
            val token = requireNotNull(authority.issue(newcomer, newIdentity))
            assertNull(authority.claim(attempt(token, newIdentity)))
            assertFalse(authority.reconnect(connection))
            assertFalse(authority.validateSlot(connection, 3))
            assertTrue(authority.validateSlot(connection, 4))
        }
    }

    @Test fun `policy revocation rechecks at claim and final register not just issue`() {
        for (recover in listOf(false, true)) for (claimed in listOf(false, true)) {
            val authority = AuthenticatedGameAdmission()
            authority.publish(snapshot(), false, true, joinInMatch = true, reconnectInMatch = true)
            val who = if (recover) account else newcomer
            val client = if (recover) identity else newIdentity
            val token = requireNotNull(authority.issue(who, client))
            if (claimed) assertNull(authority.claim(attempt(token, client)))
            authority.publish(snapshot(), false, true, joinInMatch = recover, reconnectInMatch = !recover)
            if (claimed) {
                assertFalse(authority.valid(connection))
                assertFalse(authority.validateSlot(connection, if (recover) 3 else 4))
                assertFalse(authority.registered(connection))
            } else assertNotNull(authority.claim(attempt(token, client)))
        }
    }

    @Test fun `published connected account blocks duplicates with a different fingerprint`() {
        val authority = AuthenticatedGameAdmission()
        val current = participant().copy(connected = true)
        authority.publish(snapshot(inLobby = true, players = listOf(current)), true, true)
        assertNull(authority.routeKind(account, identity.copy(clientFingerprint = "new-fingerprint")))
        assertNull(authority.issue(account, identity.copy(clientFingerprint = "new-fingerprint")))
    }

    @Test fun `duplicate original evidence cannot choose an arbitrary recovery slot`() {
        val authority = AuthenticatedGameAdmission()
        authority.publish(snapshot(originals = listOf(participant(), participant().copy(slot = 4))), false, true,
            joinInMatch = true, reconnectInMatch = true)
        assertNull(authority.routeKind(account, identity))
        assertNull(authority.issue(account, identity))
    }

    @Test fun `freshness starts at sampling not end of publication and shorter budgets remain bounded`() {
        var now = Duration.ofSeconds(4).toNanos()
        val authority = AuthenticatedGameAdmission { now }
        authority.publish(snapshot(inLobby = true), true, true, publishedAtNanos = 0L)
        assertTrue(authority.isReady())
        now = Duration.ofSeconds(5).toNanos()
        assertFalse(authority.isReady())
        authority.publish(snapshot(inLobby = true), true, true, publicationLifetime = Duration.ofSeconds(1))
        now += Duration.ofSeconds(1).toNanos()
        assertFalse(authority.isReady())
        authority.publish(snapshot(inLobby = true), true, true, publicationLifetime = Duration.ZERO)
        assertFalse(authority.isReady())
    }

    @Test fun `full ledger preserves authenticated recovery but does not grant newcomers a free seat`() {
        for (recover in listOf(false, true)) {
            val authority = AuthenticatedGameAdmission()
            authority.publish(snapshot(), false, true, joinInMatch = true, reconnectInMatch = true)
            RoomAdmissionLedger(room, key, endpoint, 1, existingOccupancy = 1, mode = AdmissionMode.OPEN).let { ledger ->
                ledger.publish(true, 1, Duration.ofSeconds(5))
                assertEquals(0, ledger.capacitySnapshot().available)
                val admission = LedgerRegistrationAdmission(ledger, authentication = authority)
                val client = if (recover) identity else newIdentity
                val token = requireNotNull(authority.issue(if (recover) account else newcomer, client))
                assertEquals(DeferredRegistrationDecision.Allow, admission.enqueue(attempt(token, client)).poll())
                val rejection = admission.beforeRegister(connection, token)
                if (recover) {
                    assertNull(rejection)
                    assertFalse(admission.registered(connection), "Native slot proof is mandatory")
                    assertTrue(admission.registeredSlot(connection, 3))
                    assertEquals(account, admission.authenticatedAccount(connection))
                } else assertNotNull(rejection)
            }
        }
    }

    @Test fun `wrong native slot revokes recovery and cannot be retried`() {
        val authority = AuthenticatedGameAdmission()
        authority.publish(snapshot(), false, true, reconnectInMatch = true)
        RoomAdmissionLedger(room, key, endpoint, 1, mode = AdmissionMode.OPEN).let { ledger ->
            ledger.publish(true, 0, Duration.ofSeconds(5))
            val admission = LedgerRegistrationAdmission(ledger, authentication = authority)
            val token = requireNotNull(authority.issue(account, identity))
            assertEquals(DeferredRegistrationDecision.Allow, admission.enqueue(attempt(token)).poll())
            assertNull(admission.beforeRegister(connection, token))
            assertFalse(admission.registeredSlot(connection, 4))
            assertFalse(admission.registeredSlot(connection, 3))
        }
    }

    @Test fun `worker auth probe uses generic body and returns kind without issuing a ticket`(@TempDir dir: Path) {
        WorkerControl(room, GameRoomSpec(RoomSpecId("game"), key), endpoint, emptySet(), 4, secret, 0,
            authenticationRequired = true, reconnectInMatch = true, archivePath = dir.resolve("probe.sqlite")).use { worker ->
            worker.start()
            RoomControlClient(URI("http://127.0.0.1:" + worker.controlAddress.port), secret).use { client ->
                val authority = requireNotNull(worker.authentication)
                fun body(who: AuthenticatedPlayerAccount = account, clientIdentity: ConnectionIdentity = identity) =
                    RoomWire.obj("accountId" to who.accountId, "provider" to who.provider, "subject" to who.subject,
                        "name" to clientIdentity.name, "fingerprint" to clientIdentity.clientFingerprint).apply { add("target", RoomWire.ref(room)) }
                fun call(op: String, request: com.google.gson.JsonObject = body()) = client.call(op, request).get(15, TimeUnit.SECONDS)
                assertEquals("NOT_READY", call("auth-probe").str("status"))
                authority.publish(snapshot(), false, true, reconnectInMatch = true)
                repeat(3) {
                    val reply = call("auth-probe")
                    assertEquals("VALUE", reply.str("status"))
                    assertEquals("RECONNECT", reply.getAsJsonObject("value").str("kind"))
                    assertFalse(reply.getAsJsonObject("value").has("ticket"))
                }
                assertEquals("NOT_AUTHORIZED", call("auth-probe", body(newcomer, newIdentity)).str("status"))
                val issued = call("auth-ticket")
                assertEquals("VALUE", issued.str("status"))
                val token = issued.getAsJsonObject("value").str("ticket")
                assertEquals("BOUND", call("auth-probe").getAsJsonObject("value").str("kind"))
                assertNull(authority.claim(attempt(token)))
                assertEquals("BOUND", call("auth-probe").getAsJsonObject("value").str("kind"))
                assertEquals(account, authority.account(connection))
                authority.closed(connection)
                authority.publish(snapshot(), false, true, joinInMatch = true, reconnectInMatch = false)
                assertEquals("BOUND", call("auth-probe").getAsJsonObject("value").str("kind"))
                val newRoute = call("auth-probe", body(newcomer, newIdentity))
                assertEquals("NEW", newRoute.getAsJsonObject("value").str("kind"))
                assertEquals("NOT_AUTHORIZED", call("auth-ticket", body().apply { remove("subject") }).str("status"))
                authority.invalidate()
                assertEquals("NOT_READY", call("auth-ticket").str("status"))
            }
        }
    }

    @Test fun `worker authentication defaults off and is not implied by reconnect policy`(@TempDir dir: Path) {
        WorkerControl(room, GameRoomSpec(RoomSpecId("game"), key), endpoint, emptySet(), 4, secret, 0,
            reconnectInMatch = true, archivePath = dir.resolve("off.sqlite")).use { worker ->
            assertNull(worker.authentication)
            worker.start()
            RoomControlClient(URI("http://127.0.0.1:" + worker.controlAddress.port), secret).use { client ->
                val request = RoomWire.obj().apply { add("target", RoomWire.ref(room)) }
                assertEquals("UNSUPPORTED", client.call("auth-probe", request).get(15, TimeUnit.SECONDS).str("status"))
            }
        }
    }

    @Test fun `participation reads only fresh original or connected account association`() {
        var now = 0L
        val authority = AuthenticatedGameAdmission { now }
        assertFalse(authority.hasParticipation(account.accountId))
        authority.publish(snapshot(), false, true, reconnectInMatch = false)
        assertTrue(authority.hasParticipation(account.accountId), "Association is independent of recovery permission")
        assertFalse(authority.hasParticipation(newcomer.accountId))
        repeat(200) { assertTrue(authority.hasParticipation(account.accountId)) }
        now = Duration.ofSeconds(5).toNanos()
        assertFalse(authority.hasParticipation(account.accountId), "Reads must not refresh publication freshness")
        assertFalse(authority.isReady())
        authority.publish(snapshot(), false, true)
        authority.invalidate()
        assertFalse(authority.hasParticipation(account.accountId))
        authority.publish(snapshot(), false, false)
        assertFalse(authority.hasParticipation(account.accountId))
        authority.publish(snapshot(originals = emptyList()), false, true)
        assertFalse(authority.hasParticipation(account.accountId), "A fresh absence replaces the old association")
        authority.publish(snapshot(inLobby = true, players = listOf(participant().copy(connected = true))), true, true)
        assertTrue(authority.hasParticipation(account.accountId), "Connected lobby players also bind the account")
        assertFalse(authority.hasParticipation(newcomer.accountId))
        authority.reset()
        assertFalse(authority.hasParticipation(account.accountId))
    }

    @Test fun `participation reads neither consume issue nor extend an existing grant`() {
        var now = 0L
        val authority = AuthenticatedGameAdmission { now }
        authority.publish(snapshot(), false, true, reconnectInMatch = true)
        repeat(200) { assertTrue(authority.hasParticipation(account.accountId)) }
        val token = requireNotNull(authority.issue(account, identity))
        repeat(200) { assertTrue(authority.hasParticipation(account.accountId)) }
        now = Duration.ofSeconds(29).toNanos()
        authority.publish(snapshot(), false, true, reconnectInMatch = true)
        repeat(200) { assertTrue(authority.hasParticipation(account.accountId)) }
        assertNull(authority.claim(attempt(token)), "Reads did not consume the original one-use ticket")
        now = Duration.ofSeconds(30).toNanos()
        authority.publish(snapshot(), false, true, reconnectInMatch = true)
        assertFalse(authority.valid(connection), "Association reads did not extend the grant deadline")
        assertNotNull(authority.issue(account, identity))
    }

    @Test fun `worker probe reports BOUND for associated but ineligible original participants only`(@TempDir dir: Path) {
        WorkerControl(room, GameRoomSpec(RoomSpecId("game"), key), endpoint, emptySet(), 4, secret, 0,
            authenticationRequired = true, reconnectInMatch = true, archivePath = dir.resolve("bound.sqlite")).use { worker ->
            worker.start()
            RoomControlClient(URI("http://127.0.0.1:" + worker.controlAddress.port), secret).use { client ->
                val authority = requireNotNull(worker.authentication)
                fun body(who: AuthenticatedPlayerAccount = account, clientIdentity: ConnectionIdentity = identity) =
                    RoomWire.obj("accountId" to who.accountId, "provider" to who.provider, "subject" to who.subject,
                        "name" to clientIdentity.name, "fingerprint" to clientIdentity.clientFingerprint).apply { add("target", RoomWire.ref(room)) }
                fun call(op: String, request: com.google.gson.JsonObject = body()) =
                    client.call(op, request).get(15, TimeUnit.SECONDS)
                for (scenario in listOf("online", "fingerprint", "subject", "policy", "provider")) {
                    val original = participant().copy(connected = scenario == "online")
                    authority.publish(snapshot(originals = listOf(original), players = listOf(original).filter { it.connected }),
                        false, true, reconnectInMatch = scenario != "policy")
                    val who = when (scenario) {
                        "subject" -> account.copy(subject = "wrong-subject")
                        "provider" -> account.copy(provider = "wrong-provider")
                        else -> account
                    }
                    val claimedIdentity = if (scenario == "fingerprint") identity.copy(clientFingerprint = "wrong-fingerprint") else identity
                    assertNull(authority.routeKind(who, claimedIdentity), scenario)
                    assertTrue(authority.hasParticipation(who.accountId), scenario)
                    repeat(3) {
                        val reply = call("auth-probe", body(who, claimedIdentity))
                        assertEquals("VALUE", reply.str("status"), scenario)
                        assertEquals("BOUND", reply.getAsJsonObject("value").str("kind"), scenario)
                        assertFalse(reply.getAsJsonObject("value").has("ticket"), scenario)
                    }
                    assertEquals("NOT_AUTHORIZED", call("auth-ticket", body(who, claimedIdentity)).str("status"), scenario)
                }
                authority.publish(snapshot(), false, true, reconnectInMatch = true)
                assertEquals("NOT_AUTHORIZED", call("auth-probe", body(newcomer, newIdentity)).str("status"))
                assertEquals("NOT_AUTHORIZED", call("auth-probe", body(newcomer, identity)).str("status"),
                    "A matching declaration does not create an account association")
                authority.invalidate()
                assertEquals("NOT_READY", call("auth-probe").str("status"), "Stale associations must not produce BOUND")
                authority.publish(snapshot(), false, true, reconnectInMatch = true)
                assertEquals("RECONNECT", call("auth-probe").getAsJsonObject("value").str("kind"))
                val issued = call("auth-ticket")
                assertEquals("VALUE", issued.str("status"), "BOUND probes did not reserve or issue any ticket")
                assertNull(authority.claim(attempt(issued.getAsJsonObject("value").str("ticket"))))
            }
        }
    }
}
