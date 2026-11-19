package tserver.launcher.entry

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.ConnectionAdmissionAttemptId
import tserver.api.policy.ConnectionAdmissionDecision
import tserver.api.policy.ConnectionAdmissionOutcome
import tserver.api.policy.ConnectionAdmissionOutcomeState
import tserver.api.policy.ConnectionAdmissionSelection
import tserver.api.policy.ConnectionAdmissionStage
import tserver.api.policy.PolicyId
import tserver.game.AuthenticatedPlayerAccount
import tserver.game.EnginePhase
import tserver.game.LobbyAction
import tserver.game.LobbyMapType
import tserver.game.LobbyRequest
import tserver.game.LobbySettingsPatch
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.PlayerView
import tserver.game.RoomActor
import tserver.headless.official115.Official115Adapter
import tserver.headless.official115.Official115RuntimeHome
import tserver.room.*
import tserver.room.ConnectionIdentity
import tserver.runtime.room.ConnectionAdmissionRuntime
import tserver.runtime.room.LedgerRegistrationAdmission
import tserver.runtime.room.RoomAdmissionLedger

class AuthenticatedOfficialEngineTest {
    @Test
    fun `real game handshake requires a one use account ticket and retains account on lobby reconnect`(@TempDir temporary: Path) {
        runProbe(temporary, "lobby", listOf(
            "REAL_AUTH_NO_TICKET_REJECTED", "REAL_AUTH_ACCOUNT_ADMITTED",
            "REAL_AUTH_REPLAY_REJECTED", "REAL_AUTH_LOBBY_RECONNECT_OK", "REAL_AUTH_ADMISSION_OUTCOMES_OK",
        ))
    }

    @Test
    fun `real in match reconnect restores original participant and rejects new accounts fingerprint and slot takeover`(@TempDir temporary: Path) {
        runProbe(temporary, "in-match", listOf(
            "REAL_AUTH_MATCH_STARTED", "REAL_AUTH_MATCH_NEW_ACCOUNT_REJECTED",
            "REAL_AUTH_MATCH_WRONG_FINGERPRINT_REJECTED", "REAL_AUTH_MATCH_SLOT_TAKEOVER_REJECTED",
            "REAL_AUTH_MATCH_RECONNECT_OK", "REAL_AUTH_MATCH_RECONNECT_REPLAY_REJECTED",
        ))
    }

    private fun runProbe(temporary: Path, scenario: String, markers: List<String>) {
        val game = listOfNotNull(
            System.getenv("TSERVER_TEST_ENGINE_DIR")?.takeIf(String::isNotBlank)?.let(Path::of),
            System.getenv("TSERVER_GAME_DIR")?.takeIf(String::isNotBlank)?.let(Path::of),
            Path.of("dist/dev/tserver/engine/official115"), Path.of("../dist/dev/tserver/engine/official115"),
            Path.of("D:/APP/Steam/steamapps/common/Rusted Warfare"),
        ).map { it.toAbsolutePath().normalize() }.firstOrNull {
            Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) &&
                Files.isDirectory(it.resolve("assets"))
        }
        assumeTrue(game != null, "Official engine fixture unavailable")
        val fixture = requireNotNull(game)
        val home = Files.createDirectory(temporary.resolve("home")).toAbsolutePath()
        Official115RuntimeHome.prepare(fixture, home, linkStaticResources = false)
        val classpath = (listOf<Class<*>>(
            AuthenticatedOfficialEngineProbe::class.java, AuthenticatedGameAdmission::class.java,
            Official115Adapter::class.java, OperationResult::class.java, RoomRef::class.java,
            RoomAdmissionLedger::class.java, tserver.api.AuthenticatedAccount::class.java,
            kotlin.Unit::class.java, com.google.gson.Gson::class.java,
        ) + listOf("org.objectweb.asm.ClassReader", "org.objectweb.asm.tree.ClassNode").map(Class<*>::forName))
            .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
            .distinct().joinToString(java.io.File.pathSeparator)
        val log = temporary.resolve("authenticated-engine-$scenario-probe.log")
        val process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin/java").toString(),
            "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
            "-cp", classpath, AuthenticatedOfficialEngineProbe::class.java.name, fixture.toString(), scenario,
        ).directory(home.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(180, TimeUnit.SECONDS), "Engine probe timed out: ${Files.readString(log)}")
            val output = Files.readString(log)
            assertEquals(0, process.exitValue(), output)
            (markers + listOf("REAL_AUTH_NAMESPACE_OK", "REAL_AUTH_DESTROY_OK")).forEach {
                assertTrue(output.contains(it), output)
            }
        } finally {
            if (process.isAlive) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
        }
    }
}

object AuthenticatedOfficialEngineProbe {
    @JvmStatic
    fun main(arguments: Array<String>) {
        var adapter: Official115Adapter? = null
        var admission: ConnectionAdmissionRuntime? = null
        var succeeded = false
        try {
            require(arguments.size == 2)
            val port = freeGamePort()
            val namespace = UUID.randomUUID().toString()
            val authority = AuthenticatedGameAdmission()
            val room = RoomRef(ServerRef(ClusterId("auth-test"), ServerId("isolated")), RoomInstanceId("game"))
            val ledger = RoomAdmissionLedger(room, CompatibilityKey("176", "no-mods"),
                RedirectEndpoint("127.0.0.1", port), capacity = 0, mode = AdmissionMode.OPEN)
            val engine = Official115Adapter(Path.of(arguments[0]), listenPort = port, serverNamespace = namespace)
            adapter = engine
            val evaluated = mutableMapOf<ConnectionAdmissionAttemptId, MutableList<Pair<ConnectionAdmissionStage, String>>>()
            val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
            if (arguments[1] == "lobby") {
                val policy = PolicyId("socket-probe", "allow")
                admission = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(policy)), supported = true).also { runtime ->
                    runtime.forOwner(policy.owner) { true }.register(policy.name, { facts, completion ->
                        evaluated.getOrPut(facts.attemptId, ::mutableListOf).add(facts.stage to facts.requestId)
                        completion.complete(ConnectionAdmissionDecision.Allow)
                    }, { outcome -> outcomes.add(outcome) })
                }
            }
            engine.setRegistrationAdmission(LedgerRegistrationAdmission(ledger, admission, authentication = authority))
            check(engine.load() == OperationResult.Accepted) { "Official engine load failed" }
            check(engine.supportsDeferredRegistration()) { "Real backend did not install deferred admission" }
            check(engine.openLobby() == OperationResult.Accepted) { "Official lobby open failed" }
            check(engine.report().phase == EnginePhase.LOBBY)
            check(requireNotNull(engine.modExports()).isEmpty()) { "Expected isolated no-Mod lobby" }
            ledger.updateCapacity(requireNotNull(engine.registrationCapacity()))
            val exercise = Exercise(engine, ledger, authority, port, namespace, admission)
            when (arguments[1]) {
                "lobby" -> {
                    exercise.runLobby()
                    val admitted = outcomes.filter { it.state == ConnectionAdmissionOutcomeState.ADMITTED }
                    check(admitted.size == 2 && admitted.map { requireNotNull(it.connection) }.toSet().size == 2)
                    admitted.forEach { outcome ->
                        val stages = evaluated.getValue(outcome.attemptId)
                        check(outcome.stage == ConnectionAdmissionStage.FINAL_REGISTER && stages.size == 2 &&
                            stages.first().first in setOf(ConnectionAdmissionStage.DIRECT, ConnectionAdmissionStage.CLAIM) &&
                            stages.last().first == ConnectionAdmissionStage.FINAL_REGISTER && stages.first().second != stages.last().second)
                    }
                    println("REAL_AUTH_ADMISSION_OUTCOMES_OK")
                }
                "in-match" -> exercise.runInMatch()
                else -> error("Unknown authenticated engine scenario: ${arguments[1]}")
            }
            succeeded = true
        } catch (failure: Throwable) {
            failure.printStackTrace()
        } finally {
            try {
                adapter?.let {
                    check(it.destroy() == OperationResult.Accepted) { "Official engine cleanup failed" }
                    check(it.report().phase == EnginePhase.DESTROYED)
                    println("REAL_AUTH_DESTROY_OK")
                }
                admission?.close()
            } catch (failure: Throwable) { failure.printStackTrace(); succeeded = false }
        }
        kotlin.system.exitProcess(if (succeeded) 0 else 1)
    }

    private class Exercise(
        private val adapter: Official115Adapter,
        private val ledger: RoomAdmissionLedger,
        private val authority: AuthenticatedGameAdmission,
        private val port: Int,
        private val namespace: String,
        private val admission: ConnectionAdmissionRuntime?,
    ) {
        private var admissionRevision = 0L
        private val runtime = field(adapter, "engine")
        private val network = field(runtime, "network")
        private val game = field(runtime, "engine")
        private val account = AuthenticatedPlayerAccount("official-engine-account", "external-engine-provider", "opaque-engine-subject")
        private val expected = AuthenticatedPlayerAccount(account.accountId, account.provider, account.subject)
        private fun newFingerprint(): String = game.javaClass.classLoader
            .loadClass("com.corrodinggames.rts.gameFramework.f").getMethod("e", String::class.java)
            .invoke(null, UUID.randomUUID().toString() + namespace) as String
        private val fingerprint = newFingerprint()
        private val identity = ConnectionIdentity("AuthSocketPlayer", fingerprint)
        private val checksum = requireNotNull(adapter.unitsChecksum())

        private fun tick(): MatchSnapshot {
            adapter.drainConnectionEvents()
            val snapshot = adapter.snapshot()
            val report = adapter.report()
            check(report.phase == EnginePhase.LOBBY || report.phase == EnginePhase.IN_MATCH) {
                "Unexpected probe phase: $report"
            }
            check(snapshot.startAttempt?.rebuildRequired != true) { "Real map load failed: ${snapshot.startAttempt}" }
            val inLobby = report.phase == EnginePhase.LOBBY
            // A submitted start is not a loaded match. Keep the ledger barrier until start facts
            // and the native frozen roster have been observed; only then enable authenticated rejoin.
            val admitting = !ledger.startInProgress() && (inLobby || snapshot.startFacts != null)
            authority.publish(snapshot, inLobby = inLobby, admitting = admitting, reconnectInMatch = true)
            ledger.publish(admitting, snapshot.players.count { it.connected && !it.remoteHuman }, Duration.ofSeconds(5))
            admission?.let { runtime ->
                val message = requireNotNull(adapter.messageSnapshot())
                runtime.attach(MessageScope(report.sessionId.value, message.instanceId, report.generation.value, RoomPhase.LOBBY),
                    GamePhase.LOBBY, RoomSampleQuality.FRESH, ++admissionRevision)
                runtime.step()
            }
            adapter.pollDeferredRegistrations()
            return snapshot
        }

        private fun await(
            label: String,
            timeoutSeconds: Long = 8,
            condition: (MatchSnapshot) -> Boolean,
        ): MatchSnapshot {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            var snapshot: MatchSnapshot
            do {
                snapshot = tick()
                if (condition(snapshot)) return snapshot
                Thread.sleep(10)
            } while (System.nanoTime() < deadline)
            error("Timed out waiting for $label; report=${adapter.report()}; capacity=${ledger.capacitySnapshot()}; snapshot=$snapshot")
        }

        private fun issue(
            ticketAccount: AuthenticatedPlayerAccount = account,
            ticketIdentity: ConnectionIdentity = identity,
        ): String {
            tick()
            return requireNotNull(authority.issue(ticketAccount, ticketIdentity)) { "No ticket for ${ticketAccount.accountId}" }
        }

        private fun online(snapshot: MatchSnapshot) = snapshot.players.filter { it.connected && it.remoteHuman }

        fun runLobby() {
            tick()
            Client(port).use { denied ->
                register(denied, null)
                awaitRejected(denied)
                check(online(tick()).isEmpty()) { "Ticketless socket entered the lobby" }
                println("REAL_AUTH_NO_TICKET_REJECTED")
            }
            val token = issue()
            lateinit var first: PlayerView
            Client(port).use { owner ->
                register(owner, token)
                await("authenticated real registration") { snapshot ->
                    owner.checkHealthy()
                    online(snapshot).singleOrNull()?.authenticatedAccount == expected && ledger.capacitySnapshot().occupied == 1
                }
                first = online(tick()).single()
                check(first.name == identity.name && first.clientFingerprint == fingerprint && first.slot >= 0)
                check(first.authenticatedAccount == expected)
                println("REAL_AUTH_ACCOUNT_ADMITTED")
                for (raw in listOf(".y ", " ", ".y\t", "hello", ".not-a-command")) {
                    owner.send(140) { writeUTF(raw); writeByte(0) }
                    await("exact original packet140 text") {
                        owner.checkHealthy()
                        adapter.drainPlayerTextInputs().any { it.player == first.id && it.rawText == raw }
                    }
                }
                println("REAL_AUTH_RAW_CHAT_PRESERVED")
                Client(port).use { replay ->
                    register(replay, token)
                    awaitRejected(replay)
                    val retained = online(tick()).single()
                    owner.checkHealthy()
                    check(retained.id == first.id && retained.joinSequence == first.joinSequence &&
                        retained.authenticatedAccount == expected) { "Token replay replaced the admitted connection" }
                    check(ledger.capacitySnapshot().occupied == 1)
                    check(authority.issue(account, identity) == null) { "Live account obtained another ticket" }
                    println("REAL_AUTH_REPLAY_REJECTED")
                }
            }
            await("real close releasing the account and seat") {
                online(it).isEmpty() && ledger.capacitySnapshot().occupied == 0 && ledger.capacitySnapshot().pending == 0
            }
            val nextToken = issue()
            check(nextToken != token)
            Client(port).use { reconnect ->
                register(reconnect, nextToken)
                await("same account on a new lobby connection") { snapshot ->
                    reconnect.checkHealthy()
                    online(snapshot).singleOrNull()?.authenticatedAccount == expected
                }
                val restored = online(tick()).single()
                check(restored.id != first.id && restored.joinSequence > first.joinSequence)
                check(restored.authenticatedAccount == expected && restored.clientFingerprint == fingerprint)
                check(ledger.capacitySnapshot().occupied == 1)
                println("REAL_AUTH_LOBBY_RECONNECT_OK")
            }
            await("reconnected socket cleanup") { online(it).isEmpty() && ledger.capacitySnapshot().occupied == 0 }
            tick() // Deliver any terminal callback queued after this loop's policy step.
        }

        fun runInMatch() {
            val other = AuthenticatedPlayerAccount("official-engine-other-account", "other-engine-provider", "OtherSocketPlayer")
            val otherFingerprint = newFingerprint()
            val otherIdentity = ConnectionIdentity(other.subject, otherFingerprint)
            val otherExpected = AuthenticatedPlayerAccount(other.accountId, other.provider, other.subject)
            val newcomer = AuthenticatedPlayerAccount("official-engine-new-account", "new-engine-provider", "NewSocketPlayer")
            val newcomerFingerprint = newFingerprint()
            val newcomerIdentity = ConnectionIdentity(newcomer.subject, newcomerFingerprint)

            Client(port).use { beforeStart ->
                register(beforeStart, issue())
                await("initial lobby registration before reconnect") { online(it).size == 1 }
            }
            await("release lobby connection before starting") { online(it).isEmpty() && ledger.capacitySnapshot().occupied == 0 }
            Client(port).use { owner ->
                register(owner, issue())
                await("first real match entrant") {
                    owner.checkHealthy()
                    online(it).singleOrNull()?.authenticatedAccount == expected && ledger.capacitySnapshot().occupied == 1
                }
                Client(port).use { otherClient ->
                    register(otherClient, issue(other, otherIdentity), other, otherFingerprint)
                    val lobby = await("two independently authenticated real entrants") {
                        owner.checkHealthy(); otherClient.checkHealthy()
                        online(it).mapNotNull { p -> p.authenticatedAccount }.toSet() == setOf(expected, otherExpected) &&
                            ledger.capacitySnapshot().occupied == 2
                    }
                    check(online(lobby).map { it.slot }.toSet().size == 2) { "Native entrants share a slot" }
                    check(ledger.capacitySnapshot().available > 0) { "New-account rejection must not be a full-room rejection" }
                    // A real, unused lobby grant must not become a new-entrant grant after start.
                    val staleLobbyToken = issue(newcomer, newcomerIdentity)
                    val maps = requireNotNull(adapter.lobbyCatalog()).maps.filter { it.selection.type == LobbyMapType.SKIRMISH }
                    val map = maps.firstOrNull { it.selection.id.value.substringAfterLast('/').startsWith("[p2]") }
                        ?: maps.first()
                    check(adapter.applyLobbyAction(LobbyRequest(RoomActor.Server, lobby.generation,
                        LobbyAction.UpdateSettings(LobbySettingsPatch(map = map.selection)))) == OperationResult.Accepted)
                    check(ledger.tryBeginStart() == RoomResult.Value(Unit)) { "Real registrations did not drain before start" }
                    authority.invalidate()
                    check(adapter.startMatch() == OperationResult.Accepted) { "Real startMatch was not accepted" }
                    val started = await("IN_MATCH with real start facts and frozen native roster", timeoutSeconds = 30) {
                        owner.checkHealthy(); otherClient.checkHealthy()
                        adapter.report().phase == EnginePhase.IN_MATCH && it.startFacts != null && it.startParticipants != null
                    }
                    val frozen = requireNotNull(started.startParticipants)
                    check(frozen.size == 2 && frozen.all { it.remoteHuman && it.connected && it.slot >= 0 && it.participantId != null })
                    check(frozen.mapNotNull { it.authenticatedAccount }.toSet() == setOf(expected, otherExpected)) {
                        "Native start roster lost authenticated principals: $frozen"
                    }
                    check(ledger.startInProgress())
                    // Only the completed start barrier is cleared; the real authority still decides
                    // new-entrant versus original-participant authorization in IN_MATCH.
                    ledger.endStart()
                    val live = online(tick())
                    val original = live.single { it.authenticatedAccount == expected }
                    val guard = live.single { it.authenticatedAccount == otherExpected }
                    check(original.slot != guard.slot)
                    assertMatchUnchanged(tick(), started, live)
                    println("REAL_AUTH_MATCH_STARTED")

                    fun rejectAttempt(token: String?, claimedAccount: AuthenticatedPlayerAccount, claimedFingerprint: String,
                        expectedLive: List<PlayerView>) {
                        Client(port).use { denied ->
                            register(denied, token, claimedAccount, claimedFingerprint)
                            awaitRejected(denied) { snapshot ->
                                otherClient.checkHealthy()
                                assertMatchUnchanged(snapshot, started, expectedLive)
                            }
                        }
                        await("rejected native registration releases every pending claim") {
                            otherClient.checkHealthy()
                            assertMatchUnchanged(it, started, expectedLive)
                            ledger.capacitySnapshot().pending == 0 && ledger.capacitySnapshot().occupied == expectedLive.size
                        }
                    }
                    check(authority.issue(newcomer, newcomerIdentity) == null) { "New account obtained an IN_MATCH ticket" }
                    rejectAttempt(staleLobbyToken, newcomer, newcomerFingerprint, live)
                    rejectAttempt(null, newcomer, newcomerFingerprint, live)
                    owner.checkHealthy()
                    println("REAL_AUTH_MATCH_NEW_ACCOUNT_REJECTED")
                    check(authority.issue(account, identity) == null) { "Connected entrant obtained a duplicate match ticket" }

                    owner.close()
                    val offline = await("native disconnect retains original participant while releasing admitted connection") {
                        otherClient.checkHealthy()
                        it.participants.singleOrNull { p -> p.authenticatedAccount == expected }?.connected == false &&
                            online(it).singleOrNull()?.authenticatedAccount == otherExpected &&
                            ledger.capacitySnapshot().occupied == 1 && ledger.capacitySnapshot().pending == 0
                    }
                    assertMatchUnchanged(offline, started, listOf(guard))
                    val wrongFingerprint = newFingerprint()
                    check(authority.issue(account, ConnectionIdentity(identity.name, wrongFingerprint)) == null) {
                        "Original account obtained a ticket for a different fingerprint"
                    }
                    val reconnectToken = issue()
                    rejectAttempt(reconnectToken, account, wrongFingerprint, listOf(guard))
                    println("REAL_AUTH_MATCH_WRONG_FINGERPRINT_REJECTED")
                    // packet110 has no trusted client-selected slot. The native rebind key is its
                    // fingerprint: aim the owner's real ticket at the other real player's slot.
                    // Never mutate an official Player, substitute a slot, or fabricate a snapshot.
                    rejectAttempt(reconnectToken, account, otherFingerprint, listOf(guard))
                    rejectAttempt(staleLobbyToken, newcomer, fingerprint, listOf(guard))
                    println("REAL_AUTH_MATCH_SLOT_TAKEOVER_REJECTED")

                    // Failed identity/takeover attempts must neither consume this grant nor change
                    // the native disconnected entrant. The SAME grant now traverses real registration.
                    Client(port).use { reconnected ->
                        register(reconnected, reconnectToken)
                        val restored = await("same account rebound to original native IN_MATCH participant") {
                            reconnected.checkHealthy(); otherClient.checkHealthy()
                            it.participants.singleOrNull { p -> p.authenticatedAccount == expected }?.connected == true &&
                                online(it).size == 2 && ledger.capacitySnapshot().occupied == 2 && ledger.capacitySnapshot().pending == 0
                        }
                        val rebound = online(restored).single { it.authenticatedAccount == expected }
                        check(rebound.id != original.id && rebound.joinSequence > original.joinSequence) {
                            "Reconnect did not create a new native connection identity"
                        }
                        check(rebound.slot == original.slot && rebound.participantId == original.participantId &&
                            rebound.participantId != null && rebound.clientFingerprint == fingerprint && rebound.authenticatedAccount == expected)
                        val restoredLive = listOf(rebound, guard)
                        assertMatchUnchanged(restored, started, restoredLive)
                        await("native world save delivered to the restored socket", timeoutSeconds = 25) {
                            reconnected.checkHealthy()
                            reconnected.receivedWorld.get()
                        }
                        println("REAL_AUTH_MATCH_RECONNECT_OK")
                        rejectAttempt(reconnectToken, account, fingerprint, restoredLive)
                        reconnected.checkHealthy(); otherClient.checkHealthy()
                        println("REAL_AUTH_MATCH_RECONNECT_REPLAY_REJECTED")
                    }
                    val disconnectedAgain = await("reconnected match socket cleanup") {
                        otherClient.checkHealthy()
                        online(it).singleOrNull()?.authenticatedAccount == otherExpected &&
                            it.participants.singleOrNull { p -> p.authenticatedAccount == expected }?.connected == false &&
                            ledger.capacitySnapshot().occupied == 1 && ledger.capacitySnapshot().pending == 0
                    }
                    assertMatchUnchanged(disconnectedAgain, started, listOf(guard))
                }
            }
            await("all real match sockets closed without a leaked admission claim") {
                online(it).isEmpty() && ledger.capacitySnapshot().occupied == 0 && ledger.capacitySnapshot().pending == 0
            }
        }

        private fun assertMatchUnchanged(snapshot: MatchSnapshot, started: MatchSnapshot, expectedLive: List<PlayerView>) {
            check(adapter.report().phase == EnginePhase.IN_MATCH) { "Admission attempt changed the real match phase" }
            check(snapshot.sessionId == started.sessionId && snapshot.generation == started.generation)
            val facts = requireNotNull(started.startFacts)
            check(snapshot.startFacts == facts && adapter.report().matchTimeOrigin == facts.origin) {
                "Reconnect or rejection changed matchId/start facts"
            }
            val frozen = requireNotNull(started.startParticipants)
            check(snapshot.startParticipants == frozen) { "Reconnect or rejection rewrote the frozen start roster" }
            check(snapshot.participants.size == frozen.size && snapshot.participants.map { it.slot }.toSet().size == frozen.size) {
                "A new participant/slot was inserted into the live match"
            }
            frozen.forEach { entrant ->
                val current = snapshot.participants.single { it.slot == entrant.slot }
                check(current.participantId == entrant.participantId && current.authenticatedAccount == entrant.authenticatedAccount &&
                    current.clientFingerprint == entrant.clientFingerprint) { "Original slot identity was overwritten: $entrant -> $current" }
                check(current.connected == expectedLive.any { it.authenticatedAccount == entrant.authenticatedAccount }) {
                    "Unexpected native participant connection state: $current"
                }
            }
            val currentLive = online(snapshot)
            check(currentLive.size == expectedLive.size)
            expectedLive.forEach { before ->
                val after = currentLive.single { it.id == before.id }
                check(after.joinSequence == before.joinSequence && after.slot == before.slot &&
                    after.participantId == before.participantId && after.authenticatedAccount == before.authenticatedAccount &&
                    after.clientFingerprint == before.clientFingerprint) { "A protected real connection was replaced: $before -> $after" }
            }
        }

        private fun register(
            client: Client,
            token: String?,
            registeringAccount: AuthenticatedPlayerAccount = account,
            clientFingerprint: String = fingerprint,
        ) {
            tick()
            client.send(160) {
                writeUTF("com.corrodinggames.rts"); writeInt(4); writeInt(176); writeInt(2)
                writeBoolean(token != null); if (token != null) writeUTF(token)
                writeUTF(if (registeringAccount == account) identity.name else registeringAccount.subject); writeUTF("en"); writeUTF("")
            }
            var preregister: Frame? = null
            await("packet 161") {
                client.checkHealthy()
                preregister = client.next(161)
                preregister != null
            }
            val data = DataInputStream(requireNotNull(preregister).body.inputStream())
            check(data.readUTF() == "com.corrodinggames.rts")
            check(data.readInt() >= 2)
            check(data.readInt() == 176)
            data.readInt(); data.readUTF()
            check(data.readUTF() == namespace) { "Real game packet 161 changed the configured namespace" }
            val challenge = data.readInt()
            val challenge2 = data.readInt()
            println("REAL_AUTH_NAMESPACE_OK")
            client.send(110) {
                writeUTF("com.corrodinggames.rts"); writeInt(5); writeInt(176)
                writeInt(game.javaClass.getMethod("c", Boolean::class.javaPrimitiveType).invoke(game, true) as Int)
                writeUTF(if (registeringAccount == account) identity.name else registeringAccount.subject); writeBoolean(false)
                writeUTF(game.javaClass.getMethod("l").invoke(game) as String)
                writeUTF(clientFingerprint); writeInt(checksum)
                writeUTF(network.javaClass.getMethod("g", Int::class.javaPrimitiveType).invoke(network, challenge) as String)
                writeUTF(network.javaClass.getMethod("h", Int::class.javaPrimitiveType).invoke(network, challenge2) as String)
            }
        }

        private fun awaitRejected(client: Client, verify: (MatchSnapshot) -> Unit = {}) {
            await("real game rejection or connection close") {
                client.checkReader()
                verify(it)
                client.rejected.get() || client.closed.get()
            }
        }
    }

    private data class Frame(val kind: Int, val body: ByteArray)

    private class Client(port: Int) : AutoCloseable {
        private val socket = Socket().apply { connect(InetSocketAddress("127.0.0.1", port), 5_000); soTimeout = 15_000 }
        private val output = DataOutputStream(socket.getOutputStream())
        private val frames = ArrayBlockingQueue<Frame>(128)
        private val failure = AtomicReference<Throwable?>()
        val closed = AtomicBoolean()
        val rejected = AtomicBoolean()
        val receivedWorld = AtomicBoolean()
        private val reader = Thread({
            try {
                val input = DataInputStream(socket.getInputStream())
                while (!socket.isClosed) {
                    val size = input.readInt()
                    check(size in 0..1024 * 1024) { "Invalid official packet length" }
                    val kind = input.readInt()
                    val bytes = input.readNBytes(size)
                    check(bytes.size == size) { "Truncated official packet" }
                    when (kind) {
                        108 -> {
                            val ping = DataInputStream(bytes.inputStream()).readLong()
                            send(109) { writeLong(ping); writeByte(1); writeByte(60) }
                        }
                        35 -> {
                            // Native resync payload contains two ticks, rates and a gameSave block.
                            DataInputStream(bytes.inputStream()).use { data ->
                                data.readByte(); val tick = data.readInt(); data.readInt()
                                data.readFloat(); data.readFloat(); data.readBoolean()
                                check(!data.readBoolean() && data.readUTF() == "gameSave")
                                val length = data.readInt()
                                check(tick > 0 && length > 0 && data.available() == length)
                                receivedWorld.set(true)
                            }
                        }
                        150, 111 -> rejected.set(true)
                        161 -> check(frames.offer(Frame(kind, bytes))) { "Probe response queue full" }
                    }
                }
            } catch (_: EOFException) {
                closed.set(true)
            } catch (_: SocketException) {
                closed.set(true)
            } catch (error: Throwable) {
                if (!socket.isClosed) failure.set(error)
            } finally { closed.set(true) }
        }, "authenticated-engine-socket-reader").apply { isDaemon = true; start() }

        @Synchronized fun send(kind: Int, body: DataOutputStream.() -> Unit) {
            val payload = ByteArrayOutputStream().also { buffer -> DataOutputStream(buffer).use(body) }.toByteArray()
            output.writeInt(payload.size); output.writeInt(kind); output.write(payload); output.flush()
        }

        fun next(kind: Int): Frame? = frames.poll()?.also { check(it.kind == kind) }
        fun checkReader() { failure.get()?.let { throw IllegalStateException("Official socket reader failed", it) } }
        fun checkHealthy() { checkReader(); check(!closed.get() && !rejected.get()) { "Expected live game socket was rejected or closed" } }
        override fun close() { socket.close(); reader.join(1_000) }
    }

    private fun field(owner: Any, name: String): Any = requireNotNull(
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner),
    )

    private fun freeGamePort(): Int {
        repeat(32) {
            try {
                val candidate = ThreadLocalRandom.current().nextInt(20_000, 49_000)
                return ServerSocket(candidate).use { tcp ->
                    DatagramSocket(null).use { udp -> udp.bind(InetSocketAddress(tcp.localPort)); tcp.localPort }
                }
            } catch (_: java.net.BindException) { }
        }
        error("No isolated TCP+UDP port available")
    }
}
