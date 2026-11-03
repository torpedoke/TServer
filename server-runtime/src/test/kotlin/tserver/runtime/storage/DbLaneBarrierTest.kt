package tserver.runtime.storage

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.io.*
import tserver.api.storage.*
import tserver.runtime.io.DbLaneTestFixture
import tserver.runtime.io.PluginIoRuntime
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DbLaneBarrierTest {
    @Test fun `same owner lookup returns FOUND only after the prior write commits`() = assertQueuedWriteBarrier(false)

    @Test fun `cross owner lookup cannot overtake the earlier accepted write`() = assertQueuedWriteBarrier(true)

    private fun assertQueuedWriteBarrier(crossOwner: Boolean) {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val oldOwner = runtime.owner(true, { true })
            val newOwner = runtime.owner(true, { true })
            val lookupOwner = if (crossOwner) newOwner else oldOwner
            val database = ControlledDatabase(fixture)
            val writer = LeasedPluginStorage(oldOwner, database)
            val reader = LeasedPluginStorage(lookupOwner, database)
            val blockers = fixture.blockDbWorkers(oldOwner)
            val writes = mutableListOf<StorageWriteResult>()
            val lookups = mutableListOf<CommitLookup>()
            val write = fixture.accepted(writer.write(KEY, COMMANDS,
                fixture.target(oldOwner).sink { writes += it }, fixture.ioOptions))
            val lookup = fixture.accepted(reader.findCommit(KEY,
                fixture.target(lookupOwner).sink { lookups += it }, fixture.ioOptions))
            assertTrue(write.snapshot().id < lookup.snapshot().id)
            assertEquals(TaskExecution.QUEUED, write.snapshot().execution)
            assertEquals(TaskExecution.QUEUED, lookup.snapshot().execution)

            // Exactly the old probe's schedule: oldOwner was the last selected owner and only one worker is released.
            blockers.first().gate.open()
            database.commitGate.awaitEntered()
            assertEquals(TaskExecution.RUNNING, write.snapshot().execution)
            assertEquals(TaskExecution.QUEUED, lookup.snapshot().execution)
            assertEquals(0, database.lookupCalls.get())
            assertNull(database.receipt.get())
            runtime.drain(maxCallbacks = 32, maxNanos = Long.MAX_VALUE)
            assertTrue(writes.isEmpty())
            assertTrue(lookups.isEmpty())

            database.commitGate.open()
            fixture.drainUntil { writes.isNotEmpty() && lookups.isNotEmpty() }
            assertEquals(StorageWriteState.COMMITTED, writes.single().state)
            assertEquals(CommitState.FOUND, lookups.single().state)
            assertEquals(database.receipt.get(), lookups.single().receipt)
            assertEquals(listOf("commit", "lookup"), database.events.toList())
        } finally { fixture.close() }
    }

    @Test fun `RUNNING timeout retains the lane and bytes until a late commit physically ends`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val oldOwner = runtime.owner(true, { true })
            val newOwner = runtime.owner(true, { true })
            val database = ControlledDatabase(fixture)
            val writes = mutableListOf<StorageWriteResult>()
            val write = fixture.accepted(LeasedPluginStorage(oldOwner, database).write(KEY, COMMANDS,
                fixture.target(oldOwner).sink { writes += it }, fixture.ioOptions.copy(timeoutMillis = 1)))
            database.commitGate.awaitEntered()
            val reservedWhileRunning = runtime.stats().reservedBytes
            assertTrue(reservedWhileRunning >= fixture.ioOptions.maxResultBytes)
            fixture.now.set(2_000_000L)
            fixture.drainUntil { writes.isNotEmpty() }
            assertEquals(StorageWriteState.UNKNOWN_COMMIT, writes.single().state)
            assertEquals(StorageFailure.OUTCOME_UNKNOWN, writes.single().failure)
            assertEquals(TaskExecution.RUNNING, write.snapshot().execution)
            assertEquals(TaskDelivery.EXECUTED, write.snapshot().delivery)
            assertTrue(write.snapshot().cancellationRequested)
            assertEquals(reservedWhileRunning, runtime.stats().reservedBytes)
            assertEquals(1, runtime.stats().outstanding)

            val lookups = mutableListOf<CommitLookup>()
            val lookup = fixture.accepted(LeasedPluginStorage(newOwner, database).findCommit(KEY,
                fixture.target(newOwner).sink { lookups += it }, fixture.ioOptions))
            assertLookupStillBehindRunningWrite(fixture, newOwner, database, lookup)
            assertEquals(reservedWhileRunning + 3L * fixture.ioOptions.maxResultBytes, runtime.stats().reservedBytes)
            assertEquals(3, runtime.stats().running)
            assertTrue(lookups.isEmpty())

            database.commitGate.open() // The fake deliberately commits despite cancellation, as an UNKNOWN operation may.
            fixture.drainUntil { lookups.isNotEmpty() && oldOwner.isDrained() }
            assertEquals(CommitState.FOUND, lookups.single().state)
            assertEquals(listOf("commit", "lookup"), database.events.toList())
            assertEquals(1, writes.size, "late success must not produce a second callback after UNKNOWN_COMMIT")
            assertEquals(TaskExecution.FINISHED, write.snapshot().execution)
            assertEquals(TaskDelivery.EXECUTED, write.snapshot().delivery)
            assertEquals(2L * fixture.ioOptions.maxResultBytes, runtime.stats().reservedBytes)
            assertFalse(write.cancel())
        } finally { fixture.close() }
    }

    @Test fun `RUNNING owner revocation drops delivery but keeps the lane until late commit`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val oldOwner = runtime.owner(true, { true })
            val database = ControlledDatabase(fixture)
            val writes = mutableListOf<StorageWriteResult>()
            val write = fixture.accepted(LeasedPluginStorage(oldOwner, database).write(KEY, COMMANDS,
                fixture.target(oldOwner).sink { writes += it }, fixture.ioOptions))
            database.commitGate.awaitEntered()
            val reservedWhileRunning = runtime.stats().reservedBytes
            oldOwner.close()
            assertFalse(oldOwner.isDrained())
            assertEquals(TaskExecution.RUNNING, write.snapshot().execution)
            assertEquals(TaskDelivery.DROPPED, write.snapshot().delivery)
            assertTrue(write.snapshot().cancellationRequested)
            assertEquals(reservedWhileRunning, runtime.stats().reservedBytes)
            assertEquals(1, runtime.stats().owners)

            // A replacement lease does not reset the old physical lane or its outstanding reservations.
            val replacement = runtime.owner(true, { true })
            val lookups = mutableListOf<CommitLookup>()
            val lookup = fixture.accepted(LeasedPluginStorage(replacement, database).findCommit(KEY,
                fixture.target(replacement).sink { lookups += it }, fixture.ioOptions))
            assertLookupStillBehindRunningWrite(fixture, replacement, database, lookup)
            assertEquals(reservedWhileRunning + 3L * fixture.ioOptions.maxResultBytes, runtime.stats().reservedBytes)
            assertEquals(2, runtime.stats().owners)
            assertTrue(writes.isEmpty())
            assertTrue(lookups.isEmpty())

            database.commitGate.open()
            fixture.drainUntil { lookups.isNotEmpty() && oldOwner.isDrained() }
            assertEquals(CommitState.FOUND, lookups.single().state)
            assertEquals(listOf("commit", "lookup"), database.events.toList())
            assertTrue(writes.isEmpty())
            assertEquals(TaskExecution.FINISHED, write.snapshot().execution)
            assertEquals(TaskDelivery.DROPPED, write.snapshot().delivery)
            assertEquals(1, runtime.stats().owners)
            assertEquals(2L * fixture.ioOptions.maxResultBytes, runtime.stats().reservedBytes)
            assertFalse(write.cancel())
        } finally { fixture.close() }
    }

    @Test fun `cancelled queued write cannot commit after a successful MISSING barrier`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val oldOwner = runtime.owner(true, { true })
            val newOwner = runtime.owner(true, { true })
            val database = ControlledDatabase(fixture)
            val blockers = fixture.blockDbWorkers(oldOwner)
            val writes = mutableListOf<StorageWriteResult>()
            val lookups = mutableListOf<CommitLookup>()
            val write = fixture.accepted(LeasedPluginStorage(oldOwner, database).write(KEY, COMMANDS,
                fixture.target(oldOwner).sink { writes += it }, fixture.ioOptions))
            val lookup = fixture.accepted(LeasedPluginStorage(newOwner, database).findCommit(KEY,
                fixture.target(newOwner).sink { lookups += it }, fixture.ioOptions))
            assertTrue(write.cancel())
            blockers.first().gate.open()
            fixture.drainUntil { writes.isNotEmpty() && lookups.isNotEmpty() }
            assertEquals(StorageWriteState.FAILED, writes.single().state)
            assertEquals(StorageFailure.CANCELLED, writes.single().failure)
            assertEquals(CommitState.MISSING, lookups.single().state)
            assertEquals(TaskExecution.FINISHED, lookup.snapshot().execution)
            assertEquals(TaskDelivery.EXECUTED, write.snapshot().delivery)
            assertEquals(0, database.writeCalls.get())

            database.commitGate.open()
            blockers.forEach { it.gate.open() }
            runtime.close()
            assertTrue(runtime.awaitTermination(5_000))
            assertNull(database.receipt.get())
            assertEquals(0, database.writeCalls.get())
            assertEquals(listOf("lookup"), database.events.toList())
        } finally { fixture.close() }
    }

    private fun assertLookupStillBehindRunningWrite(
        fixture: DbLaneTestFixture, owner: PluginIoRuntime.Owner, database: ControlledDatabase, lookup: TaskTicket,
    ) {
        // Sentinel lanes use both otherwise-idle DB workers. No elapsed-time/non-event assertion is needed.
        val first = fixture.block(owner, "sentinel-one")
        val second = fixture.block(owner, "sentinel-two")
        assertEquals(TaskExecution.RUNNING, first.ticket.snapshot().execution)
        assertEquals(TaskExecution.RUNNING, second.ticket.snapshot().execution)
        assertEquals(TaskExecution.QUEUED, lookup.snapshot().execution)
        assertEquals(TaskDelivery.RESERVED, lookup.snapshot().delivery)
        assertEquals(0, database.lookupCalls.get())
        assertNull(database.receipt.get())
    }

    /** No synchronization that could accidentally hide a scheduler overlap; this is not a SQLite substitute. */
    private class ControlledDatabase(fixture: DbLaneTestFixture) : StorageDatabase {
        override val lane = "controlled-shared-database"
        val commitGate = fixture.gate("before physical commit")
        val receipt = AtomicReference<CommitReceipt?>(null)
        val writeCalls = AtomicInteger()
        val lookupCalls = AtomicInteger()
        val events = ConcurrentLinkedQueue<String>()

        override fun write(key: MutationKey, commands: List<SqlCommand>, signal: CancellationSignal): StorageWriteResult {
            writeCalls.incrementAndGet()
            commitGate.block()
            val committed = CommitReceipt(key.value, "controlled-fingerprint", 1L)
            receipt.set(committed)
            events += "commit"
            return StorageWriteResult(StorageWriteState.COMMITTED, committed)
        }

        override fun findCommit(key: MutationKey, signal: CancellationSignal): CommitLookup {
            lookupCalls.incrementAndGet()
            events += "lookup"
            val committed = receipt.get()
            return if (committed == null) CommitLookup(CommitState.MISSING)
                else CommitLookup(CommitState.FOUND, committed)
        }

        override fun read(query: QuerySpec, signal: CancellationSignal): StorageReadResult =
            error("read is not used by the barrier fixture")

        override fun transact(request: TransactionRequest, signal: CancellationSignal): TransactionResult =
            error("transact is not used by the barrier fixture")
    }

    private companion object {
        val KEY = MutationKey("prior-write")
        val COMMANDS = listOf(SqlCommand("INSERT INTO wallet(id,coins) VALUES(?,?)",
            listOf(SqlValue.Integer(1L), SqlValue.Integer(7L))))
    }
}
