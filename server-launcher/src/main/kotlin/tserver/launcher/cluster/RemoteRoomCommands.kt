package tserver.launcher.cluster

import tserver.launcher.bootstrap.HostConsoleCommands
import tserver.launcher.bootstrap.consoleCommandText
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import tserver.game.MatchGeneration
import tserver.game.SessionId
import tserver.room.*
import tserver.runtime.command.*
import java.time.Duration
import java.util.UUID

/** A finite id validity window permits bounded durable deduplication without permitting old replays. */
internal object RemoteCommandProtocol {
    const val CAPACITY = 256
    const val QUEUE_CAPACITY = 32
    const val MAX_TEXT_BYTES = 4096
    const val MAX_OUTPUT_BYTES = 16384
    const val MAX_MESSAGES = 16
    const val MAX_WIRE_BYTES = MAX_OUTPUT_BYTES * 6 + 8192
    val ID_LIFETIME: Duration = Duration.ofMinutes(10)
    val RECEIPT_TIMEOUT: Duration = Duration.ofSeconds(20)
    private val idPattern = Regex("cmd\\.([0-9]{13})\\.([a-fA-F0-9-]{36})")

    fun issuedAt(id: String): Long {
        val match = requireNotNull(idPattern.matchEntire(id)) { "Invalid command request ID" }
        UUID.fromString(match.groupValues[2])
        return match.groupValues[1].toLong()
    }
    fun validTime(id: String, now: Long): RoomFailure? {
        val issued = issuedAt(id)
        return when {
            issued > now + 5_000 -> RoomFailure.INVALID_ARGUMENT
            now >= issued + ID_LIFETIME.toMillis() -> RoomFailure.EXPIRED
            else -> null
        }
    }
    fun scope(value: CommandScope): JsonObject = RoomWire.obj("session" to value.sessionId.value, "generation" to value.generation.value)
    fun scope(value: JsonObject): CommandScope {
        require(value.keySet() == setOf("session", "generation"))
        val session = value.str("session")
        require(session.isNotBlank() && session.length <= 512 && session.none(Char::isISOControl))
        val generation = value.get("generation")
        require(generation.isJsonPrimitive && generation.asJsonPrimitive.isNumber && generation.toString().matches(Regex("[0-9]{1,19}")))
        return CommandScope(SessionId(session), MatchGeneration(generation.asLong))
    }
    fun parse(o: JsonObject): RemoteRoomCommand {
        require(o.keySet().all { it in setOf("op", "version", "requestId", "_principal", "target", "scope", "text") })
        require(o.str("op") == "command")
        val id = o.str("requestId")
        issuedAt(id)
        val textValue = o.get("text")
        require(textValue.isJsonPrimitive && textValue.asJsonPrimitive.isString)
        val text = consoleCommandText(textValue.asString).trim(' ', '\t')
        require(!text.startsWith(".") && !text.startsWith("/")) { "Only one console prefix is supported" }
        require(text.isNotBlank() && text.length <= 1024 && text.toByteArray(Charsets.UTF_8).size <= MAX_TEXT_BYTES)
        require(text.none { it.isISOControl() && it != '\t' })
        val target = o.getAsJsonObject("target")
        require(target.keySet() == setOf("cluster", "server", "instance"))
        return RemoteRoomCommand(id, RoomWire.ref(target), scope(o.getAsJsonObject("scope")), text)
    }
    fun unknown(id: String, target: RoomRef, reason: String): JsonObject = RoomWire.ok(RoomWire.obj(
        "requestId" to id, "controlState" to "ACCEPTED", "receiptState" to "UNKNOWN", "reason" to reason,
        "businessCompletion" to "NOT_OBSERVED", "retrySafe" to false,
    ).apply { add("target", RoomWire.ref(target)); add("messages", JsonArray()) })
}

internal data class RemoteRoomCommand(val id: String, val target: RoomRef, val scope: CommandScope, val text: String) {
    fun request(): JsonObject = RoomWire.obj("op" to "command", "requestId" to id, "text" to text).apply {
        add("target", RoomWire.ref(target)); add("scope", RemoteCommandProtocol.scope(scope))
    }
    val fingerprint: String get() = ControlFingerprint.of(request())
}

/** Only intents are durable. After a restart they are UNKNOWN, never resubmitted automatically. */
internal interface RemoteCommandJournal {
    fun load(): Map<Int, JsonObject>
    fun put(slot: Int, value: JsonObject): RoomCall<Unit>
}

internal class DurableRemoteCommandJournal(private val store: DurableControlStore, private val kind: String) : RemoteCommandJournal {
    override fun load() = store.rows(kind).mapKeys { it.key.toInt() }
    override fun put(slot: Int, value: JsonObject) = store.asyncPut(kind, slot.toString(), value)
}

/**
 * HTTP only touches this short metadata lock. Journal polling and dispatch are owner-loop work;
 * neither plugins nor an engine callback is ever run while holding the metadata lock.
 */
internal class RemoteRoomCommands(
    private val journal: RemoteCommandJournal,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val clock: () -> Long = System::nanoTime,
    private val capacity: Int = RemoteCommandProtocol.CAPACITY,
    private val queueCapacity: Int = RemoteCommandProtocol.QUEUE_CAPACITY,
) {
    private data class Entry(
        val slot: Int, val command: RemoteRoomCommand, val hash: String, val started: Long,
        var stage: String = "QUEUED", var reply: JsonObject, var write: RoomCall<Unit>? = null,
    )
    private val lock = Any()
    private val entries = linkedMapOf<String, Entry>()
    private var wallHighWater = wallClock()
    private fun effectiveWall(): Long = maxOf(wallClock(), wallHighWater).also { wallHighWater = it }
    init {
        require(capacity > 0 && queueCapacity in 1..capacity)
        val restored = journal.load()
        restored.values.forEach { wallHighWater = maxOf(wallHighWater, it.get("clockHighWater")?.asLong ?: 0) }
        val now = effectiveWall()
        check(restored.size <= capacity && restored.keys.all { it in 0 until capacity }) { "Invalid command journal capacity" }
        restored.forEach { (slot, value) ->
            val id = value.str("requestId")
            val issued = RemoteCommandProtocol.issuedAt(id)
            // A backward clock must not erase a still-live tombstone.
            if (now < issued + RemoteCommandProtocol.ID_LIFETIME.toMillis()) {
                val command = RemoteRoomCommand(id, RoomWire.ref(value.getAsJsonObject("target")),
                    RemoteCommandProtocol.scope(value.getAsJsonObject("scope")), "")
                val hash = value.str("hash")
                check(hash.matches(Regex("[a-f0-9]{64}")) && id !in entries) { "Invalid command journal" }
                entries[id] = Entry(slot, command, hash, clock(), "FINISHED",
                    RemoteCommandProtocol.unknown(id, command.target, "PROCESS_RESTARTED"))
            }
        }
    }
    fun submit(request: JsonObject, validateNew: (RemoteRoomCommand) -> RoomFailure? = { null }): JsonObject {
        if (request.str("_principal") != "admin") return RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
        val command = RemoteCommandProtocol.parse(request)
        val fingerprint = command.fingerprint
        val validation = validateNew(command) // cached facts only, outside the ledger lock
        synchronized(lock) {
            sweep()
            RemoteCommandProtocol.validTime(command.id, effectiveWall())?.let { return RoomWire.reject(it) }
            entries[command.id]?.let { return if (it.hash == fingerprint) it.reply.deepCopy() else RoomWire.reject(RoomFailure.KEY_CONFLICT) }
            validation?.let { return RoomWire.reject(it) }
            if (entries.size >= capacity || entries.values.count { it.stage != "FINISHED" } >= queueCapacity)
                return RoomWire.reject(RoomFailure.LIMIT_REACHED)
            val slot = (0 until capacity).first { candidate -> entries.values.none { it.slot == candidate } }
            val reply = RoomWire.ok(RoomWire.obj("requestId" to command.id, "controlState" to "ACCEPTED",
                "receiptState" to "PENDING", "stage" to "QUEUED", "businessCompletion" to "NOT_OBSERVED", "retrySafe" to false).apply {
                add("target", RoomWire.ref(command.target)); add("scope", RemoteCommandProtocol.scope(command.scope)); add("messages", JsonArray())
            })
            entries[command.id] = Entry(slot, command, fingerprint, clock(), reply = reply)
            return reply.deepCopy()
        }
    }
    fun result(id: String, target: RoomRef): JsonObject = synchronized(lock) {
        sweep()
        entries[id]?.let { return@synchronized if (it.command.target == target) it.reply.deepCopy() else RoomWire.reject(RoomFailure.STALE_ROOM) }
        RemoteCommandProtocol.validTime(id, effectiveWall())?.let { return@synchronized RoomWire.reject(it) }
        RoomWire.reject(RoomFailure.NOT_FOUND)
    }
    fun contains(id: String): Boolean = synchronized(lock) { sweep(); id in entries }

    /** Start at most [limit] requests; unfinished callbacks expire, freeing pending admission capacity. */
    fun drain(limit: Int = 4, dispatch: (RemoteRoomCommand, Receipt) -> Unit) {
        require(limit > 0)
        val candidates = synchronized(lock) { sweep(); entries.values.filter { it.stage in setOf("QUEUED", "JOURNALING") }.take(limit) }
        candidates.forEach { entry ->
            val needsWrite = synchronized(lock) {
                if (entries[entry.command.id] !== entry || entry.stage == "FINISHED") return@forEach
                if (entry.stage == "QUEUED") {
                    entry.stage = "JOURNALING"; entry.reply.getAsJsonObject("value").addProperty("stage", "JOURNALING"); true
                } else false
            }
            if (needsWrite) {
                val highWater = synchronized(lock) { effectiveWall() }
                val intent = RoomWire.obj("requestId" to entry.command.id, "hash" to entry.hash, "clockHighWater" to highWater).apply {
                    add("target", RoomWire.ref(entry.command.target)); add("scope", RemoteCommandProtocol.scope(entry.command.scope))
                }
                val write = try { journal.put(entry.slot, intent) } catch (_: Exception) { RoomCall.completed(RoomResult.Unknown) }
                synchronized(lock) { entry.write = write }
            }
            val persisted = try { entry.write?.poll() } catch (_: Exception) { RoomResult.Unknown } ?: return@forEach
            val ready = synchronized(lock) {
                sweep()
                if (entries[entry.command.id] !== entry || entry.stage == "FINISHED") false
                else if (persisted !is RoomResult.Value) { finishUnknown(entry, "JOURNAL_UNCONFIRMED"); false }
                else { entry.stage = "DISPATCHED"; entry.reply.getAsJsonObject("value").addProperty("stage", "DISPATCHED"); true }
            }
            if (ready) try { dispatch(entry.command, Receipt(entry.command.id)) }
            catch (_: Exception) { Receipt(entry.command.id).unknown("DISPATCH_EXCEPTION") }
        }
    }

    inner class Receipt internal constructor(private val id: String) {
        private fun update(action: (Entry) -> Unit) = synchronized(lock) {
            sweep()
            entries[id]?.takeIf { it.stage != "FINISHED" }?.let(action)
            Unit
        }
        fun dispatchStatus(message: CommandMessage) = synchronized(lock) {
            sweep()
            entries[id]?.let { entry ->
                if (entry.reply.getAsJsonObject("value").str("receiptState") != "UNKNOWN")
                    entry.reply.getAsJsonObject("value").addProperty("dispatchStatus", message.status.name)
                if (entry.stage != "FINISHED" && message.status != CommandStatus.ACCEPTED) finishMessage(entry, message)
            }
            Unit
        }
        val reply: CommandReply get() = CommandReply { message -> update { entry -> finishMessage(entry, message) } }
        fun reject(reason: RoomFailure) = update { entry ->
            entry.stage = "FINISHED"
            entry.reply.getAsJsonObject("value").apply {
                addProperty("receiptState", "REJECTED"); addProperty("reason", reason.name); addProperty("stage", "FINISHED")
            }
        }
        fun unknown(reason: String) = update { finishUnknown(it, reason) }
        fun queryFailed(cause: String) = update { entry -> markQueryFailed(entry, cause) }
        private fun markQueryFailed(entry: Entry, cause: String) {
            val safeCause = cause.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{0,63}")) } ?: "INVALID_RESPONSE"
            finishUnknown(entry, "WORKER_QUERY_FAILED_$safeCause")
            entry.reply.getAsJsonObject("value").apply {
                // Preserve original operation identity even when a lookup used its own request ID.
                addProperty("requestId", entry.command.id); add("target", RoomWire.ref(entry.command.target))
                addProperty("retrySafe", false); addProperty("businessCompletion", "NOT_OBSERVED")
                addProperty("queryCause", safeCause)
            }
        }
        fun bridge(response: JsonObject, receiptQuery: Boolean) = update { entry ->
            if (response.str("status") != "VALUE") {
                val failure = response.str("status")
                if (receiptQuery) markQueryFailed(entry, failure)
                else if (failure == "OUTCOME_UNKNOWN") finishUnknown(entry, "WORKER_OUTCOME_UNKNOWN")
                else {
                    entry.stage = "FINISHED"
                    entry.reply.getAsJsonObject("value").apply {
                        addProperty("receiptState", "REJECTED"); addProperty("reason", failure); addProperty("stage", "FINISHED")
                    }
                }
            } else {
                val value = response.getAsJsonObject("value")
                require(value.str("requestId") == id && RoomWire.ref(value.getAsJsonObject("target")) == entry.command.target)
                require(value.str("receiptState") in setOf("PENDING", "RETURNED", "REJECTED", "UNKNOWN"))
                require(response.toString().toByteArray(Charsets.UTF_8).size <= RemoteCommandProtocol.MAX_WIRE_BYTES)
                entry.reply = response.deepCopy()
                if (value.str("receiptState") != "PENDING") entry.stage = "FINISHED"
            }
        }
        fun pending(): Boolean = synchronized(lock) { sweep(); entries[id]?.stage?.let { it != "FINISHED" } == true }
    }
    private fun finishMessage(entry: Entry, message: CommandMessage) {
        val value = entry.reply.getAsJsonObject("value")
        val messages = value.getAsJsonArray("messages")
        val currentBytes = messages.sumOf { it.asJsonObject.str("text").toByteArray(Charsets.UTF_8).size }
        val text = boundedUtf8(message.text, (RemoteCommandProtocol.MAX_OUTPUT_BYTES - currentBytes).coerceAtLeast(0))
        if (messages.size() < RemoteCommandProtocol.MAX_MESSAGES) messages.add(RoomWire.obj("status" to message.status.name, "text" to text))
        if (text != message.text || messages.size() >= RemoteCommandProtocol.MAX_MESSAGES) value.addProperty("outputTruncated", true)
        value.addProperty("commandStatus", message.status.name)
        value.addProperty("receiptState", "RETURNED")
        value.addProperty("stage", "FINISHED")
        entry.stage = "FINISHED"
    }
    private fun finishUnknown(entry: Entry, reason: String) {
        entry.reply.getAsJsonObject("value").apply {
            addProperty("receiptState", "UNKNOWN"); addProperty("reason", reason); addProperty("stage", "FINISHED")
        }
        entry.stage = "FINISHED"
    }
    /** Never evict a valid dedup key to make space for a newer mutation. */
    private fun sweep() {
        val wall = effectiveWall(); val now = clock()
        entries.values.forEach {
            if (it.stage != "FINISHED" && now - it.started >= RemoteCommandProtocol.RECEIPT_TIMEOUT.toNanos()) finishUnknown(it, "RECEIPT_TIMEOUT")
        }
        entries.entries.removeIf { wall >= RemoteCommandProtocol.issuedAt(it.key) + RemoteCommandProtocol.ID_LIFETIME.toMillis() }
    }
}

internal fun boundedUtf8(text: String, bytes: Int): String {
    if (text.length <= bytes / 3 && text.toByteArray(Charsets.UTF_8).size <= bytes) return text
    var used = 0; var index = 0
    while (index < text.length) {
        val point = text.codePointAt(index)
        val size = when { point <= 0x7f -> 1; point <= 0x7ff -> 2; point <= 0xffff -> 3; else -> 4 }
        if (used + size > bytes) break
        used += size; index += Character.charCount(point)
    }
    return text.substring(0, index)
}

/** One mutation send, bounded read-only receipt polling. A timed-out future never occupies a slot forever. */
internal class RemoteCommandForwarder(
    private val clock: () -> Long = System::nanoTime,
) {
    private data class Flight(
        val command: RemoteRoomCommand, val receipt: RemoteRoomCommands.Receipt,
        val rpc: (String, JsonObject, String) -> java.util.concurrent.CompletableFuture<JsonObject>,
        val targetCurrent: () -> Boolean, val began: Long, var sentAt: Long,
        var future: java.util.concurrent.CompletableFuture<JsonObject>?, var nextPoll: Long = 0, var querying: Boolean = false,
    )
    private val flights = linkedMapOf<String, Flight>()
    fun start(command: RemoteRoomCommand, receipt: RemoteRoomCommands.Receipt,
        targetCurrent: () -> Boolean,
        rpc: (String, JsonObject, String) -> java.util.concurrent.CompletableFuture<JsonObject>) {
        if (flights.size >= RemoteCommandProtocol.QUEUE_CAPACITY) { receipt.reject(RoomFailure.LIMIT_REACHED); return }
        if (!targetCurrent()) { receipt.reject(RoomFailure.STALE_ROOM); return }
        val now = clock()
        val future = try { rpc("command", command.request().apply { remove("op"); remove("requestId") }, command.id) }
            catch (_: Exception) { null }
        // Even a synchronous transport exception is uncertain: only ask about the original ID.
        flights[command.id] = Flight(command, receipt, rpc, targetCurrent, now, now, future)
    }
    fun step() {
        val now = clock()
        val iterator = flights.values.iterator()
        while (iterator.hasNext()) {
            val flight = iterator.next()
            if (!flight.receipt.pending()) { flight.future?.cancel(true); iterator.remove(); continue }
            if (now - flight.began >= RemoteCommandProtocol.RECEIPT_TIMEOUT.toNanos()) {
                flight.receipt.unknown("WORKER_RECEIPT_TIMEOUT"); flight.future?.cancel(true); iterator.remove(); continue
            }
            val future = flight.future
            if (future != null && (future.isDone || now - flight.sentAt >= Duration.ofSeconds(4).toNanos())) {
                if (future.isDone) try {
                    val response = future.join()
                    // Only the first send can be explicitly rejected. Later lookup failures leave
                    // the original command UNKNOWN, retaining the safe query cause and pinned identity.
                    if (flight.querying || response.str("status") != "OUTCOME_UNKNOWN")
                        flight.receipt.bridge(response, receiptQuery = flight.querying)
                } catch (_: Exception) {
                    if (flight.querying) flight.receipt.queryFailed("TRANSPORT_OR_RESPONSE_FAILURE")
                    // An uncertain first send still permits a read-only query below, never a resend.
                } else {
                    future.cancel(true)
                    if (flight.querying) flight.receipt.queryFailed("TIMEOUT")
                }
                flight.future = null; flight.nextPoll = now + Duration.ofMillis(200).toNanos()
            }
            if (!flight.receipt.pending()) { iterator.remove(); continue }
            if (!flight.targetCurrent()) {
                flight.receipt.unknown("WORKER_INSTANCE_CHANGED"); flight.future?.cancel(true); iterator.remove(); continue
            }
            if (flight.future == null && now >= flight.nextPoll) {
                flight.sentAt = now
                flight.querying = true
                flight.future = try {
                    flight.rpc("command-result", RoomWire.obj("operationId" to flight.command.id).apply {
                        add("target", RoomWire.ref(flight.command.target))
                    }, UUID.randomUUID().toString())
                } catch (_: Exception) { flight.receipt.queryFailed("TRANSPORT_FAILURE"); null }
            }
        }
    }
    fun close() {
        flights.values.forEach { it.receipt.unknown("SUPERVISOR_STOPPED"); it.future?.cancel(true) }
        flights.clear()
    }
    internal val pendingCount: Int get() = flights.size
}

/** Both local stdin and authenticated worker input use this owner-only console route. */
internal class RemoteConsoleRouter(
    private val controls: HostConsoleCommands<*>,
    private val currentScope: () -> CommandScope?,
    private val roomRoute: () -> Pair<CommandDispatcher, CommandScope>?,
) {
    private val owner = Thread.currentThread()
    fun submit(raw: String, scope: CommandScope?, reply: CommandReply): CommandMessage {
        check(Thread.currentThread() === owner) { "Console routing is owner-loop only" }
        if (scope != currentScope()) return CommandMessage(CommandStatus.STALE, "房间或对局已改变，命令未执行").also(reply::send)
        val text = consoleCommandText(raw)
        val normalized = controls.normalize(text)
        val route = if (controls.handles(normalized)) null else roomRoute()
        return if (route == null) controls.dispatcher.submit(normalized, CommandInvocation(CommandSource.Console, scope, reply))
        else route.first.submit(text, CommandInvocation(CommandSource.Console, route.second, reply))
    }
}
