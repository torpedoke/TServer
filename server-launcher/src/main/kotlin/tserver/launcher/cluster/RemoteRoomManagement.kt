package tserver.launcher.cluster

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import tserver.room.*
import tserver.runtime.command.CommandScope
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/** Immutable wire publication. No HTTP path reaches the host, session, plugin callbacks or engine. */
internal class RemoteRoomManagement(
    val ref: RoomRef, val spec: String, private val clock: () -> Long = System::nanoTime,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private data class Sample(val value: JsonObject, val receivedAt: Long, val remaining: Long)
    private val sample = AtomicReference<Sample?>()
    private var sequence = 0L
    private var lastDiagnosticsKey: String? = null
    private var lastScope: CommandScope? = null
    private var invalidatedDiagnosticsKey: String? = null
    private var diagnosticsAt = 0L
    private var lastRemoteSequence = -1L
    private val freshness = Duration.ofSeconds(5).toNanos()
    private val maxDiagnosticsBytes = 262144

    /** Owner-loop only. A cached room diagnostic sequence does not gain a new lifetime. */
    fun publish(scope: CommandScope?, hostState: String, diagnostics: JsonObject?) {
        val now = clock()
        val rooms = diagnostics?.getAsJsonArray("rooms")
        val known = hostState !in setOf("CLOSED", "STOPPED") && diagnostics?.get("availability")?.asString == "AVAILABLE" &&
            rooms != null && rooms.size() > 0 && rooms.all { RoomWire.ref(it.asJsonObject.getAsJsonObject("room")) == ref }
        val bounded = diagnostics != null && diagnostics.toString().toByteArray(Charsets.UTF_8).size <= maxDiagnosticsBytes
        val key = if (known && bounded) rooms!!.joinToString("|") { e ->
            val r = e.asJsonObject
            r.get("room").toString() + ":" + r.get("sequence").toString() + ":" + r.get("sampledAt").toString()
        } else null
        if (lastScope != null && lastScope != scope) invalidatedDiagnosticsKey = lastDiagnosticsKey
        lastScope = scope
        if (key != null && key != lastDiagnosticsKey) {
            // The first time we see a cached publication, preserve its source age as well.
            val ageMillis = rooms!!.maxOf { room ->
                val sampledAt = try { java.time.Instant.parse(room.asJsonObject.str("sampledAt")).toEpochMilli() }
                    catch (_: Exception) { Long.MIN_VALUE }
                val wall = wallClock()
                if (sampledAt == Long.MIN_VALUE || sampledAt > wall + 5_000) 5_000L
                else (wall - sampledAt).coerceIn(0, 5_000L)
            }
            diagnosticsAt = now - Duration.ofMillis(ageMillis).toNanos()
        }
        if (key != null) lastDiagnosticsKey = key
        val validKey = key != null && key != invalidatedDiagnosticsKey
        val diagnosticRemaining = if (!validKey) 0L else (freshness - (now - diagnosticsAt).coerceAtLeast(0)).coerceAtLeast(0)
        val value = RoomWire.obj("schema" to 1, "spec" to spec, "hostState" to hostState, "sequence" to ++sequence,
            "remainingNanos" to freshness, "diagnosticsRemainingNanos" to diagnosticRemaining,
            "diagnosticsQuality" to when {
                !bounded && diagnostics != null -> "LIMIT_REACHED"
                !known -> if (hostState in setOf("CLOSED", "STOPPED")) "NO_ROOM" else "NOT_READY"
                diagnosticRemaining == 0L -> "STALE"
                else -> "FRESH"
            }).apply {
            add("target", RoomWire.ref(ref))
            scope?.let { add("scope", RemoteCommandProtocol.scope(it)) }
            if (key != null) add("diagnostics", diagnostics!!.deepCopy())
        }
        sample.set(Sample(value, now, freshness))
    }
    /** Supervisor owner-loop only; subtract full RPC travel time conservatively. */
    fun receive(value: JsonObject, elapsedNanos: Long, consumedAtNanos: Long = clock()) {
        require(value.get("schema").asInt == 1 && RoomWire.ref(value.getAsJsonObject("target")) == ref && value.str("spec") == spec)
        require(value.toString().toByteArray(Charsets.UTF_8).size <= maxDiagnosticsBytes + 8192)
        val sequence = value.get("sequence").asLong
        require(sequence >= 0)
        value.getAsJsonObject("scope")?.let(RemoteCommandProtocol::scope)
        val copy = value.deepCopy()
        for (field in listOf("remainingNanos", "diagnosticsRemainingNanos")) {
            val remaining = copy.get(field).asLong
            require(remaining in 0..freshness)
            copy.addProperty(field, (remaining - elapsedNanos.coerceAtLeast(0)).coerceAtLeast(0))
        }
        if (sequence <= lastRemoteSequence) return // Retransmission must not refresh stale facts.
        lastRemoteSequence = sequence
        sample.set(Sample(copy, consumedAtNanos, copy.get("remainingNanos").asLong))
    }
    fun invalidate() { sample.set(null) }
    fun wire(): JsonObject? = sample.get()?.let { current ->
        val elapsed = (clock() - current.receivedAt).coerceAtLeast(0)
        current.value.deepCopy().apply {
            addProperty("remainingNanos", (current.remaining - elapsed).coerceAtLeast(0))
            addProperty("diagnosticsRemainingNanos", (current.value.get("diagnosticsRemainingNanos").asLong - elapsed).coerceAtLeast(0))
        }
    }
    fun context(): JsonObject {
        val value = wire() ?: return RoomWire.reject(RoomFailure.NOT_READY)
        if (value.get("remainingNanos").asLong <= 0) return RoomWire.reject(RoomFailure.UNAVAILABLE)
        if (!value.has("scope")) return RoomWire.reject(RoomFailure.NOT_READY)
        value.remove("diagnostics"); value.remove("diagnosticsQuality"); value.remove("diagnosticsRemainingNanos")
        return RoomWire.ok(value)
    }
    fun validate(command: RemoteRoomCommand): RoomFailure? {
        if (command.target != ref) return RoomFailure.STALE_ROOM
        val current = context()
        if (current.str("status") != "VALUE") return RoomFailure.valueOf(current.str("status"))
        return if (RemoteCommandProtocol.scope(current.getAsJsonObject("value").getAsJsonObject("scope")) == command.scope) null else RoomFailure.STALE_ROOM
    }
    fun diagnostics(): JsonObject {
        val value = wire()
        val fresh = value != null && value.get("remainingNanos").asLong > 0 && value.get("diagnosticsRemainingNanos").asLong > 0 && value.str("diagnosticsQuality") == "FRESH"
        val quality = when {
            value == null -> "NOT_READY"
            value.get("remainingNanos").asLong <= 0 -> "STALE"
            value.str("diagnosticsQuality") == "FRESH" && !fresh -> "STALE"
            else -> value.str("diagnosticsQuality")
        }
        return (if (fresh) value!!.getAsJsonObject("diagnostics").deepCopy() else RoomWire.obj("availability" to "UNAVAILABLE").apply { add("rooms", JsonArray()) }).apply {
            add("target", RoomWire.ref(ref)); addProperty("spec", spec); addProperty("quality", quality)
            addProperty("sampleRemainingNanos", if (fresh) minOf(value!!.get("remainingNanos").asLong, value.get("diagnosticsRemainingNanos").asLong) else 0)
            addProperty("isolatedWorkerAvailability", if (fresh) "AVAILABLE" else "UNAVAILABLE")
        }
    }
}

/** Aggregate only supplied owner publications. Missing/stale instances remain visible and unavailable. */
internal fun aggregateRoomDiagnostics(local: JsonObject, workers: Collection<RemoteRoomManagement>): JsonObject {
    val result = local.deepCopy()
    val rooms = JsonArray()
    var bytes = 0
    var omitted = false
    fun include(room: com.google.gson.JsonElement): Boolean {
        val size = room.toString().toByteArray(Charsets.UTF_8).size
        if (rooms.size() >= 64 || bytes + size > 700_000) { omitted = true; return false }
        bytes += size; rooms.add(room.deepCopy()); return true
    }
    local.getAsJsonArray("rooms")?.forEach { include(it) }
    result.add("rooms", rooms)
    val facts = workers.take(64).map { it.diagnostics() }
    if (workers.size > 64) omitted = true
    val metadata = JsonArray()
    facts.forEach { diagnostic ->
        var included = false
        if (diagnostic.str("availability") == "AVAILABLE") diagnostic.getAsJsonArray("rooms").forEach {
            if (include(it)) included = true
        }
        metadata.add(diagnostic.deepCopy().apply {
            remove("rooms"); addProperty("aggregateIncluded", included)
            if (!included && diagnostic.str("availability") == "AVAILABLE") addProperty("aggregateReason", "RESPONSE_LIMIT")
        })
    }
    val workerAvailability = when {
        workers.isEmpty() -> "UNSUPPORTED"
        facts.all { it.str("availability") == "AVAILABLE" } && !omitted -> "AVAILABLE"
        facts.any { it.str("availability") == "AVAILABLE" } -> "PARTIAL"
        else -> "UNAVAILABLE"
    }
    result.addProperty("isolatedWorkerAvailability", workerAvailability)
    result.addProperty("availability", when {
        rooms.size() == 0 -> if (workers.isEmpty() && local.str("availability") == "UNSUPPORTED") "UNSUPPORTED" else "UNAVAILABLE"
        workerAvailability in setOf("UNAVAILABLE", "PARTIAL") || omitted -> "PARTIAL"
        else -> "AVAILABLE"
    })
    result.addProperty("scope", "LOCAL_SUPERVISOR")
    result.addProperty("truncated", omitted)
    result.add("workers", metadata)
    return result
}

/** Capture when the owner consumes the completed response, never at the start of its loop. */
internal data class WorkerSnapshotConsumption(val atNanos: Long, val elapsedNanos: Long) {
    fun remainingNanos(sourceRemainingNanos: Long): Long =
        (sourceRemainingNanos - elapsedNanos).coerceIn(0, FRESHNESS_NANOS)

    companion object {
        val FRESHNESS_NANOS: Long = Duration.ofSeconds(5).toNanos()
        fun capture(sentAtNanos: Long, clock: () -> Long = System::nanoTime): WorkerSnapshotConsumption {
            val consumedAt = clock()
            return WorkerSnapshotConsumption(consumedAt, (consumedAt - sentAtNanos).coerceAtLeast(0))
        }
    }
}
