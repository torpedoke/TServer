package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.Plugin
import tserver.game.*
import tserver.headless.official115.Official115Adapter
import tserver.headless.official115.Official115RuntimeHome
import tserver.room.RoomRef
import tserver.runtime.GameSession
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.application.RoomHost
import tserver.runtime.command.*
import tserver.runtime.plugin.PluginCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.net.ServerSocket
import java.net.DatagramSocket
import java.util.concurrent.TimeUnit

/** Actual engine, isolated home/ports, no live clients or deployment. Acceptance is checked separately from load. */
class AdminRecoveryOfficialEngineTest {
    @Test fun rulesCommandsAndFailedLoadRequireAnExplicitSuccessfulRebuild(@TempDir temporary: Path) {
        val game = listOfNotNull(System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
            Path.of("../dist/dev/tserver/engine/official115"))
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
        assumeTrue(game != null, "未提供官方引擎目录，跳过隔离恢复测试")
        val home = Files.createDirectory(temporary.resolve("home")).toAbsolutePath()
        Official115RuntimeHome.prepare(requireNotNull(game), home, linkStaticResources = false)
        val original = Files.list(game.resolve("assets/maps/skirmish")).use { files ->
            files.filter { it.fileName.toString().startsWith("[p2]") && it.fileName.toString().endsWith(".tmx") }
                .sorted().findFirst().orElseThrow()
        }
        val valid = Files.readString(original)
        check(valid.contains("orientation=\"orthogonal\""))
        Files.writeString(home.resolve("maps/broken.tmx"), valid.replace("orientation=\"orthogonal\"", "orientation=\"isometric\""))
        val classpath = (listOf<Class<*>>(AdminRecoveryOfficialEngineProbe::class.java, GameSession::class.java,
            Official115Adapter::class.java, OperationResult::class.java, Plugin::class.java, RoomRef::class.java,
            kotlin.Unit::class.java, com.google.gson.Gson::class.java) +
            listOf("org.objectweb.asm.ClassReader", "org.objectweb.asm.tree.ClassNode").map(Class<*>::forName))
            .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }.distinct().joinToString(java.io.File.pathSeparator)
        val log = temporary.resolve("engine.log")
        val process = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
            "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", classpath,
            AdminRecoveryOfficialEngineProbe::class.java.name, game.toAbsolutePath().toString())
            .directory(home.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(150, TimeUnit.SECONDS), "隔离恢复引擎超时：" + Files.readString(log))
            val output = Files.readString(log)
            // Preserve failure and success output before assertions for independent audit.
            val evidence = Path.of("build/reports/admin-recovery-engine.log")
            Files.createDirectories(evidence.parent)
            Files.writeString(evidence, output)
            assertEquals(0, process.exitValue(), output)
            assertTrue(output.contains("REAL_ADMIN_RECOVERY_OK"), output)
            assertTrue(output.contains("START_FAILED_REBUILD_REQUIRED"), output)
        } finally {
            if (process.isAlive) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
        }
    }
}

object AdminRecoveryOfficialEngineProbe {
    @JvmStatic fun main(arguments: Array<String>) {
        var success = false
        val game = Path.of(arguments.single())
        val home = Path.of("").toAbsolutePath()
        val port = freePort()
        lateinit var adapter: Official115Adapter
        val host = RoomHost<HostedGameRoom> {
            adapter = Official115Adapter(game, customMapsDir = home.resolve("maps"), listenPort = port)
            HostedGameRoom(GameSession(GamePorts(adapter, adapter, adapter, adapter, adapter)), home, PluginCatalog.empty())
        }
        fun command(text: String): CommandMessage {
            val room = requireNotNull(host.room)
            val replies = mutableListOf<CommandMessage>()
            val report = room.session.report()
            val accepted = room.commands.dispatcher.submit(text, CommandInvocation(CommandSource.Console,
                CommandScope(report.sessionId, report.generation), CommandReply { replies += it }))
            room.commands.dispatcher.drain()
            val answer = replies.lastOrNull() ?: accepted
            println("ADMIN_PROBE " + text + " => " + answer.status + " " + answer.text)
            return answer
        }
        try {
            check(host.open() == OperationResult.Accepted)
            check(command("settings set revealedmap true").status == CommandStatus.SUCCESS)
            check(command("settings set roomlock true").status == CommandStatus.SUCCESS)
            check(command("settings set unitcap 4321").status == CommandStatus.SUCCESS)
            val rules = requireNotNull(adapter.snapshot().lobbyRules)
            check(rules.revealedMap == true && rules.roomLocked == true && rules.unitCap == 4321) { rules }
            check(command("settings set roomlock false").status == CommandStatus.SUCCESS)
            check(command("settings set unitcap 0").status == CommandStatus.INVALID_ARGUMENT)
            check(adapter.snapshot().lobbyRules?.unitCap == 4321)
            check(command("ai add 2").status == CommandStatus.SUCCESS)
            check(adapter.snapshot().players.count { it.ai == true && it.connected } == 2)
            check(command("map set custom broken.tmx").status == CommandStatus.SUCCESS)
            val started = host.room!!.session.startMatch()
            println("ADMIN_PROBE start accepted=" + started)
            check(started == OperationResult.Accepted)
            val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (adapter.report().startAttempt?.state == MatchStartState.LOADING && System.nanoTime() < waitUntil) Thread.sleep(25)
            val failed = requireNotNull(adapter.report().startAttempt)
            println("ADMIN_PROBE failed=" + failed)
            check(failed.state == MatchStartState.FAILED && failed.rebuildRequired)
            check(failed.failureReason?.contains("orthogonal", ignoreCase = true) == true)
            check(adapter.report().matchTimeOrigin == null)
            check(adapter.snapshot().startAttempt == failed)
            check(!host.room!!.session.admissionPolicyAllows())
            check(!adapter.acceptsPreJoinModSync())
            check(command("status").text.contains("room restart"))
            val retry = host.room!!.session.startMatch() as OperationResult.Rejected
            check(retry.detail?.code == OperationFailureCode.START_FAILED_REBUILD_REQUIRED)
            println("ADMIN_PROBE retry=" + retry)
            check(command("ai add 1").status != CommandStatus.SUCCESS)
            check(host.room!!.session.returnToLobby() is OperationResult.Rejected)
            val previous = adapter.report().sessionId
            val rebuilt = host.restart()
            check(rebuilt == OperationResult.Accepted) { "Rebuild not accepted: " + rebuilt }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (host.state == tserver.runtime.application.HostState.CLOSING && System.nanoTime() < deadline) {
                host.pollClose(); Thread.sleep(25)
            }
            check(host.state == tserver.runtime.application.HostState.OPEN) { host.state }
            check(previous != adapter.report().sessionId)
            check(adapter.report().startAttempt == null)
            check(host.room!!.session.admissionPolicyAllows())
            check(command("ai add 2").status == CommandStatus.SUCCESS)
            val map = host.room!!.session.lobbyCatalog()!!.maps.first { it.selection.type == LobbyMapType.SKIRMISH }
            check(command("map set skirmish \"" + map.selection.id.value + "\"").status == CommandStatus.SUCCESS)
            check(host.room!!.session.startMatch() == OperationResult.Accepted)
            val successUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (adapter.report().phase != EnginePhase.IN_MATCH && System.nanoTime() < successUntil) {
                check(adapter.report().startAttempt?.rebuildRequired != true) { adapter.report().startAttempt.toString() }
                Thread.sleep(25)
            }
            check(adapter.report().phase == EnginePhase.IN_MATCH)
            check(adapter.report().startAttempt?.state == MatchStartState.RUNNING)
            check(adapter.report().matchTimeOrigin != null)
            println("REAL_ADMIN_RECOVERY_OK")
            success = true
        } catch (failure: Throwable) { failure.printStackTrace() }
        finally {
            val closed = host.shutdown()
            if (closed != OperationResult.Accepted) { System.err.println("Recovery probe cleanup failed: " + closed); success = false }
        }
        kotlin.system.exitProcess(if (success) 0 else 1)
    }

    private fun freePort(): Int {
        repeat(50) {
            val port = ServerSocket(0).use { it.localPort }
            try { DatagramSocket(port).use { return port } } catch (_: Exception) { }
        }
        error("No isolated TCP/UDP port available")
    }
}
