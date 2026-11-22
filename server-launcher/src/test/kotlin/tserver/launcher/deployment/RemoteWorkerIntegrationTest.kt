package tserver.launcher.deployment

import tserver.launcher.bootstrap.HostConsoleCommands
import tserver.launcher.cluster.RemoteCommandProtocol
import tserver.launcher.cluster.RemoteConsoleRouter
import tserver.launcher.cluster.RemoteRoomCommand
import tserver.launcher.cluster.RoomControlClient
import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.str
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.room.*
import tserver.game.*
import tserver.runtime.application.*
import tserver.runtime.command.*
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

class RemoteWorkerIntegrationTest {
    private val ref = RoomRef(ServerRef(ClusterId("local"), ServerId("server")), RoomInstanceId("instance"))
    private val token = "isolated-worker-command-token-abcdefghijklmnopqrstuvwxyz"
    private fun id() = "cmd.${System.currentTimeMillis()}.${UUID.randomUUID()}"
    private class Room : HostedRoom {
        var closed = false
        override fun open() = OperationResult.Accepted
        override fun close(): OperationResult { closed = true; return OperationResult.Accepted }
        override fun isCloseConfirmed() = closed
    }
    @Test fun `authenticated HTTP queues without owner execution then shared console route closes and reopens room`(@TempDir root: Path) {
        val spec = GameRoomSpec(RoomSpecId("main-0"), CompatibilityKey("official115", "base"))
        WorkerControl(ref, spec, RedirectEndpoint("localhost", 5123), emptySet(), 10, token, 0,
            archivePath = root.resolve("admission.sqlite")).use { worker ->
            val host = RoomHost { Room() }.apply { open() }
            var scope = CommandScope(SessionId("host:1:session"), MatchGeneration(0))
            HostConsoleCommands(host) { scope }.use { controls ->
                val router = RemoteConsoleRouter(controls, { scope }, { null })
                worker.publishManagement(scope, host.state.name, null)
                worker.start()
                RoomControlClient(URI("http://127.0.0.1:${worker.controlAddress.port}"), token).use { client ->
                    val body = RemoteRoomCommand(id(), ref, scope, "room close").request()
                    val requestId = body.str("requestId")
                    body.remove("op"); body.remove("requestId")
                    val queued = client.call("command", body, requestId).get(3, TimeUnit.SECONDS)
                    assertEquals("PENDING", queued.getAsJsonObject("value").str("receiptState"))
                    assertEquals(HostState.OPEN, host.state, "HTTP must not call the room engine")
                    val context = client.call("command-context", RoomWire.obj().apply { add("target", RoomWire.ref(ref)) }).get(3, TimeUnit.SECONDS)
                    assertEquals(scope, RemoteCommandProtocol.scope(context.getAsJsonObject("value").getAsJsonObject("scope")))
                    val query = RoomWire.obj("operationId" to requestId).apply { add("target", RoomWire.ref(ref)) }
                    val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
                    while (host.state == HostState.OPEN && System.nanoTime() < deadline) {
                        worker.drainCommands { command, receipt ->
                            assertEquals(ref, command.target)
                            receipt.dispatchStatus(router.submit(command.text, command.scope, receipt.reply))
                        }
                        controls.dispatcher.drain(1)
                        Thread.sleep(5)
                    }
                    assertEquals(HostState.CLOSED, host.state)
                    val finished = client.call("command-result", query).get(3, TimeUnit.SECONDS).getAsJsonObject("value")
                    assertEquals("RETURNED", finished.str("receiptState"))
                    assertEquals("ACCEPTED", finished.str("dispatchStatus"))
                    assertEquals("NOT_OBSERVED", finished.str("businessCompletion"))
                    scope = CommandScope(SessionId("host:2:"), MatchGeneration(0))
                    worker.publishManagement(scope, host.state.name, null)
                    // Old input cannot operate a newly closed/reopened host, but its old result is still readable.
                    assertEquals("RETURNED", client.call("command", body, requestId).get(3, TimeUnit.SECONDS)
                        .getAsJsonObject("value").str("receiptState"))
                    assertEquals("STALE_ROOM", client.call("command", body, id()).get(3, TimeUnit.SECONDS).str("status"))
                    val nextId = id()
                    val restart = RemoteRoomCommand(nextId, ref, scope, "room restart").request().apply { remove("op"); remove("requestId") }
                    assertEquals("VALUE", client.call("command", restart, nextId).get(3, TimeUnit.SECONDS).str("status"))
                    val until = System.nanoTime() + Duration.ofSeconds(5).toNanos()
                    while (host.state == HostState.CLOSED && System.nanoTime() < until) {
                        worker.drainCommands { command, receipt -> receipt.dispatchStatus(router.submit(command.text, command.scope, receipt.reply)) }
                        controls.dispatcher.drain(1); Thread.sleep(5)
                    }
                    assertEquals(HostState.OPEN, host.state)
                    val oldRef = body.deepCopy().apply { getAsJsonObject("target").addProperty("instance", "old-worker") }
                    assertEquals("STALE_ROOM", client.call("command", oldRef, id()).get(3, TimeUnit.SECONDS).str("status"))
                }
            }
            host.close()
        }
    }
    @Test fun `router rejects HTTP thread even if caller obtained an administrator command`() {
        val host = RoomHost { Room() }.apply { open() }
        val scope = CommandScope(SessionId("host"), MatchGeneration(0))
        HostConsoleCommands(host) { scope }.use { controls ->
            val router = RemoteConsoleRouter(controls, { scope }, { null })
            var failure: Throwable? = null
            val thread = Thread {
                try { router.submit("room close", scope, CommandReply {}) } catch (error: Throwable) { failure = error }
            }
            thread.start(); thread.join()
            assertInstanceOf(IllegalStateException::class.java, failure)
            assertEquals(HostState.OPEN, host.state)
        }
        host.close()
    }
    @Test fun `start failure worker projection keeps generation and explicit rebuild boundary`() {
        val attempt = MatchStartAttempt(2, MatchGeneration(3), MatchStartState.FAILED, "custom-map",
            OperationFailureCode.START_FAILED_REBUILD_REQUIRED, "地图加载失败", true)
        val wire = workerStartAttemptJson(attempt)
        assertEquals(2, wire.get("attemptId").asInt); assertEquals(3, wire.get("generation").asInt)
        assertEquals("FAILED", wire.str("state")); assertTrue(wire.get("rebuildRequired").asBoolean)
        assertEquals("地图加载失败", wire.str("failureReason"))
        assertEquals(setOf("attemptId", "generation", "state", "mapId", "failureCode", "failureReason", "rebuildRequired"), wire.keySet())
        val loading = workerStartAttemptJson(MatchStartAttempt(1, MatchGeneration(0), MatchStartState.LOADING))
        assertTrue(loading.get("failureCode").isJsonNull)
        assertTrue(loading.get("failureReason").isJsonNull)
    }
}
