package tserver.launcher.cluster

import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.MatchGeneration
import tserver.game.SessionId
import tserver.room.*
import tserver.runtime.command.*
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture

class RemoteRoomCommandsTest {
    private val ref = RoomRef(ServerRef(ClusterId("local"), ServerId("server")), RoomInstanceId("instance"))
    private val scope = CommandScope(SessionId("host:1:session"), MatchGeneration(0))
    private var wall = 1_793_700_000_000L
    private var nanos = 0L
    private fun id() = "cmd.$wall.${UUID.randomUUID()}"
    private fun request(id: String = id(), text: String = "status", target: RoomRef = ref, expected: CommandScope = scope) =
        RemoteRoomCommand(id, target, expected, text).request().apply { addProperty("_principal", "admin") }
    private class Journal : RemoteCommandJournal {
        val rows = mutableMapOf<Int, JsonObject>()
        var writes = 0
        var confirm = true
        override fun load() = rows.mapValues { it.value.deepCopy() }
        override fun put(slot: Int, value: JsonObject): RoomCall<Unit> {
            writes++; rows[slot] = value.deepCopy()
            return if (confirm) RoomCall.completed(RoomResult.Value(Unit)) else RoomCall { null }
        }
    }
    private fun ledger(journal: RemoteCommandJournal = Journal(), capacity: Int = 8, queue: Int = capacity) =
        RemoteRoomCommands(journal, { wall }, { nanos }, capacity, queue)
    private fun value(reply: JsonObject) = reply.getAsJsonObject("value")
    private fun advance(seconds: Long) { wall += seconds * 1000; nanos += Duration.ofSeconds(seconds).toNanos() }

    @Test fun `http admission is bounded metadata only and duplicates never dispatch twice`() {
        val journal = Journal(); val commands = ledger(journal)
        val body = request(); val id = body.str("requestId")
        assertEquals("PENDING", value(commands.submit(body)).str("receiptState"))
        assertEquals(0, journal.writes)
        var calls = 0
        repeat(2) { commands.submit(body.deepCopy()) }
        commands.drain { _, receipt ->
            calls++
            receipt.dispatchStatus(CommandMessage(CommandStatus.ACCEPTED, "queued"))
            receipt.reply.send(CommandMessage(CommandStatus.SUCCESS, "当前房间"))
        }
        commands.drain { _, _ -> fail("Duplicate execution") }
        assertEquals(1, calls); assertEquals(1, journal.writes)
        val final = value(commands.submit(body))
        assertEquals("RETURNED", final.str("receiptState"))
        assertEquals("ACCEPTED", final.str("dispatchStatus"))
        assertEquals("SUCCESS", final.str("commandStatus"))
        assertEquals("NOT_OBSERVED", final.str("businessCompletion"))
        assertEquals("当前房间", final.getAsJsonArray("messages").single().asJsonObject.str("text"))
        assertEquals(final, value(commands.result(id, ref)))
    }
    @Test fun `normalized equivalent requests deduplicate and a changed fingerprint conflicts`() {
        val commands = ledger(); val id = id()
        commands.submit(request(id, " /status "))
        assertEquals("VALUE", commands.submit(request(id, "status")).str("status"))
        assertEquals("KEY_CONFLICT", commands.submit(request(id, "room restart")).str("status"))
        assertEquals("KEY_CONFLICT", commands.submit(request(id, expected = scope.copy(generation = MatchGeneration(1)))).str("status"))
    }
    @Test fun `principal cannot elevate to a console source`() {
        val commands = ledger()
        for (principal in listOf("coordinator", "player", "application")) {
            assertEquals("NOT_AUTHORIZED", commands.submit(request().apply { addProperty("_principal", principal) }).str("status"))
        }
        commands.drain { _, _ -> fail("Unauthorized dispatch") }
    }
    @Test fun `scope rechecked at owner dispatch and closed host scope still executes`() {
        val cache = RemoteRoomManagement(ref, "main-0", { nanos })
        cache.publish(scope, "OPEN", null)
        val commands = ledger(); val body = request(text = "room restart")
        commands.submit(body, cache::validate)
        val closed = scope.copy(sessionId = SessionId("host:2:"))
        cache.publish(closed, "CLOSED", null)
        var mutations = 0
        commands.drain { command, receipt ->
            cache.validate(command)?.let { receipt.reject(it) } ?: run { mutations++ }
        }
        assertEquals(0, mutations)
        assertEquals("STALE_ROOM", value(commands.result(body.str("requestId"), ref)).str("reason"))
        val next = request(text = "room restart", expected = closed)
        assertEquals("VALUE", commands.submit(next, cache::validate).str("status"))
        commands.drain { command, receipt ->
            assertNull(cache.validate(command)); mutations++
            receipt.reply.send(CommandMessage(CommandStatus.ACCEPTED, "重建已请求"))
        }
        assertEquals(1, mutations)
        assertEquals("RETURNED", value(commands.result(next.str("requestId"), ref)).str("receiptState"))
        assertEquals("ACCEPTED", value(commands.result(next.str("requestId"), ref)).str("commandStatus"))
    }
    @Test fun `duplicate is returned even after scope changes while new old scope request is rejected`() {
        val commands = ledger(); val body = request()
        commands.submit(body)
        assertEquals("VALUE", commands.submit(body) { RoomFailure.STALE_ROOM }.str("status"))
        assertEquals("STALE_ROOM", commands.submit(request()) { RoomFailure.STALE_ROOM }.str("status"))
    }
    @Test fun `unknown callback has bounded lifetime and cannot hold pending queue forever`() {
        val commands = ledger(capacity = 2, queue = 1); val first = request(); var late: RemoteRoomCommands.Receipt? = null
        commands.submit(first)
        commands.drain { _, receipt -> late = receipt }
        assertEquals("LIMIT_REACHED", commands.submit(request()).str("status"))
        advance(21)
        val result = value(commands.result(first.str("requestId"), ref))
        assertEquals("UNKNOWN", result.str("receiptState")); assertFalse(result.get("retrySafe").asBoolean)
        assertEquals("VALUE", commands.submit(request()).str("status"))
        late!!.reply.send(CommandMessage(CommandStatus.SUCCESS, "late"))
        assertEquals("UNKNOWN", value(commands.result(first.str("requestId"), ref)).str("receiptState"))
        assertEquals("VALUE", commands.submit(first).str("status"))
    }
    @Test fun `unconfirmed journal is never dispatched and timeout frees pending quota`() {
        val journal = Journal().apply { confirm = false }
        val commands = ledger(journal, 2, 1); val body = request()
        commands.submit(body); commands.drain { _, _ -> fail("Unconfirmed journal dispatched") }
        advance(21)
        commands.drain { _, _ -> fail("Timed-out request dispatched") }
        assertEquals("UNKNOWN", value(commands.result(body.str("requestId"), ref)).str("receiptState"))
        assertEquals("VALUE", commands.submit(request()).str("status"))
    }
    @Test fun `expired ids cannot replay after receipt eviction and journal slots stay bounded`() {
        val journal = Journal(); val commands = ledger(journal, 1, 1); val body = request()
        commands.submit(body); commands.drain { _, receipt -> receipt.reply.send(CommandMessage(CommandStatus.SUCCESS, "ok")) }
        assertEquals("LIMIT_REACHED", commands.submit(request()).str("status"))
        advance(601)
        assertEquals("EXPIRED", commands.submit(body).str("status"))
        assertEquals("EXPIRED", commands.result(body.str("requestId"), ref).str("status"))
        commands.submit(request()); commands.drain { _, receipt -> receipt.reply.send(CommandMessage(CommandStatus.SUCCESS, "ok")) }
        assertEquals(1, journal.rows.size)
    }
    @Test fun `restart preserves tombstones as unknown without replay and changed request conflicts`() {
        val journal = Journal(); val original = ledger(journal); val body = request()
        original.submit(body); original.drain { _, receipt -> receipt.reply.send(CommandMessage(CommandStatus.SUCCESS, "ok")) }
        val restarted = ledger(journal)
        assertEquals("UNKNOWN", value(restarted.submit(body)).str("receiptState"))
        assertEquals("PROCESS_RESTARTED", value(restarted.result(body.str("requestId"), ref)).str("reason"))
        assertEquals("KEY_CONFLICT", restarted.submit(request(body.str("requestId"), "room close")).str("status"))
        restarted.drain { _, _ -> fail("Replay after restart") }
    }
    @Test fun `durable store persists bounded intent but not command text`(@TempDir path: Path) {
        val body = request(text = "say private-text")
        DurableControlStore(path.resolve("control.sqlite")).use { store ->
            val commands = ledger(DurableRemoteCommandJournal(store, "commands"))
            commands.submit(body)
            val until = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            while (value(commands.result(body.str("requestId"), ref)).str("receiptState") == "PENDING" && System.nanoTime() < until) {
                commands.drain { _, receipt -> receipt.reply.send(CommandMessage(CommandStatus.SUCCESS, "ok")) }
                Thread.sleep(5)
            }
            assertEquals("RETURNED", value(commands.result(body.str("requestId"), ref)).str("receiptState"))
            val row = store.rows("commands").values.single()
            assertFalse(row.toString().contains("private-text"))
        }
        DurableControlStore(path.resolve("control.sqlite")).use { store ->
            val commands = ledger(DurableRemoteCommandJournal(store, "commands"))
            assertEquals("UNKNOWN", value(commands.submit(body)).str("receiptState"))
        }
    }
    @Test fun `input validation rejects control lines identity confusion and noncanonical scope numbers`() {
        val commands = ledger()
        for (text in listOf("status\nroom restart", "status\u0000", "x".repeat(1025), "   "))
            assertThrows(IllegalArgumentException::class.java) { commands.submit(request(text = text)) }
        assertThrows(IllegalArgumentException::class.java) { commands.submit(request().apply { addProperty("role", "admin") }) }
        assertThrows(IllegalArgumentException::class.java) {
            commands.submit(request().apply { getAsJsonObject("scope").addProperty("generation", 0.5) })
        }
        assertEquals("INVALID_ARGUMENT", commands.submit(request("cmd.${wall + 60_000}.${UUID.randomUUID()}" )).str("status"))
    }
    @Test fun `output truncates on UTF8 boundaries without persisting unlimited replies`() {
        val commands = ledger(); val body = request()
        commands.submit(body)
        commands.drain { _, receipt -> receipt.reply.send(CommandMessage(CommandStatus.SUCCESS, "中文😀".repeat(10000))) }
        val result = value(commands.result(body.str("requestId"), ref))
        val output = result.getAsJsonArray("messages").single().asJsonObject.str("text")
        assertTrue(result.get("outputTruncated").asBoolean)
        assertTrue(output.toByteArray(Charsets.UTF_8).size <= RemoteCommandProtocol.MAX_OUTPUT_BYTES)
        assertEquals(output, String(output.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        assertTrue(result.getAsJsonArray("messages").size() <= RemoteCommandProtocol.MAX_MESSAGES)
    }
    @Test fun `submit rejection still records dispatch status distinctly from receipt`() {
        val commands = ledger(); val body = request()
        commands.submit(body)
        commands.drain { _, receipt ->
            val rejected = CommandMessage(CommandStatus.INVALID_ARGUMENT, "bad input")
            receipt.reply.send(rejected) // Dispatcher replies synchronously for a failed submission.
            receipt.dispatchStatus(rejected)
        }
        val result = value(commands.result(body.str("requestId"), ref))
        assertEquals("INVALID_ARGUMENT", result.str("dispatchStatus"))
        assertEquals("RETURNED", result.str("receiptState"))
        assertEquals(1, result.getAsJsonArray("messages").size())
    }
    @Test fun `forwarder never resends timed out side effect and only queries original target`() {
        val commands = ledger(); val forwarder = RemoteCommandForwarder { nanos }; val body = request()
        val calls = mutableListOf<Pair<String, JsonObject>>()
        commands.submit(body)
        commands.drain { command, receipt -> forwarder.start(command, receipt, { true }) { op, payload, _ ->
            calls += op to payload
            if (op == "command") CompletableFuture<JsonObject>().apply { completeExceptionally(java.io.IOException()) }
            else CompletableFuture.completedFuture(RoomWire.ok(RoomWire.obj("requestId" to command.id, "receiptState" to "RETURNED",
                "businessCompletion" to "NOT_OBSERVED").apply { add("target", RoomWire.ref(ref)) }))
        } }
        forwarder.step(); nanos += Duration.ofMillis(201).toNanos(); forwarder.step(); forwarder.step()
        assertEquals(listOf("command", "command-result"), calls.map { it.first })
        assertTrue(calls.all { RoomWire.ref(it.second.getAsJsonObject("target")) == ref })
        assertEquals(0, forwarder.pendingCount)
        assertEquals("RETURNED", value(commands.result(body.str("requestId"), ref)).str("receiptState"))
    }
    @Test fun `never completed forwarding future expires and does not block later requests`() {
        val commands = ledger(); val forwarder = RemoteCommandForwarder { nanos }; val body = request()
        commands.submit(body)
        val future = CompletableFuture<JsonObject>()
        commands.drain { command, receipt -> forwarder.start(command, receipt, { true }) { _, _, _ -> future } }
        advance(21); forwarder.step()
        assertEquals(0, forwarder.pendingCount); assertTrue(future.isCancelled)
        assertEquals("UNKNOWN", value(commands.result(body.str("requestId"), ref)).str("receiptState"))
    }
    @Test fun `instance change after forward is unknown and never resolves new instance`() {
        val commands = ledger(); val forwarder = RemoteCommandForwarder { nanos }; val body = request()
        var current = true; var calls = 0
        commands.submit(body)
        commands.drain { command, receipt -> forwarder.start(command, receipt, { current }) { _, _, _ -> calls++; CompletableFuture() } }
        current = false; forwarder.step()
        assertEquals(1, calls); assertEquals(0, forwarder.pendingCount)
        assertEquals("WORKER_INSTANCE_CHANGED", value(commands.result(body.str("requestId"), ref)).str("reason"))
    }
    @Test fun `clock rollback cannot revive an evicted id in process or after journal slot reuse`() {
        val journal = Journal(); val commands = ledger(journal, 1, 1); val body = request()
        commands.submit(body); commands.drain { _, receipt -> receipt.reply.send(CommandMessage(CommandStatus.SUCCESS, "ok")) }
        val oldWall = wall
        advance(601)
        commands.submit(request()); commands.drain { _, receipt -> receipt.reply.send(CommandMessage(CommandStatus.SUCCESS, "ok")) }
        wall = oldWall
        assertEquals("EXPIRED", commands.submit(body).str("status"))
        val restarted = ledger(journal, 1, 1)
        assertEquals("EXPIRED", restarted.submit(body).str("status"))
        restarted.drain { _, _ -> fail("Clock rollback replay") }
    }
    @Test fun `multiple console prefixes do not normalize differently on the worker hop`() {
        val commands = ledger()
        for (text in listOf("..room restart", "//room restart", "/.room restart", ". /room restart"))
            assertThrows(IllegalArgumentException::class.java) { commands.submit(request(text = text)) }
    }

    @Test fun `expired or stale receipt after accepted mutation is unknown not rejected nonexecution`() {
        for (failure in listOf(RoomFailure.EXPIRED, RoomFailure.STALE_ROOM, RoomFailure.NOT_AUTHORIZED,
            RoomFailure.UNAVAILABLE, RoomFailure.INVALID_ARGUMENT, RoomFailure.NOT_FOUND, RoomFailure.OUTCOME_UNKNOWN)) {
            val commands = ledger(); val forwarder = RemoteCommandForwarder { nanos }; val body = request()
            var mutations = 0
            commands.submit(body)
            commands.drain { command, receipt -> forwarder.start(command, receipt, { true }) { op, _, _ ->
                if (op == "command") {
                    mutations++
                    CompletableFuture.completedFuture(RoomWire.ok(RoomWire.obj("requestId" to command.id,
                        "receiptState" to "PENDING").apply { add("target", RoomWire.ref(ref)) }))
                } else CompletableFuture.completedFuture(RoomWire.reject(failure))
            } }
            forwarder.step(); nanos += Duration.ofMillis(201).toNanos(); forwarder.step(); forwarder.step()
            assertEquals(1, mutations)
            val result = value(commands.result(body.str("requestId"), ref))
            assertEquals("UNKNOWN", result.str("receiptState"))
            assertEquals("WORKER_QUERY_FAILED_" + failure.name, result.str("reason"))
            assertEquals(failure.name, result.str("queryCause"))
            assertEquals(body.str("requestId"), result.str("requestId"))
            assertEquals(ref, RoomWire.ref(result.getAsJsonObject("target")))
            assertFalse(result.get("retrySafe").asBoolean)
            assertEquals(0, forwarder.pendingCount)
        }
    }

    @Test fun `first worker command rejection remains rejected and is never changed into a query failure`() {
        for (failure in listOf(RoomFailure.NOT_AUTHORIZED, RoomFailure.UNAVAILABLE, RoomFailure.INVALID_ARGUMENT, RoomFailure.NOT_FOUND)) {
            val commands = ledger(); val forwarder = RemoteCommandForwarder { nanos }; val body = request()
            val calls = mutableListOf<String>()
            commands.submit(body)
            commands.drain { command, receipt -> forwarder.start(command, receipt, { true }) { op, _, _ ->
                calls += op
                CompletableFuture.completedFuture(RoomWire.reject(failure))
            } }
            forwarder.step(); forwarder.step()
            val result = value(commands.result(body.str("requestId"), ref))
            assertEquals("REJECTED", result.str("receiptState"))
            assertEquals(failure.name, result.str("reason")); assertFalse(result.has("queryCause"))
            assertEquals(listOf("command"), calls); assertEquals(0, forwarder.pendingCount)
        }
    }
    @Test fun `query can still report an actual returned command denial without treating it as a lookup failure`() {
        val commands = ledger(); val forwarder = RemoteCommandForwarder { nanos }; val body = request()
        val calls = mutableListOf<String>()
        commands.submit(body)
        commands.drain { command, receipt -> forwarder.start(command, receipt, { true }) { op, _, _ ->
            calls += op
            CompletableFuture.completedFuture(RoomWire.ok(RoomWire.obj("requestId" to command.id,
                "receiptState" to if (op == "command") "PENDING" else "RETURNED", "commandStatus" to "DENIED").apply {
                add("target", RoomWire.ref(ref))
            }))
        } }
        forwarder.step(); nanos += Duration.ofMillis(201).toNanos(); forwarder.step(); forwarder.step()
        val result = value(commands.result(body.str("requestId"), ref))
        assertEquals("RETURNED", result.str("receiptState")); assertEquals("DENIED", result.str("commandStatus"))
        assertFalse(result.has("queryCause")); assertEquals(listOf("command", "command-result"), calls)
    }

}
