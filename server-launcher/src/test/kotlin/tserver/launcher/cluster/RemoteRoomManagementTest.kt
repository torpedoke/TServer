package tserver.launcher.cluster

import tserver.launcher.bootstrap.roomDiagnosticsJson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.MatchGeneration
import tserver.game.SessionId
import tserver.room.*
import tserver.runtime.command.CommandScope
import tserver.api.*
import tserver.api.application.*
import java.time.Duration
import java.time.Instant

class RemoteRoomManagementTest {
    private val ref = RoomRef(ServerRef(ClusterId("local"), ServerId("server")), RoomInstanceId("instance"))
    private val scope = CommandScope(SessionId("host:1:session"), MatchGeneration(0))
    private var now = 1L
    private fun cache() = RemoteRoomManagement(ref, "main-0", { now }, { 1000L })
    private fun report(sequence: Long = 1, target: RoomRef = ref): JsonObject = RoomWire.obj("availability" to "AVAILABLE").apply {
        add("rooms", JsonArray().apply { add(RoomWire.obj("sequence" to sequence, "sampledAt" to Instant.EPOCH.plusSeconds(sequence).toString(),
            "futureField" to "must survive", "writers" to null).apply {
            add("room", RoomWire.ref(target))
            add("startAttempt", RoomWire.obj("attemptId" to 3, "state" to "FAILED", "failureReason" to "地图加载失败", "rebuildRequired" to true))
        }) })
    }
    @Test fun `no publication and empty cached report never mean available`() {
        val cache = cache()
        assertEquals("NOT_READY", cache.context().str("status"))
        assertEquals("UNAVAILABLE", cache.diagnostics().str("availability"))
        cache.publish(scope, "OPEN", RoomWire.obj("availability" to "AVAILABLE").apply { add("rooms", JsonArray()) })
        assertEquals("VALUE", cache.context().str("status"))
        assertEquals("UNAVAILABLE", cache.diagnostics().str("availability"))
        assertEquals("NOT_READY", cache.diagnostics().str("quality"))
    }
    @Test fun `closed host context supports restart and does not reuse old room diagnostics`() {
        val cache = cache(); cache.publish(scope, "OPEN", report())
        val closed = scope.copy(sessionId = SessionId("host:2:"))
        cache.publish(closed, "CLOSED", report())
        assertEquals(closed, RemoteCommandProtocol.scope(cache.context().getAsJsonObject("value").getAsJsonObject("scope")))
        assertEquals("NO_ROOM", cache.diagnostics().str("quality"))
        assertEquals(0, cache.diagnostics().getAsJsonArray("rooms").size())
    }
    @Test fun `unchanged diagnostics publication cannot refresh its own age`() {
        val cache = cache(); cache.publish(scope, "OPEN", report())
        assertEquals("AVAILABLE", cache.diagnostics().str("availability"))
        now += Duration.ofSeconds(6).toNanos()
        cache.publish(scope, "OPEN", report())
        assertEquals("VALUE", cache.context().str("status"))
        assertEquals("STALE", cache.diagnostics().str("quality"))
        assertEquals(0, cache.diagnostics().getAsJsonArray("rooms").size())
        cache.publish(scope, "OPEN", report(2))
        assertEquals("AVAILABLE", cache.diagnostics().str("availability"))
    }
    @Test fun `scope change invalidates a previous unchanged diagnostic snapshot`() {
        val cache = cache(); cache.publish(scope, "OPEN", report())
        cache.publish(scope.copy(generation = MatchGeneration(1)), "OPEN", report())
        assertEquals("UNAVAILABLE", cache.diagnostics().str("availability"))
        cache.publish(scope.copy(generation = MatchGeneration(1)), "OPEN", report(2))
        assertEquals("AVAILABLE", cache.diagnostics().str("availability"))
    }
    @Test fun `transport age is subtracted and repeated sequence cannot renew deadline`() {
        val worker = cache(); worker.publish(scope, "OPEN", report())
        val wire = worker.wire()!!
        val supervisor = cache(); supervisor.receive(wire, Duration.ofSeconds(3).toNanos())
        assertEquals(Duration.ofSeconds(2).toNanos(), supervisor.diagnostics().get("sampleRemainingNanos").asLong)
        now += Duration.ofSeconds(3).toNanos()
        supervisor.receive(wire, 0)
        assertEquals("UNAVAILABLE", supervisor.context().str("status"))
        assertEquals("STALE", supervisor.diagnostics().str("quality"))
        worker.publish(scope, "OPEN", report(2)); supervisor.receive(worker.wire()!!, 0)
        assertEquals("AVAILABLE", supervisor.diagnostics().str("availability"))
    }
    @Test fun `raw diagnostic fields nulls and start failure survive wire and aggregation`() {
        val worker = cache(); worker.publish(scope, "OPEN", report())
        val supervisor = cache(); supervisor.receive(worker.wire()!!, 0)
        val local = RoomWire.obj("availability" to "UNSUPPORTED").apply { add("rooms", JsonArray()) }
        val aggregate = aggregateRoomDiagnostics(local, listOf(supervisor))
        assertEquals("AVAILABLE", aggregate.str("isolatedWorkerAvailability"))
        val room = aggregate.getAsJsonArray("rooms").single().asJsonObject
        assertTrue(room.get("writers").isJsonNull)
        assertEquals("must survive", room.str("futureField"))
        assertEquals("地图加载失败", room.getAsJsonObject("startAttempt").str("failureReason"))
        room.addProperty("futureField", "mutated-client-copy")
        assertEquals("must survive", supervisor.diagnostics().getAsJsonArray("rooms").single().asJsonObject.str("futureField"))
    }
    @Test fun `mixed unavailable workers produce partial aggregate not fabricated empty availability`() {
        val first = cache(); first.publish(scope, "OPEN", report())
        val second = RemoteRoomManagement(ref.copy(instance = RoomInstanceId("other")), "main-1", { now }, { 1000L })
        val local = RoomWire.obj("availability" to "AVAILABLE").apply { add("rooms", JsonArray()) }
        val partial = aggregateRoomDiagnostics(local, listOf(first, second))
        assertEquals("PARTIAL", partial.str("availability")); assertEquals("PARTIAL", partial.str("isolatedWorkerAvailability"))
        assertEquals(2, partial.getAsJsonArray("workers").size()); assertEquals(1, partial.getAsJsonArray("rooms").size())
        now += Duration.ofSeconds(6).toNanos()
        assertEquals("UNAVAILABLE", aggregateRoomDiagnostics(local, listOf(first, second)).str("availability"))
    }
    @Test fun `foreign instances and oversized reports are not offered as live diagnostics`() {
        val cache = cache()
        cache.publish(scope, "OPEN", report(target = ref.copy(instance = RoomInstanceId("old"))))
        assertEquals("UNAVAILABLE", cache.diagnostics().str("availability"))
        cache.publish(scope, "OPEN", report().apply { addProperty("tooLarge", "x".repeat(262145)) })
        assertEquals("LIMIT_REACHED", cache.diagnostics().str("quality"))
        val wrong = cache().apply { publish(scope, "OPEN", report()) }.wire()!!.apply {
            getAsJsonObject("target").addProperty("instance", "old")
        }
        assertThrows(IllegalArgumentException::class.java) { cache.receive(wrong, 0) }
    }
    @Test fun `public start attempt is included explicitly in console diagnostic JSON`() {
        val attempt = RoomStartAttempt(7, 1, RoomStartState.FAILED, "custom-map", "MAP_LOAD_FAILED", "无法加载地图", true)
        val snapshot = RoomDiagnosticsSnapshot(ref, "FAILED", Instant.EPOCH, 1, null,
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null, null, attempt)
        val json = roomDiagnosticsJson(RoomDiagnosticsReport(DiagnosticsAvailability.AVAILABLE, listOf(snapshot)))
            .getAsJsonArray("rooms").single().asJsonObject.getAsJsonObject("startAttempt")
        assertEquals(7, json.get("attemptId").asInt)
        assertEquals("FAILED", json.str("state")); assertTrue(json.get("rebuildRequired").asBoolean)
        assertEquals("无法加载地图", json.str("failureReason"))
    }
    @Test fun `close reopen cannot revalidate the old diagnostic key`() {
        val cache = cache(); cache.publish(scope, "OPEN", report())
        cache.publish(scope.copy(sessionId = SessionId("host:2:")), "CLOSED", report())
        cache.publish(scope.copy(sessionId = SessionId("host:3:new")), "OPEN", report())
        assertEquals("UNAVAILABLE", cache.diagnostics().str("availability"))
        cache.publish(scope.copy(sessionId = SessionId("host:3:new")), "OPEN", report(2))
        assertEquals("AVAILABLE", cache.diagnostics().str("availability"))
    }
    @Test fun `aggregate respects response budget and identifies omitted instances`() {
        val workers = (1..8).map { number ->
            val target = ref.copy(instance = RoomInstanceId("instance-$number"))
            RemoteRoomManagement(target, "main-$number", { now }, { 1000L }).apply {
                val huge = report(target = target)
                huge.getAsJsonArray("rooms").single().asJsonObject.addProperty("large", "x".repeat(200_000))
                publish(scope, "OPEN", huge)
            }
        }
        val local = RoomWire.obj("availability" to "UNSUPPORTED").apply { add("rooms", JsonArray()) }
        val result = aggregateRoomDiagnostics(local, workers)
        assertEquals("PARTIAL", result.str("availability")); assertTrue(result.get("truncated").asBoolean)
        assertTrue(result.toString().toByteArray(Charsets.UTF_8).size < 1_048_576)
        assertEquals(8, result.getAsJsonArray("workers").size())
        assertTrue(result.getAsJsonArray("workers").any { it.asJsonObject.get("aggregateReason")?.asString == "RESPONSE_LIMIT" })
    }

    @Test fun `first observation of old cached diagnostics is not promoted to fresh`() {
        val cache = RemoteRoomManagement(ref, "main-0", { now }, { 60_000L })
        cache.publish(scope, "OPEN", report())
        assertEquals("STALE", cache.diagnostics().str("quality"))
        assertEquals("UNAVAILABLE", cache.diagnostics().str("availability"))
        assertEquals("VALUE", cache.context().str("status"), "Host control remains usable for recovery")
    }

    @Test fun `owner delayed consumption expires both completed response publications at five seconds`() {
        for (delay in listOf(5L, 6L)) {
            now = 1L
            val worker = cache(); worker.publish(scope, "OPEN", report())
            val sentAt = now
            val loopStartedAt = now + Duration.ofMillis(100).toNanos()
            val completed = java.util.concurrent.CompletableFuture.completedFuture(worker.wire()!!)
            assertTrue(completed.isDone, "RPC already completed before unrelated owner work blocks")
            now += Duration.ofSeconds(delay).toNanos()
            val value = completed.join()
            val consumed = WorkerSnapshotConsumption.capture(sentAt) { now }
            assertEquals(now, consumed.atNanos)
            assertTrue(consumed.elapsedNanos > loopStartedAt - sentAt)
            val supervisor = cache()
            supervisor.receive(value, consumed.elapsedNanos, consumed.atNanos)
            val state = tserver.runtime.room.RoomStateStore(ref, RoomSpecId("main-0"), RoomRole.GAME, { now })
            state.process(RoomProcessState.ALIVE)
            val remaining = consumed.remainingNanos(Duration.ofSeconds(5).toNanos())
            val descriptor = RoomDescriptor(ref, GameRoomSpec(RoomSpecId("main-0"), CompatibilityKey("115", "base")),
                RoomLifecycle.READY, GamePhase.LOBBY, AdmissionMode.OPEN, RoomCapacity(10, 0, 0),
                RedirectEndpoint("localhost", 5123), emptySet())
            assertTrue(state.sample(1, descriptor, Duration.ofNanos(remaining),
                Duration.ofNanos(WorkerSnapshotConsumption.FRESHNESS_NANOS - remaining)))
            assertEquals(0L, remaining)
            assertEquals(RoomSampleQuality.STALE, state.snapshot().quality)
            assertEquals("STALE", supervisor.diagnostics().str("quality"))
            assertEquals("UNAVAILABLE", supervisor.context().str("status"))
            assertEquals(0, supervisor.diagnostics().getAsJsonArray("rooms").size())
        }
    }
    @Test fun `management validation delay does not replace the consumption time anchor`() {
        val worker = cache(); worker.publish(scope, "OPEN", report())
        val wire = worker.wire()!!
        val sentAt = now
        now += Duration.ofSeconds(1).toNanos()
        val consumed = WorkerSnapshotConsumption.capture(sentAt) { now }
        now += Duration.ofSeconds(5).toNanos()
        val supervisor = cache()
        supervisor.receive(wire, consumed.elapsedNanos, consumed.atNanos)
        assertEquals("STALE", supervisor.diagnostics().str("quality"))
        assertEquals("UNAVAILABLE", supervisor.context().str("status"))
    }

}
