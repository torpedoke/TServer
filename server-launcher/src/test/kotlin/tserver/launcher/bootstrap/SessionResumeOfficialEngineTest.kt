package tserver.launcher.bootstrap

import java.io.*
import java.net.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.*
import tserver.headless.official115.Official115Adapter
import tserver.headless.official115.Official115RuntimeHome
import tserver.room.*
import tserver.runtime.GameSession
import tserver.runtime.room.*

class SessionResumeOfficialEngineTest {
    @Test fun `standalone real engine restores credential owner and rejects takeover and replay`(@TempDir temporary: Path) {
        val game = listOfNotNull(System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
            Path.of("../dist/dev/tserver/engine/official115"), Path.of("dist/dev/tserver/engine/official115"))
            .map { it.toAbsolutePath().normalize() }.firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) }
        assumeTrue(game != null, "Official engine fixture unavailable")
        val home = Files.createDirectory(temporary.resolve("home"))
        Official115RuntimeHome.prepare(requireNotNull(game), home, linkStaticResources = false)
        val classes = listOf(SessionResumeOfficialEngineProbe::class.java, Official115Adapter::class.java,
            OperationResult::class.java, RoomRef::class.java, RoomAdmissionLedger::class.java,
            tserver.api.AuthenticatedAccount::class.java, kotlin.Unit::class.java,
            Class.forName("org.objectweb.asm.ClassReader"), Class.forName("org.objectweb.asm.tree.ClassNode"))
        val cp = classes.map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }.distinct().joinToString(File.pathSeparator)
        val log = temporary.resolve("resume-probe.log")
        val process = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
            "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", cp,
            SessionResumeOfficialEngineProbe::class.java.name, game.toString())
            .directory(home.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "Probe timeout: ${Files.readString(log)}")
            val output = Files.readString(log)
            assertEquals(0, process.exitValue(), output)
            listOf("V3_REAL_CAPACITY_ENFORCED", "V3_REAL_START", "V3_REAL_TAKEOVER_REJECTED", "V3_REAL_RESUME_OK", "V3_REAL_REPLAY_REJECTED", "V3_REAL_DESTROY_OK").forEach { assertTrue(output.contains(it), output) }
        } finally { if (process.isAlive) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) } }
    }
}

object SessionResumeOfficialEngineProbe {
    @JvmStatic fun main(args: Array<String>) {
        var adapter: Official115Adapter? = null
        var okay = false
        try {
            val port = freePort()
            val engine = Official115Adapter(Path.of(args[0]), listenPort = port, requestedCapacity = 2,
                serverNamespace = "v3-probe-${UUID.randomUUID()}")
            adapter = engine
            val ref = RoomRef(ServerRef(ClusterId("v3"), ServerId("local")), RoomInstanceId("test"))
            val ledger = RoomAdmissionLedger(ref, CompatibilityKey("176", "plain"), RedirectEndpoint("127.0.0.1", port), 0, mode = AdmissionMode.OPEN)
            val resume = SessionResumeAuthority(ledger)
            engine.setRegistrationAdmission(LedgerRegistrationAdmission(ledger, resumeAuthority = resume))
            check(engine.load() == OperationResult.Accepted); check(engine.openLobby() == OperationResult.Accepted)
            val session = GameSession(engine.ports())
            val controller = StandaloneAdmissionController(ledger, session, engine::registrationCapacity, { true },
                resumeAuthority = resume, configuredCapacity = 2)
            Exercise(engine, ledger, resume, controller, port).run()
            controller.close()
            okay = true
        } catch (error: Throwable) { error.printStackTrace() }
        finally {
            try { check(adapter?.destroy() == OperationResult.Accepted); println("V3_REAL_DESTROY_OK") }
            catch (error: Throwable) { error.printStackTrace(); okay = false }
        }
        kotlin.system.exitProcess(if (okay) 0 else 1)
    }

    private class Exercise(val engine: Official115Adapter, val ledger: RoomAdmissionLedger,
        val resume: SessionResumeAuthority, val controller: StandaloneAdmissionController, val port: Int) {
        private val runtime = field(engine, "engine")
        private val native = field(runtime, "engine")
        private val network = field(runtime, "network")
        private val checksum = requireNotNull(engine.unitsChecksum())
        private val fingerprint = UUID.randomUUID().toString()
        private val otherFingerprint = UUID.randomUUID().toString()
        private fun tick(): MatchSnapshot {
            engine.drainConnectionEvents(); controller.step(); engine.pollDeferredRegistrations()
            return engine.snapshot()
        }
        private fun await(label: String, seconds: Long = 10, condition: (MatchSnapshot) -> Boolean): MatchSnapshot {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            do { val snapshot = tick(); if (condition(snapshot)) return snapshot; Thread.sleep(10) } while (System.nanoTime() < until)
            error("Timed out: $label; phase=${engine.report().phase}; status=${resume.status()}; capacity=${ledger.capacitySnapshot()}")
        }
        private fun online(snapshot: MatchSnapshot) = snapshot.players.filter { it.remoteHuman && it.connected }
        fun run() {
            tick()
            check(engine.registrationCapacity() == 10) // Official physical minimum, not the admission limit.
            check(ledger.capacitySnapshot().limit == 2)
            val scope = requireNotNull(resume.status().scope)
            ledger.publishSyncScope(scope)
            val syncToken = "ab".repeat(32)
            check(ledger.reserveSync(scope, syncToken) is RoomResult.Value)
            val owner = Client(port)
            try {
                register(owner, "txjsmd2_$syncToken", fingerprint)
                await("owner admission") { owner.healthy(); online(it).size == 1 && ledger.capacitySnapshot().pending == 0 }
                val grant = awaitGrant(scope, syncToken)
                check(grant.secret != syncToken)
                Client(port).use { guard ->
                    register(guard, null, otherFingerprint)
                    val lobby = await("guard admission") {
                        owner.healthy(); guard.healthy()
                        online(it).size == 2 && ledger.capacitySnapshot().pending == 0
                    }
                    check(ledger.capacitySnapshot() == RoomCapacity(2, 2, 0))
                    check(ledger.reserveSync(scope, "cd".repeat(32)) == RoomResult.Rejected(RoomFailure.FULL))
                    rejected(null, UUID.randomUUID().toString(), owner, guard)
                    check(ledger.capacitySnapshot() == RoomCapacity(2, 2, 0))
                    println("V3_REAL_CAPACITY_ENFORCED")
                    val maps = requireNotNull(engine.lobbyCatalog()).maps.filter { it.selection.type == LobbyMapType.SKIRMISH }
                    val map = maps.firstOrNull { it.selection.id.value.substringAfterLast('/').startsWith("[p2]") } ?: maps.first()
                    check(engine.applyLobbyAction(LobbyRequest(RoomActor.Server, lobby.generation,
                        LobbyAction.UpdateSettings(LobbySettingsPatch(map = map.selection)))) == OperationResult.Accepted)
                    check(controller.guardStart { engine.startMatch() } == OperationResult.Accepted)
                    val started = await("frozen match", 30) { owner.healthy(); guard.healthy(); resume.status().phase == "match" && it.startParticipants != null }
                    val original = started.startParticipants!!.single { it.clientFingerprint == fingerprint }
                    check(original.registrationConnection != null)
                    check(ledger.startInProgress())
                    println("V3_REAL_START")
                    owner.close()
                    await("owner disconnect") { guard.healthy(); online(it).size == 1 && ledger.capacitySnapshot().occupied == 1 }
                    rejected(null, fingerprint, guard)
                    rejected("txjsmd3r_${"ff".repeat(32)}", fingerprint, guard)
                    rejected("txjsmd3r_${grant.secret}", otherFingerprint, guard)
                    println("V3_REAL_TAKEOVER_REJECTED")
                    Client(port).use { restored ->
                        register(restored, "txjsmd3r_${grant.secret}", fingerprint)
                        val after = await("restored original") {
                            restored.healthy(); guard.healthy()
                            online(it).size == 2 && ledger.capacitySnapshot().pending == 0
                        }
                        check(ledger.capacitySnapshot() == RoomCapacity(2, 2, 0))
                        val player = online(after).single { it.clientFingerprint == fingerprint }
                        check(player.slot == original.slot && player.participantId == original.participantId)
                        check(player.registrationConnection != original.registrationConnection)
                        check(after.startFacts?.origin == started.startFacts?.origin)
                        println("V3_REAL_RESUME_OK")
                        rejected("txjsmd3r_${grant.secret}", fingerprint, guard, restored)
                        println("V3_REAL_REPLAY_REJECTED")
                    }
                    await("resumed disconnect") { guard.healthy(); online(it).size == 1 }
                    Client(port).use { restoredAgain ->
                        register(restoredAgain, "txjsmd3r_${grant.secret}", fingerprint)
                        await("second recovery") { restoredAgain.healthy(); guard.healthy(); online(it).size == 2 }
                    }
                }
            } finally { owner.close() }
        }
        private fun awaitGrant(scope: String, token: String): SessionResumeAuthority.Grant {
            var grant: SessionResumeAuthority.Grant? = null
            await("credential issue") { grant = (resume.issue(scope, token) as? RoomResult.Value)?.value; grant != null }
            return requireNotNull(grant)
        }
        private fun rejected(query: String?, fp: String, vararg protected: Client) {
            Client(port).use { client ->
                register(client, query, fp)
                await("rejection") { protected.forEach { it.healthy() }; client.rejected.get() || client.closed.get() }
            }
            await("rejection cleanup") { protected.forEach { it.healthy() }; ledger.capacitySnapshot().pending == 0 }
        }
        private fun register(client: Client, query: String?, fp: String) {
            tick()
            client.send(160) {
                writeUTF("com.corrodinggames.rts"); writeInt(4); writeInt(176); writeInt(2)
                writeBoolean(query != null); if (query != null) writeUTF(query)
                writeUTF("V3Player"); writeUTF("en"); writeUTF("")
            }
            var reply: ByteArray? = null
            await("preregistration") { client.checkReader(); reply = client.prereg.poll(); reply != null }
            val data = DataInputStream(requireNotNull(reply).inputStream())
            data.readUTF(); data.readInt(); data.readInt(); data.readInt(); data.readUTF(); data.readUTF()
            val challenge = data.readInt(); val challenge2 = data.readInt()
            client.send(110) {
                writeUTF("com.corrodinggames.rts"); writeInt(5); writeInt(176)
                writeInt(native.javaClass.getMethod("c", Boolean::class.javaPrimitiveType).invoke(native, true) as Int)
                writeUTF("V3Player"); writeBoolean(false); writeUTF(native.javaClass.getMethod("l").invoke(native) as String)
                writeUTF(fp); writeInt(checksum)
                writeUTF(network.javaClass.getMethod("g", Int::class.javaPrimitiveType).invoke(network, challenge) as String)
                writeUTF(network.javaClass.getMethod("h", Int::class.javaPrimitiveType).invoke(network, challenge2) as String)
            }
        }
    }

    private class Client(port: Int) : AutoCloseable {
        private val socket = Socket("127.0.0.1", port).apply { soTimeout = 15000 }
        private val output = DataOutputStream(socket.getOutputStream())
        val prereg = ArrayBlockingQueue<ByteArray>(4)
        val rejected = AtomicBoolean(); val closed = AtomicBoolean()
        private val failure = AtomicReference<Throwable?>()
        private val reader = Thread({
            try {
                val input = DataInputStream(socket.getInputStream())
                while (!socket.isClosed) {
                    val size = input.readInt(); check(size in 0..1024*1024); val kind = input.readInt()
                    val body = input.readNBytes(size); check(body.size == size)
                    when (kind) {
                        108 -> send(109) { writeLong(DataInputStream(body.inputStream()).readLong()); writeByte(1); writeByte(60) }
                        150, 111 -> rejected.set(true)
                        161 -> check(prereg.offer(body))
                    }
                }
            } catch (_: EOFException) { closed.set(true) } catch (_: SocketException) { closed.set(true) }
            catch (error: Throwable) { if (!socket.isClosed) failure.set(error) }
            finally { closed.set(true) }
        }, "v3-test-reader").apply { isDaemon = true; start() }
        @Synchronized fun send(kind: Int, body: DataOutputStream.() -> Unit) {
            val bytes = ByteArrayOutputStream().also { DataOutputStream(it).use(body) }.toByteArray()
            output.writeInt(bytes.size); output.writeInt(kind); output.write(bytes); output.flush()
        }
        fun checkReader() { failure.get()?.let { throw IllegalStateException("Probe socket reader failed", it) } }
        fun healthy() { checkReader(); check(!closed.get() && !rejected.get()) { "Protected socket disconnected" } }
        override fun close() { socket.close(); reader.join(1000) }
    }
    private fun field(owner: Any, name: String): Any = requireNotNull(owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner))
    private fun freePort(): Int {
        repeat(30) { try { return ServerSocket(0).use { tcp -> DatagramSocket(tcp.localPort).use { tcp.localPort } } } catch (_: BindException) { } }
        error("No free TCP/UDP port")
    }
}
