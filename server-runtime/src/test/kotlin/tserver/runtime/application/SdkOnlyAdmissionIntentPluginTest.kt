package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.MessageScope
import tserver.api.PluginApiLevel
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.game.*
import tserver.room.*
import tserver.runtime.CurrentSdkPluginJar
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.command.SessionCommands
import tserver.runtime.message.SessionMessages
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginHost
import tserver.runtime.policy.RoomPolicyRuntime
import tserver.runtime.room.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** Fresh current SDK-only Java bytes, with production descriptor/host/private classloader. Fake backend only. */
class SdkOnlyAdmissionIntentPluginTest {
    @Test fun `independent plugin holds a seat until registration has a terminal outcome`(@TempDir directory: Path) {
        val owner = "sdk-admission-outcomes"
        val plugins = directory.resolve("plugins")
        CurrentSdkPluginJar.compile(plugins, "/sdk/AdmissionOutcomeConsumer.java.txt", owner, "example.sdk.AdmissionOutcomeConsumer",
            requiredHostCapabilities = setOf("core.room.connection-admission"))
        val server = ServerRef(ClusterId("test"), ServerId("server"))
        val ref = RoomRef(server, RoomInstanceId("room"))
        val game = FakeGame()
        lateinit var room: ComposedGameRoom
        room = ComposedGameRoom(server, { ref }, OfficialRoomMode.GAME, OfficialRoomFactory { _, _ ->
            val policies = requireNotNull(room.roomPolicyRuntime)
            HostedGameRoom(GameSession(game.ports(), policyRuntime = policies), directory, applicationCatalog = null,
                roomRef = ref, policyRuntime = policies)
        }, ComposedRoomPlugins(plugins, PluginCatalog.scan(plugins), required = setOf(owner),
            connectionAdmissionSelection = ConnectionAdmissionSelection(setOf(PolicyId(owner, "one-seat")))),
            deferredRegistrationSupported = true)
        try {
            assertEquals(OperationResult.Accepted, room.open())
            val ledger = RoomAdmissionLedger(ref, CompatibilityKey("p", "c"), RedirectEndpoint("localhost", 5123), 1,
                accepting = true, mode = AdmissionMode.OPEN)
            val gate = LedgerRegistrationAdmission(ledger, requireNotNull(room.connectionAdmissionRuntime))
            val results = plugins.resolve(owner).resolve("outcomes.txt")
            fun awaitPolicy(connection: ConnectionId) {
                val ticket = gate.enqueue(RegistrationAttempt(connection, null, connection.value, null, null))
                repeat(16) {
                    room.stepConnectionAdmission()
                    if (ticket.poll() == DeferredRegistrationDecision.Allow) return
                }
                fail<Unit>("Registration policy did not allow $connection")
            }

            val closed = ConnectionId("closed-before-registration")
            awaitPolicy(closed)
            assertFalse(Files.exists(results))
            gate.closed(closed)
            repeat(4) { room.stepConnectionAdmission() }
            assertEquals(listOf("CANCELLED"), Files.readAllLines(results))

            val admitted = ConnectionId("registered-after-release")
            awaitPolicy(admitted)
            assertNull(gate.beforeRegister(admitted, null))
            room.stepConnectionAdmission()
            assertEquals(listOf("CANCELLED"), Files.readAllLines(results))
            assertTrue(gate.registered(admitted))
            assertEquals(1, ledger.capacitySnapshot().occupied)
            repeat(4) { room.stepConnectionAdmission() }
            assertEquals(listOf("CANCELLED", "ADMITTED"), Files.readAllLines(results))
        } finally {
            assertEquals(OperationResult.Accepted, room.close())
        }
    }

    @Test fun `independent plugin distinguishes applicants and cancels protected accepted plan`(@TempDir directory: Path) {
        CurrentSdkPluginJar.compile(directory, "/sdk/AdmissionIntentPlugin.java.txt",
            OWNER, "example.sdk.AdmissionIntentPlugin",
            requiredHostCapabilities = setOf("core.room.policies", "core.room.automatic-end-intents",
                "core.room.connection-admission"))
        val room = RoomRef(ServerRef(ClusterId("test"), ServerId("server")), RoomInstanceId("room"))
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH; deferReturn = true }
        val policies = RoomPolicyRuntime(room, PolicySelection(automaticEnd = PolicyId(OWNER, "cancel-plan")))
        val admission = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(PolicyId(OWNER, "name-rule"))), supported = true, nanoTime = { 0L })
        val session = GameSession(game.ports(), policyRuntime = policies)
        val auto = RoomAutoReturn(RoomAutoReturnPolicy(ResultReturnPolicy.DISABLED, emptyGrace = Duration.ZERO), System::nanoTime, policies)
        val scope = MessageScope("fake", game.messageInstanceId, game.generation.value, RoomPhase.IN_MATCH)
        SessionMessages(SessionMessageTransport(session)).use { messages ->
            SessionCommands(session, messages).use { commands ->
                val catalog = PluginCatalog.scan(directory)
                assertEquals(listOf(OWNER), catalog.descriptors.map { it.id })
                assertEquals(listOf(PluginApiLevel.CURRENT), catalog.descriptors.map { it.apiVersion })
                lateinit var allowed: ConnectionAdmissionRequest
                PluginHost(directory, commands, catalog = catalog, policyRuntime = policies, connectionAdmission = admission).use { host ->
                    host.start()
                    assertEquals(setOf(OWNER), host.enabledPluginIds())
                    policies.requireValidSelection()
                    admission.validateSelection()
                    admission.attach(scope, GamePhase.IN_MATCH, RoomSampleQuality.FRESH, 1)
                    allowed = ConnectionAdmissionRequest("allow", room, connection = ConnectionRef(room, ConnectionId("a")),
                        stage = ConnectionAdmissionStage.DIRECT, identity = AdmissionIdentity(declaredName = "allowed", trust = AdmissionIdentityTrust.CLIENT_DECLARED))
                    val denied = allowed.copy(requestId = "deny", attemptId = ConnectionAdmissionAttemptId("deny"), connection = ConnectionRef(room, ConnectionId("b")),
                        identity = AdmissionIdentity(declaredName = "denied", trust = AdmissionIdentityTrust.CLIENT_DECLARED))
                    admission.submit(allowed); admission.submit(denied)
                    admission.step()
                    assertEquals(ConnectionAdmissionState.WAITING, admission.status("allow")!!.state)
                    admission.step()
                    assertEquals(ConnectionAdmissionState.ALLOWED, admission.status("allow")!!.state)
                    assertEquals(ConnectionAdmissionState.DENIED, admission.status("deny")!!.state)
                    auto.observeScope(session)
                    val protection = policies.forOwnerProtection("settlement") { true }.acquire(AutomaticEndProtectionRequest(
                        scope, AutomaticEndProtectionKind.MATCH_DISPOSAL, "settlement", "protect", Duration.ofSeconds(20)))
                    auto.observe(session, game.snapshot())
                    val receipt = policies.forOwnerIntents(OWNER) { true }.find(scope, "sdk-plan")!!
                    assertEquals(AutomaticEndIntentState.PLANNED, receipt.state)
                    assertEquals(0, game.returnCalls)
                    auto.observeScope(session) // deferred receipt notification can cancel, but cannot directly execute.
                    assertEquals(AutomaticEndIntentState.CANCELLED, policies.forOwnerIntents(OWNER) { true }.get(receipt.id)!!.state)
                    protection.close()
                    auto.observe(session, game.snapshot())
                    assertEquals(0, game.returnCalls)
                }
                assertFalse(admission.validate(allowed), "unload immediately invalidates the old applicant evidence")
            }
        }
        admission.close()
    }
    private companion object { const val OWNER = "external-admission-intent" }
}
