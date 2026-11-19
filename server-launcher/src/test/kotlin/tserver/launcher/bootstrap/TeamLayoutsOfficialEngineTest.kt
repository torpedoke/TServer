package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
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

/** Real official engine in a separate JVM, isolated writable assets and no public client connections. */
class TeamLayoutsOfficialEngineTest {
    @Test fun fourLayoutsAndPersistentRulesReachTheActualEngine(@TempDir temporary: Path) {
        val game = listOfNotNull(System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
            Path.of("../dist/dev/tserver/engine/official115"))
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
        assumeTrue(game != null, "未提供官方引擎目录，跳过可选隔离引擎测试")
        val home = Files.createDirectory(temporary.resolve("home")).toAbsolutePath()
        Official115RuntimeHome.prepare(requireNotNull(game), home, linkStaticResources = false)
        val pluginDir = Files.createDirectories(home.resolve("plugins"))
        writePlugin(pluginDir.resolve("tserver-fixed-teams.jar"))
        val classpath = (listOf<Class<*>>(TeamLayoutsOfficialEngineProbe::class.java, RoomSpecConfiguration::class.java, GameSession::class.java,
            Official115Adapter::class.java, OperationResult::class.java, Plugin::class.java,
            RoomRef::class.java, kotlin.Unit::class.java, com.google.gson.Gson::class.java) +
            listOf("org.objectweb.asm.ClassReader", "org.objectweb.asm.tree.ClassNode").map(Class<*>::forName))
            .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }.distinct().joinToString(java.io.File.pathSeparator)
        val log = temporary.resolve("engine.log")
        val process = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
            "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", classpath,
            TeamLayoutsOfficialEngineProbe::class.java.name, game.toAbsolutePath().toString())
            .directory(home.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "隔离编队引擎超时：" + Files.readString(log))
            val output = Files.readString(log)
            assertEquals(0, process.exitValue(), output)
            assertTrue(output.contains("REAL_TEAM_LAYOUTS_OK"), output)
        } finally {
            if (process.isAlive) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
        }
    }

    private fun writePlugin(destination: Path) {
        val classes = Path.of(FixedTeamsPlugin::class.java.protectionDomain.codeSource.location.toURI())
        if (Files.isRegularFile(classes)) {
            Files.copy(classes, destination)
            return
        }
        JarOutputStream(Files.newOutputStream(destination)).use { jar ->
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            jar.write(("id=tserver-fixed-teams\nname=Fixed Teams\nversion=0.1.0\nauthor=Test\n" +
                "api-version=" + PluginApiLevel.CURRENT + "\nmain=tserver.plugins.fixedteams.FixedTeamsPlugin\n" +
                "host-capabilities.required=core.room.automation,core.commands\n" +
                "room.policy.providers.start_gates=tserver-fixed-teams:fixed-teams\n").toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            val packageRoot = classes.resolve("tserver/plugins/fixedteams")
            Files.walk(packageRoot).use { files -> files.filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }.forEach { file ->
                jar.putNextEntry(JarEntry(classes.relativize(file).toString().replace('\\', '/')))
                Files.copy(file, jar); jar.closeEntry()
            } }
        }
    }
}

object TeamLayoutsOfficialEngineProbe {
    @JvmStatic fun main(arguments: Array<String>) {
        var room: ComposedGameRoom? = null
        var engine: Official115Adapter? = null
        var success = false
        try {
            val home = Path.of("").toAbsolutePath()
            val directory = home.resolve("plugins")
            val data = Files.createDirectories(directory.resolve("tserver-fixed-teams"))
            Files.writeString(data.resolve("fixed-teams.properties"), "enabled=false\nlockTeams=true\n")
            val catalog = PluginCatalog.scan(directory)
            val input = RoomSpecConfiguration.parse(Properties().apply {
                setProperty("room.spec.writers.teams", "tserver-fixed-teams")
                setProperty("room.spec.policies.start_gates", "tserver-fixed-teams:fixed-teams")
            })
            val spec = RoomSpecConfiguration.resolve(input, catalog)
            val adapter = Official115Adapter(Path.of(arguments.single()), listenPort = freePort())
            engine = adapter
            lateinit var session: GameSession
            val server = ServerRef(ClusterId("test"), ServerId("teams"))
            lateinit var composed: ComposedGameRoom
            composed = ComposedGameRoom(server, { RoomRef(server, RoomInstanceId(UUID.randomUUID().toString())) },
                OfficialRoomMode.GAME, OfficialRoomFactory { ref, _ ->
                    val policies = requireNotNull(composed.roomPolicyRuntime)
                    session = GameSession(GamePorts(adapter, adapter, adapter, adapter, adapter), policyRuntime = policies)
                    HostedGameRoom(session, home, catalog, roomRef = ref, policyRuntime = policies)
                }, ComposedRoomPlugins(directory, catalog, setOf("tserver-fixed-teams"), resolvedSpec = spec))
            room = composed
            check(composed.open() == OperationResult.Accepted) { "Cannot open isolated official room" }
            fun ai() = adapter.snapshot().players.filter { it.connected && it.ai == true && it.spectator == false }
            fun addAi() { check(adapter.applyLobbyAction(LobbyRequest(RoomActor.Server, adapter.report().generation,
                LobbyAction.AddAi)) == OperationResult.Accepted) { "Cannot add AI" } }
            repeat(8) { addAi() }
            check(ai().size == 8) { "Expected eight real AI entries: " + adapter.snapshot().players }
            fun command(text: String): CommandMessage {
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                do {
                    val replies = mutableListOf<CommandMessage>()
                    val commands = requireNotNull(composed.hosted).commands
                    val result = commands.dispatcher.submit(text, CommandInvocation(CommandSource.Console,
                        CommandScope(adapter.report().sessionId, adapter.report().generation), CommandReply { replies += it }))
                    commands.dispatcher.drain()
                    val reply = replies.lastOrNull() ?: result
                    // This throttle rejects before enqueue; retry only this known no-effect result.
                    if (reply.status != CommandStatus.BUSY || reply.text != "请求过于频繁") return reply
                    Thread.sleep(50)
                } while (System.nanoTime() < until)
                error("Command throttle did not recover within the probe budget")
            }
            fun settle() {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                var rounds = 0
                do {
                    composed.step()
                    val state = command("fixedteams").text
                    check(!state.contains("执行待人工核验=true")) { state }
                    check(!state.contains("编队未受理") && !state.contains("编队未完整完成")) { state }
                    if (++rounds >= 2 && !state.contains("已入队，等待")) return
                } while (System.nanoTime() < deadline)
                error("编队没有在预算内确认：" + command("fixedteams"))
            }
            settle()
            fun layout(name: String) {
                val reply = command("setteams " + name)
                check(reply.status == CommandStatus.ACCEPTED) { reply }
                settle()
                val status = command("fixedteams")
                check(status.text.contains("已应用=true")) { status }
            }
            layout("2t")
            check(ai().groupingBy { it.team }.eachCount().values.sorted() == listOf(4, 4))
            layout("3t")
            check(ai().groupingBy { it.team }.eachCount().values.sorted() == listOf(2, 3, 3))
            layout("ffa")
            check(ai().map { it.team }.toSet().size == 8)
            check(command("teammode 2v2v2v2").status == CommandStatus.ACCEPTED)
            settle()
            check(ai().groupingBy { it.team }.eachCount().values.sorted() == listOf(2, 2, 2, 2)) { command("fixedteams") }
            check(command("fixedteams").text.contains("满足开局编队条件=true")) { command("fixedteams") }
            check(adapter.snapshot().teamsLocked == true)
            val leaving = ai().last()
            check(adapter.applyLobbyAction(LobbyRequest(RoomActor.Server, adapter.report().generation,
                LobbyAction.RemoveAi(LobbyMemberReference(leaving.id, leaving.joinSequence, leaving.slot)))) == OperationResult.Accepted)
            val expected = ai().associate { it.id to it.team }
            settle()
            check(ai().associate { it.id to it.team } == expected) { "Departure reshuffled existing teams" }
            check(command("fixedteams").text.contains("满足开局编队条件=false"))
            check(session.startMatch() is OperationResult.Rejected) { "Strict groups allowed an incomplete start" }
            addAi(); settle()
            check(ai().groupingBy { it.team }.eachCount().values.sorted() == listOf(2, 2, 2, 2))
            check(ai().filter { it.id in expected }.associate { it.id to it.team } == expected)
            layout("spectators")
            check(ai().isEmpty())
            check(adapter.snapshot().players.count { it.ai == true && it.spectator == true } == 8)
            success = true
        } catch (error: Throwable) { error.printStackTrace() }
        finally {
            try { if (room != null) check(room.close() == OperationResult.Accepted) else engine?.destroy() }
            catch (error: Throwable) { error.printStackTrace(); success = false }
        }
        if (success) println("REAL_TEAM_LAYOUTS_OK")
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
        error("No free TCP/UDP test port")
    }
}
