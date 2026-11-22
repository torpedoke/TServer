package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.Plugin
import tserver.api.PluginApiLevel
import tserver.api.policy.ConnectionAdmissionStage
import tserver.game.*
import tserver.headless.official115.Official115Adapter
import tserver.headless.official115.Official115RuntimeHome
import tserver.plugins.fixedteams.FixedTeamsPlugin
import tserver.room.*
import tserver.runtime.GameSession
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.command.*
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.room.*
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** Native capacity, AddAi receipt identity, Move and team readback; no live server or client is touched. */
class FixedSlotAiOfficialEngineTest {
    @Test fun realSlotRuleAndBootstrapReachTheEngine(@TempDir temporary: Path) {
        val game = System.getenv("TSERVER_GAME_DIR")?.let(Path::of)?.toAbsolutePath()
            ?: Path.of("../dist/dev/tserver/engine/official115").toAbsolutePath()
        assumeTrue(Files.isRegularFile(game.resolve("game-lib.jar")) && Files.isDirectory(game.resolve("libs")),
            "Official engine fixture unavailable")
        val home = Files.createDirectory(temporary.resolve("home")).toAbsolutePath()
        Official115RuntimeHome.prepare(game, home, linkStaticResources = false)
        val plugins = Files.createDirectories(home.resolve("plugins"))
        writePlugin(plugins.resolve("tserver-fixed-teams.jar"))
        val classpath = (listOf<Class<*>>(FixedSlotAiOfficialEngineProbe::class.java, RoomSpecConfiguration::class.java,
            GameSession::class.java, Official115Adapter::class.java, OperationResult::class.java, Plugin::class.java,
            RoomRef::class.java, kotlin.Unit::class.java, com.google.gson.Gson::class.java) +
            listOf("org.objectweb.asm.ClassReader", "org.objectweb.asm.tree.ClassNode").map(Class<*>::forName))
            .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }.distinct().joinToString(java.io.File.pathSeparator)
        val log = temporary.resolve("engine.log")
        val process = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
            "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", classpath,
            FixedSlotAiOfficialEngineProbe::class.java.name, game.toString())
            .directory(home.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(150, TimeUnit.SECONDS), "Native fixed-slot probe timed out: " + Files.readString(log))
            val output = Files.readString(log)
            val evidence = Path.of("build/reports/fixed-slot-ai-engine.log")
            Files.createDirectories(evidence.parent)
            Files.writeString(evidence, output)
            assertEquals(0, process.exitValue(), output)
            assertTrue(output.contains("REAL_FIXED_SLOT_AI_OK"), output)
        } finally {
            if (process.isAlive) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
        }
    }

    private fun writePlugin(destination: Path) {
        val classes = Path.of(FixedTeamsPlugin::class.java.protectionDomain.codeSource.location.toURI())
        if (Files.isRegularFile(classes)) { Files.copy(classes, destination); return }
        JarOutputStream(Files.newOutputStream(destination)).use { jar ->
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            jar.write(("id=tserver-fixed-teams\nname=Fixed Teams\nversion=0.1.0\nauthor=Test\n" +
                "api-version=" + PluginApiLevel.CURRENT + "\nmain=tserver.plugins.fixedteams.FixedTeamsPlugin\n" +
                "host-capabilities.required=core.room.automation,core.commands\n" +
                "room.policy.providers.start_gates=tserver-fixed-teams:fixed-teams\n" +
                "room.policy.providers.connection_admission=tserver-fixed-teams:bootstrap-ai\n").toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            val packageRoot = classes.resolve("tserver/plugins/fixedteams")
            Files.walk(packageRoot).use { files ->
                files.filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }.forEach { file ->
                    jar.putNextEntry(JarEntry(classes.relativize(file).toString().replace('\\', '/')))
                    Files.copy(file, jar); jar.closeEntry()
                }
            }
        }
    }
}

object FixedSlotAiOfficialEngineProbe {
    @JvmStatic fun main(arguments: Array<String>) {
        val home = Path.of("").toAbsolutePath()
        val directory = home.resolve("plugins")
        val data = Files.createDirectories(directory.resolve("tserver-fixed-teams"))
        // 0-based: slot 1 is the independent AI; remaining twelve seats are six human pairs.
        val teams = mapOf(0 to 0, 7 to 0, 1 to 1, 2 to 2, 8 to 2, 3 to 3, 9 to 3,
            4 to 4, 10 to 4, 5 to 5, 11 to 5, 6 to 6, 12 to 6)
        Files.writeString(data.resolve("fixed-teams.properties"),
            "enabled=true\nlockTeams=true\nbootstrapAiSlot=1\n" + teams.entries.joinToString("") { "slot.${it.key}=${it.value}\n" })
        val catalog = PluginCatalog.scan(directory)
        val spec = RoomSpecConfiguration.resolve(RoomSpecConfiguration.parse(Properties().apply {
            setProperty("room.spec.writers.teams", "tserver-fixed-teams")
            setProperty("room.spec.writers.members", "tserver-fixed-teams")
            setProperty("room.spec.policies.start_gates", "tserver-fixed-teams:fixed-teams")
            setProperty("room.spec.policies.connection_admission", "tserver-fixed-teams:bootstrap-ai")
        }), catalog)
        lateinit var adapter: Official115Adapter
        lateinit var session: GameSession
        lateinit var ledger: RoomAdmissionLedger
        lateinit var composed: ComposedGameRoom
        val server = ServerRef(ClusterId("test"), ServerId("fixed-slots"))
        fun buildRoom() = ComposedGameRoom(server, { RoomRef(server, RoomInstanceId(UUID.randomUUID().toString())) },
            OfficialRoomMode.GAME, OfficialRoomFactory { ref, _ ->
                adapter = Official115Adapter(Path.of(arguments.single()), listenPort = freePort(), requestedCapacity = 13)
                val policies = requireNotNull(composed.roomPolicyRuntime)
                val admission = requireNotNull(composed.connectionAdmissionRuntime)
                ledger = RoomAdmissionLedger(ref, CompatibilityKey("official115", "fixture"),
                    RedirectEndpoint("127.0.0.1", 5123), 13, accepting = false, mode = AdmissionMode.OPEN)
                adapter.setRegistrationAdmission(LedgerRegistrationAdmission(ledger, admission))
                session = GameSession(GamePorts(adapter, adapter, adapter, adapter, adapter), policyRuntime = policies)
                HostedGameRoom(session, home, catalog, roomRef = ref, policyRuntime = policies, connectionAdmission = admission)
            }, ComposedRoomPlugins(directory, catalog, setOf("tserver-fixed-teams"), resolvedSpec = spec),
            deferredRegistrationSupported = true)
        fun ai() = adapter.snapshot().players.filter { it.connected && it.ai == true && it.spectator == false }
        fun publishCapacity() = ledger.publish(composed.admissionOpen() && session.admissionPolicyAllows(), ai().size)
        fun step() { composed.step(); publishCapacity() }
        fun command(text: String): CommandMessage {
            val replies = mutableListOf<CommandMessage>()
            val commands = requireNotNull(composed.hosted).commands
            val accepted = commands.dispatcher.submit(text, CommandInvocation(CommandSource.Console,
                CommandScope(adapter.report().sessionId, adapter.report().generation), CommandReply { replies += it }))
            commands.dispatcher.drain()
            return replies.lastOrNull() ?: accepted
        }
        fun settle(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            do {
                step()
                val status = command("fixedteams").text
                check(!status.contains("执行待人工核验=true")) { status }
                if (condition()) { repeat(8) { step() }; return }
                Thread.sleep(5)
            } while (System.nanoTime() < deadline)
            error("Fixed-slot rule did not settle: " + command("fixedteams") + "; roster=" + adapter.snapshot())
        }
        fun addAi() = check(adapter.applyLobbyAction(LobbyRequest(RoomActor.Server, adapter.report().generation,
            LobbyAction.AddAi)) == OperationResult.Accepted)
        fun remove(player: PlayerView) = check(adapter.applyLobbyAction(LobbyRequest(RoomActor.Server, adapter.report().generation,
            LobbyAction.RemoveAi(LobbyMemberReference(player.id, player.joinSequence, player.slot)))) == OperationResult.Accepted)
        var success = false
        composed = buildRoom()
        try {
            check(composed.open() == OperationResult.Accepted)
            // Room-wide admission must remain open for AddAi; applicant policy blocks only client registration.
            check(session.admissionPolicyAllows()) { "Bootstrap closed the room ledger and would deadlock AddAi" }
            val admission = requireNotNull(composed.connectionAdmissionRuntime)
            val earlyRequest = ConnectionAdmissionRequest("early-arrival", admission.room,
                connection = ConnectionRef(admission.room, ConnectionId("early-client")), stage = ConnectionAdmissionStage.DIRECT)
            admission.submit(earlyRequest); repeat(2) { composed.stepConnectionAdmission() }
            check(admission.status(earlyRequest.requestId)?.state == ConnectionAdmissionState.DENIED) {
                "Applicant policy allowed a client before AI initialization: " + admission.status(earlyRequest.requestId)
            }
            settle { ai().size == 1 && ai().single().slot == 1 && ai().single().team == LobbyTeam.Fixed(1) &&
                adapter.snapshot().teamsLocked == true && session.admissionPolicyAllows() }
            val readyRequest = ConnectionAdmissionRequest("ready-arrival", admission.room,
                connection = ConnectionRef(admission.room, ConnectionId("ready-client")), stage = ConnectionAdmissionStage.DIRECT)
            admission.submit(readyRequest); repeat(2) { composed.stepConnectionAdmission() }
            check(admission.status(readyRequest.requestId)?.state == ConnectionAdmissionState.ALLOWED) {
                "Bootstrap did not release applicant admission: " + admission.status(readyRequest.requestId)
            }
            admission.cancel(readyRequest.requestId)
            val firstSession = adapter.report().sessionId
            val firstAi = ai().single().id
            check(adapter.admissionCapacity() == 13)
            check(adapter.snapshot().lobbyRules?.capacity == 13)
            repeat(64) { step() }
            check(ai().single().id == firstAi) { "Repeated observations created more AI" }
            // Exercise all thirteen native slots with AI stand-ins. Real human client joining is a separate acceptance check.
            repeat(12) { addAi(); step() }
            settle { ai().size == 13 && ai().all { it.team == LobbyTeam.Fixed(teams.getValue(it.slot)) } }
            check(ai().map { it.slot }.toSet() == (0..12).toSet()) { "Configured capacity did not reach native table" }
            val pairs = ai().groupingBy { it.team }.eachCount()
            check(pairs[LobbyTeam.Fixed(1)] == 1 && pairs.filterKeys { it != LobbyTeam.Fixed(1) }.values.all { it == 2 })
            println("NATIVE_SLOT_MAPPING " + ai().sortedBy { it.slot }.joinToString { "${it.slot + 1}:${(it.team as LobbyTeam.Fixed).index + 1}" })
            val survivorTeams = ai().filter { it.slot != 12 }.associate { it.id to it.team }
            remove(ai().single { it.slot == 12 }); repeat(16) { step() }
            check(ai().associate { it.id to it.team } == survivorTeams) { "Departure reshuffled survivors" }
            addAi(); settle { ai().size == 13 && ai().single { it.slot == 12 }.team == LobbyTeam.Fixed(6) }
            remove(ai().single { it.slot == 1 }); repeat(64) { step() }
            check(ai().size == 12 && ai().none { it.slot == 1 }) { "Bootstrap AI respawned after removal" }
            check(session.startMatch() is OperationResult.Rejected) { "Missing configured AI did not block start" }
            // New host lifetime may initialize once again; no assumptions about a reusable worker RoomRef.
            check(composed.close() == OperationResult.Accepted)
            composed = buildRoom()
            check(composed.open() == OperationResult.Accepted)
            settle { ai().size == 1 && ai().single().slot == 1 && ai().single().team == LobbyTeam.Fixed(1) && session.admissionPolicyAllows() }
            check(adapter.report().sessionId != firstSession)
            repeat(32) { step() }
            check(ai().size == 1)
            success = true
        } catch (error: Throwable) { error.printStackTrace() }
        finally {
            try { check(composed.close() == OperationResult.Accepted) }
            catch (error: Throwable) { error.printStackTrace(); success = false }
        }
        if (success) println("REAL_FIXED_SLOT_AI_OK")
        kotlin.system.exitProcess(if (success) 0 else 1)
    }

    private fun freePort(): Int {
        repeat(32) {
            try {
                val port = java.util.concurrent.ThreadLocalRandom.current().nextInt(20_000, 49_000)
                return ServerSocket(port).use { tcp -> DatagramSocket(null).use { udp ->
                    udp.bind(InetSocketAddress(tcp.localPort)); tcp.localPort
                } }
            } catch (_: java.net.BindException) { }
        }
        error("No free native TCP/UDP test port")
    }
}