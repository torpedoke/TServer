package tserver.launcher.modsync

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.OperationResult
import tserver.game.EnginePhase
import tserver.headless.official115.Official115Adapter
import tserver.headless.official115.Official115RuntimeHome

/** Isolated JVM: official singleton, writable assets and listener never touch an existing server. */
class DirectModSyncEngineTest {
    @Test
    fun `real official accept serves Direct and still admits an ordinary game socket`(@TempDir temporary: Path) {
        val output = runProbe(temporary, officialGameFixture())
        assertTrue(output.contains("REAL_DIRECT_ENGINE_OK"), output)
        assertTrue(output.contains("Accepted new connection id:"), output)
        assertTrue(output.contains("REAL_SYNC_SLOT_OK"), output)
        assertTrue(output.contains("txjsmd2_<redacted>"), output)
        assertFalse(output.contains("txjsmd2_" + "a".repeat(64)), "Lease credential leaked to official log")
    }

    @Test
    fun `real configured heavy mod opens lobby and publishes its Direct manifest`(@TempDir temporary: Path) {
        val modsDirectory = System.getenv("TSERVER_TEST_MODS_DIR")?.takeIf(String::isNotBlank)
        val modId = System.getenv("TSERVER_TEST_MOD_ID")?.takeIf(String::isNotBlank)
        assumeTrue(modsDirectory != null || modId != null, "Optional real Mod fixture unavailable")
        requireNotNull(modsDirectory) { "TSERVER_TEST_MODS_DIR is required with TSERVER_TEST_MOD_ID" }
        requireNotNull(modId) { "TSERVER_TEST_MOD_ID is required with TSERVER_TEST_MODS_DIR" }
        val mods = Path.of(modsDirectory).toAbsolutePath().normalize()
        assertTrue(Files.isDirectory(mods), "Real Mod fixture root is unavailable")
        assertTrue(modId.matches(Regex("[a-z][a-z0-9_-]{0,63}")), "Invalid real Mod fixture ID")
        val output = runProbe(temporary, officialGameFixture(), mods, modId)
        assertTrue(output.contains("REAL_HEAVY_MOD_ENGINE_OK"), output)
        assertTrue(output.contains("REAL_HEAVY_MOD_DESTROY_OK"), output)
    }

    private fun officialGameFixture(): Path {
        val game = listOfNotNull(System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
            Path.of("D:/APP/Steam/steamapps/common/Rusted Warfare"))
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
        assumeTrue(game != null, "Official engine fixture unavailable")
        return requireNotNull(game).toAbsolutePath().normalize()
    }

    private fun runProbe(temporary: Path, game: Path, modsDirectory: Path? = null, modId: String? = null): String {
        val home = Files.createDirectory(temporary.resolve("home")).toAbsolutePath()
        Official115RuntimeHome.prepare(game, home, linkStaticResources = false)
        val classpath = (listOf<Class<*>>(
            DirectModSyncEngineProbe::class.java, ModSyncService::class.java, Official115Adapter::class.java,
            OperationResult::class.java, tserver.room.RoomRef::class.java,
            tserver.runtime.room.RoomAdmissionLedger::class.java,
            kotlin.Unit::class.java, com.google.gson.Gson::class.java,
        ) + listOf("org.objectweb.asm.ClassReader", "org.objectweb.asm.tree.ClassNode").map(Class<*>::forName))
            .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }.distinct().joinToString(java.io.File.pathSeparator)
        val log = temporary.resolve("probe.log")
        val command = mutableListOf(Path.of(System.getProperty("java.home"), "bin/java").toString(),
            "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
            "-cp", classpath, DirectModSyncEngineProbe::class.java.name, game.toString())
        if (modsDirectory != null) command += listOf(modsDirectory.toString(), requireNotNull(modId))
        val process = ProcessBuilder(command)
            .directory(home.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            // A real Mod startup may use the full five-minute startup budget, plus packing and cleanup.
            val waitSeconds = if (modsDirectory == null) 90L else TimeUnit.MINUTES.toSeconds(8)
            assertTrue(process.waitFor(waitSeconds, TimeUnit.SECONDS), "Engine probe timed out: ${Files.readAllBytes(log).toString(Charsets.UTF_8)}")
            val output = Files.readAllBytes(log).toString(Charsets.UTF_8)
            assertEquals(0, process.exitValue(), output)
            return output
        } finally {
            if (process.isAlive) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
        }
    }
}

object DirectModSyncEngineProbe {
    @JvmStatic
    fun main(arguments: Array<String>) {
        val modId = arguments.getOrNull(2)
        var adapter: Official115Adapter? = null
        var service: ModSyncService? = null
        var succeeded = false
        try {
            require(arguments.size == 1 || arguments.size == 3) { "Expected game directory and optional Mod root/ID" }
            // The official lobby opens both transports; an ephemeral TCP port can already be in UDP use.
            val port = freeGamePort()
            val cache = Path.of("").toAbsolutePath().resolve("sync-cache")
            val sync = ModSyncService(ModSyncConfiguration(httpEnabled = false), port, cache)
            service = sync
            val engine = Official115Adapter(Path.of(arguments.first()), listenPort = port,
                modsDir = arguments.getOrNull(1)?.let(Path::of), enabledMods = setOfNotNull(modId))
            adapter = engine
            val calls = AtomicInteger()
            val admission = java.util.concurrent.atomic.AtomicReference<tserver.runtime.room.RoomAdmissionLedger?>()
            engine.setRegistrationAdmission(object : tserver.game.RegistrationAdmission {
                private fun policy() = admission.get()?.let { tserver.runtime.room.LedgerRegistrationAdmission(it) }
                override fun beforeRegister(connection: tserver.room.ConnectionId, query: String?) = policy()?.beforeRegister(connection, query)
                override fun registered(connection: tserver.room.ConnectionId) = policy()?.registered(connection) == true
                override fun closed(connection: tserver.room.ConnectionId) { policy()?.closed(connection) }
                override fun addExistingSlot(action: () -> Boolean) = policy()?.addExistingSlot(action) == true
            })
            engine.setDirectModSync(object : tserver.headless.official115.Official115DirectModSyncHandler {
                override fun handle(socket: Socket) { calls.incrementAndGet(); sync.serveDirect(socket) }
                override fun handleV2(socket: Socket) = sync.serveDirectV2(socket)
            })
            check(engine.load() == OperationResult.Accepted) { "Official engine load failed" }
            check(engine.openLobby() == OperationResult.Accepted) { "Official lobby open failed" }
            val report = engine.report()
            check(report.phase == EnginePhase.LOBBY) { "Official engine did not enter LOBBY" }
            val checksum = requireNotNull(engine.unitsChecksum()) { "Official lobby checksum unavailable" }
            val exports = requireNotNull(engine.modExports()) { "Official lobby Mod exports unavailable" }
            check(exports.map { it.id }.toSet() == setOfNotNull(modId)) { "Loaded Mod exports differ from requested content" }
            exports.forEach { export ->
                check(export.directory.toRealPath().startsWith(Path.of("").toRealPath())) { "Mod export escaped isolated home" }
                check(Files.isRegularFile(export.directory.resolve("mod-info.txt"))) { "Loaded Mod metadata unavailable" }
                export.verify()
            }
            val scope = "${report.sessionId.value}:${report.generation.value}"
            val ledger = tserver.runtime.room.RoomAdmissionLedger(
                tserver.room.RoomRef(tserver.room.ServerRef(tserver.room.ClusterId("test"), tserver.room.ServerId("test")), tserver.room.RoomInstanceId("test")),
                tserver.room.CompatibilityKey("176", "fixture"), tserver.room.RedirectEndpoint("127.0.0.1", port), engine.admissionCapacity()!!,
                accepting = true, mode = tserver.room.AdmissionMode.OPEN)
            admission.set(ledger); sync.attachAdmission(ledger)
            sync.observe(scope, true, exports.map { SyncSource(it.name, it.directory, it::verify) }, checksum.toLong())
            val packDeadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
            while (sync.status()["status"] == "preparing" && System.nanoTime() < packDeadline) Thread.sleep(25)
            check(sync.status()["status"] == "ready") { "Real Mod artifact packing did not become ready: ${sync.status()}" }
            fun manifest(version: Int = 1): List<ProbeModDescriptor> {
                Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                    socket.soTimeout = 5_000
                    DataOutputStream(socket.getOutputStream()).apply {
                        write("TXJSMD$version\n".toByteArray(Charsets.US_ASCII)); writeInt(0); writeInt(1); flush()
                    }
                    val input = DataInputStream(socket.getInputStream())
                    val size = input.readInt()
                    check(size in 0..1024 * 1024) { "Invalid real Direct manifest size" }
                    check(input.readInt() == 2) { "Expected MANIFEST" }
                    val bytes = input.readNBytes(size)
                    check(bytes.size == size) { "Truncated real Direct manifest" }
                    val payload = DataInputStream(bytes.inputStream())
                    fun string(): String {
                        val length = payload.readInt()
                        check(length in 0..64 * 1024)
                        val text = payload.readNBytes(length)
                        check(text.size == length)
                        return text.toString(Charsets.UTF_8)
                    }
                    check(payload.readInt() == version)
                    check(string() == "176")
                    check(string() == scope)
                    check(string() == "ready")
                    check(payload.readBoolean())
                    check(payload.readLong() == checksum.toLong()) { "Direct manifest checksum differs from loaded units" }
                    val count = payload.readInt()
                    check(count == exports.size) { "Direct manifest omitted loaded Mod" }
                    val descriptors = List(count) {
                        val name = string()
                        val fileBytes = payload.readLong()
                        val hash = payload.readNBytes(32)
                        check(fileBytes > 0 && hash.size == 32)
                        ProbeModDescriptor(name, fileBytes, java.util.HexFormat.of().formatHex(hash))
                    }
                    check(descriptors.map { it.name }.toSet() == exports.map { it.name }.toSet()) { "Direct manifest names differ from real Mod exports" }
                    check(payload.read() == -1) { "Trailing Direct manifest payload" }
                    check(input.read() == -1)
                    return descriptors
                }
            }
            val descriptors = manifest()
            if (modId != null) {
                check(descriptors == manifest(2)) { "Direct v1/v2 expose different real Mod content" }
                descriptors.forEach { descriptor ->
                    val artifact = cache.resolve("${descriptor.sha256}.rwmod")
                    check(Files.size(artifact) == descriptor.size) { "Direct descriptor size differs from packed real Mod" }
                    val digest = MessageDigest.getInstance("SHA-256")
                    Files.newInputStream(artifact).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                    }
                    check(java.util.HexFormat.of().formatHex(digest.digest()) == descriptor.sha256) { "Direct descriptor hash differs from packed real Mod" }
                }
                println("REAL_HEAVY_MOD_ENGINE_OK")
            } else {
                Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                    // A valid original frame envelope with an unknown type reaches the official parser.
                    DataOutputStream(socket.getOutputStream()).apply { writeInt(0); writeInt(999); flush() }
                    Thread.sleep(200)
                }
                manifest()
                check(calls.get() == 2) { "Ordinary connection entered Direct handler" }
                RealLeaseEngineExercise.run(engine, sync, ledger, port, scope)
                println("REAL_DIRECT_ENGINE_OK")
            }
            succeeded = true
        } catch (error: Throwable) { error.printStackTrace() }
        finally {
            try { adapter?.let {
                check(it.destroy() == OperationResult.Accepted) { "Engine cleanup failed" }
                check(it.report().phase == EnginePhase.DESTROYED) { "Engine remained active after cleanup" }
            } }
            catch (error: Throwable) { error.printStackTrace(); succeeded = false }
            try { service?.close() } catch (error: Throwable) { error.printStackTrace(); succeeded = false }
            if (succeeded && modId != null) println("REAL_HEAVY_MOD_DESTROY_OK")
        }
        kotlin.system.exitProcess(if (succeeded) 0 else 1)
    }

    private data class ProbeModDescriptor(val name: String, val size: Long, val sha256: String)

    private fun freeGamePort(): Int {
        repeat(32) {
            try {
                // Windows can allocate sequential ephemeral TCP ports inside an excluded UDP range.
                val candidate = java.util.concurrent.ThreadLocalRandom.current().nextInt(20_000, 49_000)
                return ServerSocket(candidate).use { tcp ->
                    DatagramSocket(null).use { udp ->
                        udp.bind(InetSocketAddress(tcp.localPort))
                        tcp.localPort
                    }
                }
            } catch (_: java.net.BindException) { /* Try another independently allocated TCP port. */ }
        }
        error("No free TCP+UDP game test port")
    }
}

private object RealLeaseEngineExercise {
    fun run(engine: Official115Adapter, sync: ModSyncService, ledger: tserver.runtime.room.RoomAdmissionLedger, port: Int, scope: String) {
        val capacity = engine.admissionCapacity()!!
        fun addAi() = engine.applyLobbyAction(tserver.game.LobbyRequest(tserver.game.RoomActor.Server,
            engine.report().generation, tserver.game.LobbyAction.AddAi))
        repeat(capacity - 1) { check(addAi() == OperationResult.Accepted) { "Unable to prepare real AI occupancy" } }
        val token = ByteArray(32) { 0xaa.toByte() }
        fun lease(kind: Int): String {
            Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                socket.soTimeout = 5_000
                val payload = java.io.ByteArrayOutputStream().also { out -> DataOutputStream(out).apply {
                    val bytes = scope.toByteArray(); writeInt(bytes.size); write(bytes); write(token)
                } }.toByteArray()
                DataOutputStream(socket.getOutputStream()).apply {
                    write("TXJSMD2\n".toByteArray()); writeInt(payload.size); writeInt(kind); write(payload); flush()
                }
                val input = DataInputStream(socket.getInputStream())
                input.readInt(); check(input.readInt() == 7) { "Expected real lease response" }
                check(input.readNBytes(input.readInt()).toString(Charsets.UTF_8) == scope)
                input.readLong(); input.readLong()
                return input.readNBytes(input.readInt()).toString(Charsets.UTF_8)
            }
        }
        check(lease(6) == "reserved")
        check(addAi() is OperationResult.Rejected) { "AI stole the reserved engine slot" }
        check(sync.guardStart { error("Start must remain gated") } is OperationResult.Rejected)
        val runtime = Official115Adapter::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(engine)
        val network = runtime.javaClass.getDeclaredField("network").apply { isAccessible = true }.get(runtime)
        val game = runtime.javaClass.getDeclaredField("engine").apply { isAccessible = true }.get(runtime)
        fun send(socket: Socket, kind: Int, body: DataOutputStream.() -> Unit) {
            val bytes = java.io.ByteArrayOutputStream().also { DataOutputStream(it).use(body) }.toByteArray()
            DataOutputStream(socket.getOutputStream()).apply { writeInt(bytes.size); writeInt(kind); write(bytes); flush() }
        }
        fun packet(socket: Socket): Pair<Int, DataInputStream> {
            val input = DataInputStream(socket.getInputStream())
            val size = input.readInt(); check(size in 0..1024 * 1024)
            val kind = input.readInt()
            return kind to DataInputStream(input.readNBytes(size).inputStream())
        }
        fun register(socket: Socket, query: String?, name: String) {
            socket.soTimeout = 5_000
            send(socket, 160) {
                writeUTF("com.corrodinggames.rts"); writeInt(4); writeInt(176); writeInt(2)
                writeBoolean(query != null); if (query != null) writeUTF(query)
                writeUTF(name); writeUTF("en"); writeUTF("")
            }
            var reply = packet(socket)
            while (reply.first != 161) reply = packet(socket)
            val data = reply.second
            data.readUTF(); data.readInt(); data.readInt(); data.readInt(); data.readUTF(); data.readUTF()
            val challenge = data.readInt(); val challenge2 = data.readInt()
            send(socket, 110) {
                writeUTF("com.corrodinggames.rts"); writeInt(5); writeInt(176)
                writeInt(game.javaClass.getMethod("c", Boolean::class.javaPrimitiveType).invoke(game, true) as Int)
                writeUTF(name); writeBoolean(false)
                writeUTF(game.javaClass.getMethod("l").invoke(game) as String)
                writeUTF(java.util.UUID.randomUUID().toString())
                writeInt(engine.unitsChecksum()!!)
                writeUTF(network.javaClass.getMethod("g", Int::class.javaPrimitiveType).invoke(network, challenge) as String)
                writeUTF(network.javaClass.getMethod("h", Int::class.javaPrimitiveType).invoke(network, challenge2) as String)
            }
        }
        Socket(InetAddress.getLoopbackAddress(), port).use { ordinary ->
            register(ordinary, null, "LegacyPlayer")
            var rejection = packet(ordinary).first
            while (rejection != 150 && rejection != 111) rejection = packet(ordinary).first
            check(engine.snapshot().players.none { it.remoteHuman }) { "Legacy player stole the reserved slot" }
        }
        Socket(InetAddress.getLoopbackAddress(), port).use { owner ->
            register(owner, "txjsmd2_" + "a".repeat(64), "LeaseOwner")
            var state = lease(8)
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (state != "admitted" && System.nanoTime() < until) { Thread.sleep(20); state = lease(8) }
            check(state == "admitted") { "Real packet110 did not redeem sync slot" }
            check(engine.snapshot().players.count { it.remoteHuman && it.connected } == 1)
        }
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (ledger.capacitySnapshot().available == 0 && System.nanoTime() < until) Thread.sleep(20)
        check(ledger.capacitySnapshot().available == 1) { "Real close did not release admitted slot" }
        println("REAL_SYNC_SLOT_OK")
    }
}
