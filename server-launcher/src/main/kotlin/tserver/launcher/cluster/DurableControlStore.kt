package tserver.launcher.cluster

import com.google.gson.*
import tserver.room.*
import tserver.runtime.room.*
import java.nio.channels.FileChannel
import java.nio.file.*
import java.sql.DriverManager
import java.time.Duration
import java.util.concurrent.*

/** Single local writer, FULL SQLite commits. A process lock prevents two applications owning one home. */
internal class DurableControlStore(path: Path) : AutoCloseable {
    private val lockFile: FileChannel
    private val processLock: java.nio.channels.FileLock
    private val database: java.sql.Connection
    private val writer = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(128),
        ThreadFactory { Thread(it, "control-journal").apply { isDaemon = true } })
    init {
        Files.createDirectories(path.toAbsolutePath().parent)
        lockFile = FileChannel.open(path.resolveSibling(path.fileName.toString() + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        processLock = try { requireNotNull(lockFile.tryLock()) { "Control home is already owned by another process" } }
            catch (e: Exception) { lockFile.close(); throw e }
        try {
            val connection = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
            try {
                connection.createStatement().use { s ->
                    s.execute("PRAGMA journal_mode=WAL"); s.execute("PRAGMA synchronous=FULL"); s.execute("PRAGMA busy_timeout=3000")
                    s.execute("CREATE TABLE IF NOT EXISTS control_state (kind TEXT NOT NULL, id TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(kind,id))")
                    s.execute("CREATE INDEX IF NOT EXISTS control_unresolved_transfers ON control_state(kind, id) WHERE $UNRESOLVED_TRANSFERS")
                }
                database = connection
            } catch (error: Exception) {
                try { connection.close() } catch (closeError: Exception) { error.addSuppressed(closeError) }
                throw error
            }
        } catch (e: Exception) { processLock.release(); lockFile.close(); throw e }
    }
    @Synchronized fun rows(kind: String): Map<String, JsonObject> = database.prepareStatement("SELECT id,value FROM control_state WHERE kind=? ORDER BY id").use { s ->
        s.setString(1, kind); s.executeQuery().use { r -> buildMap { while (r.next()) put(r.getString(1), JsonParser.parseString(r.getString(2)).asJsonObject) } }
    }
    @Synchronized fun put(kind: String, id: String, value: JsonObject) {
        database.prepareStatement("INSERT INTO control_state(kind,id,value) VALUES(?,?,?) ON CONFLICT(kind,id) DO UPDATE SET value=excluded.value").use { s ->
            s.setString(1,kind); s.setString(2,id); s.setString(3,RoomWire.gson.toJson(value)); s.executeUpdate()
        }
    }
    @Synchronized fun get(kind: String, id: String): JsonObject? = database.prepareStatement("SELECT value FROM control_state WHERE kind=? AND id=?").use { s ->
        s.setString(1,kind); s.setString(2,id); s.executeQuery().use { r -> if (r.next()) JsonParser.parseString(r.getString(1)).asJsonObject else null }
    }
    @Synchronized
    fun unresolvedTransfers(limit: Int): List<JsonObject> {
        val sql = """
            SELECT value FROM control_state
            WHERE $UNRESOLVED_TRANSFERS
            ORDER BY id LIMIT ?
        """.trimIndent()
        return database.prepareStatement(sql).use { statement ->
            statement.setInt(1, limit)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(JsonParser.parseString(rows.getString(1)).asJsonObject) }
            }
        }
    }
    @Synchronized fun nextGeneration(id: String): Long {
        val previous = rows("generation")[id]?.get("value")?.asLong ?: 0
        check(previous != Long.MAX_VALUE)
        return (previous + 1).also { put("generation", id, RoomWire.obj("value" to it)) }
    }
    fun asyncPut(kind: String, id: String, value: JsonObject): RoomCall<Unit> {
        val future = CompletableFuture<RoomResult<Unit>>()
        val immutable = value.deepCopy()
        try { writer.execute { try { put(kind,id,immutable); future.complete(RoomResult.Value(Unit)) }
            catch (_: Exception) { future.complete(RoomResult.Rejected(RoomFailure.UNAVAILABLE)) } } }
        catch (_: RejectedExecutionException) { future.complete(RoomResult.Rejected(RoomFailure.LIMIT_REACHED)) }
        return RoomCall { future.getNow(null) }
    }
    override fun close() {
        writer.shutdown()
        check(writer.awaitTermination(10, TimeUnit.SECONDS)) { "Journal writer did not stop" }
        synchronized(this) { try { database.close() } finally { processLock.release(); lockFile.close() } }
    }

    private companion object {
        const val UNRESOLVED_TRANSFERS = "kind = 'transfer' AND COALESCE(json_extract(value, '$.state'), '') " +
            "NOT IN ('ADMITTED', 'REJECTED', 'REDIRECT_SUBMITTED', 'ABANDONED')"
    }
}

internal class SqliteTransferJournal(private val store: DurableControlStore, private val maxActive: Int) : TransferJournal {
    override fun load(): List<TransferCheckpoint> {
        // Terminal history remains queryable by ID and cannot occupy recovery slots.
        val active = store.unresolvedTransfers(maxActive + 1)
        check(active.size <= maxActive) { "Too many unresolved transfers" }
        return active.map(::decode)
    }
    override fun save(checkpoint: TransferCheckpoint) = store.asyncPut("transfer", checkpoint.request.id.value, encode(checkpoint))
    companion object {
        fun encode(c: TransferCheckpoint): JsonObject = RoomWire.obj(
            "id" to c.request.id.value, "protocol" to c.request.route.compatibility.protocol, "content" to c.request.route.compatibility.content,
            "budgetNanos" to c.request.budget.duration.toNanos(), "state" to c.snapshot.state.name, "failure" to c.snapshot.failure?.name,
            "reserveAttempted" to c.reserveAttempted, "redirectAttempted" to c.redirectAttempted, "created" to c.createdAtMillis,
        ).apply {
            add("source", RoomWire.connection(c.request.source)); c.snapshot.target?.let { add("target", RoomWire.ref(it)) }
            add("route", when (val t = c.request.route.target) {
                is JoinTarget.Room -> RoomWire.obj("type" to "ROOM").apply { add("ref", RoomWire.ref(t.ref)) }
                is JoinTarget.Pool -> RoomWire.obj("type" to "POOL", "cluster" to t.ref.cluster.value, "pool" to t.ref.pool.value)
                is JoinTarget.External -> RoomWire.obj("type" to "EXTERNAL").apply { add("endpoint", RoomWire.endpoint(t.endpoint)) }
            })
        }
        fun decode(o: JsonObject): TransferCheckpoint {
            val id = TransferId(o.str("id")); val source = RoomWire.connection(o.getAsJsonObject("source")); val r = o.getAsJsonObject("route")
            val target = when (r.str("type")) {
                "ROOM" -> JoinTarget.Room(RoomWire.ref(r.getAsJsonObject("ref")))
                "POOL" -> JoinTarget.Pool(PoolRef(ClusterId(r.str("cluster")), PoolId(r.str("pool"))))
                "EXTERNAL" -> JoinTarget.External(RoomWire.endpoint(r.getAsJsonObject("endpoint")))
                else -> error("Unknown saved route")
            }
            return TransferCheckpoint(TransferRequest(id, source, RouteRequest(target, CompatibilityKey(o.str("protocol"),o.str("content"))),
                RequestBudget(o.get("budgetNanos")?.asLong?.let(Duration::ofNanos) ?: Duration.ofMillis(o.get("budgetMs").asLong))), TransferSnapshot(id,source,TransferState.valueOf(o.str("state")),
                o.getAsJsonObject("target")?.let(RoomWire::ref), o.get("failure")?.takeUnless { it.isJsonNull }?.asString?.let(RoomFailure::valueOf)),
                o.get("reserveAttempted").asBoolean,o.get("redirectAttempted").asBoolean,o.get("created").asLong)
        }
    }
}
