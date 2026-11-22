package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.api.io.*
import tserver.api.storage.*
import tserver.runtime.io.IoScope
import tserver.runtime.io.PluginIoRuntime
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginLifecycle
import tserver.runtime.plugin.StorageImportGrant
import tserver.storage.jdbc.SqliteStorageBackend
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class SharedStorageLaneBarrierTest {
    @Test fun `cross owner import lookups cannot precede the earlier accepted real SQLite commit`(@TempDir root: Path) {
        val catalog = sharedCatalog(root.resolve("plugins"))
        val beforeCommit = CountDownLatch(1)
        val allowCommit = CountDownLatch(1)
        val releaseBlockers = List(3) { CountDownLatch(1) }
        val committed = AtomicBoolean(false)
        val gateTimedOut = AtomicBoolean(false)
        val native = PluginNativeServices(
            SqliteStorageBackend(root.resolve("sqlite"), commitBoundary = { after ->
                if (after) committed.set(true)
                else {
                    beforeCommit.countDown()
                    awaitRelease(allowCommit, gateTimedOut)
                }
            }),
            PluginIoRuntime(workers = 1, nanoTime = { 0L }),
        )
        try {
            native.prepare(catalog)
            val store = catalog.descriptors.single { it.id == STORE }
            val oldImporter = catalog.descriptors.single { it.id == OLD }
            val newImporter = catalog.descriptors.single { it.id == NEW }
            native.beginEnable(store)
            native.enableSucceeded(store)
            assertTrue(native.ready(oldImporter) && native.ready(newImporter))
            val oldOwner = native.owner(false, { true }) { IoScope("isolated-room", 1L, 0L) }
            val newOwner = native.owner(false, { true }) { IoScope("isolated-room", 1L, 0L) }
            val oldTarget = (oldOwner.targets.currentRoom() as CallbackTargetResult.Captured).target
            val newTarget = (newOwner.targets.currentRoom() as CallbackTargetResult.Captured).target
            val writer = native.storage(oldImporter, oldOwner)
            val reader = native.storage(newImporter, newOwner)
            val blockers = (0..2).map { index ->
                val entered = CountDownLatch(1)
                val ticket = accepted(oldOwner.submitLane(OPTIONS, oldTarget.sink<IoResult> { }, "blocker-$index", IoWork {
                    entered.countDown()
                    awaitRelease(releaseBlockers[index], gateTimedOut)
                    IoValue.Null
                }))
                assertTrue(entered.await(5, TimeUnit.SECONDS), "all three DB workers must be occupied")
                ticket
            }
            val key = MutationKey("accepted-earlier")
            val writes = mutableListOf<StorageWriteResult>()
            val lookups = mutableListOf<CommitLookup>()
            val missing = mutableListOf<CommitLookup>()
            val callbackBeforeCommit = AtomicBoolean(false)
            val write = accepted(writer.write(key,
                listOf(SqlCommand("INSERT INTO wallet(id,coins) VALUES(?,?)", listOf(SqlValue.Integer(1L), SqlValue.Integer(7L)))),
                oldTarget.sink { writes += it }, OPTIONS))
            val lookup = accepted(reader.findCommit(key, newTarget.sink {
                if (!committed.get()) callbackBeforeCommit.set(true)
                lookups += it
            }, OPTIONS))
            val missingLookup = accepted(reader.findCommit(MutationKey("absent-key"), newTarget.sink {
                if (!committed.get()) callbackBeforeCommit.set(true)
                missing += it
            }, OPTIONS))
            assertTrue(write.snapshot().id < lookup.snapshot().id)
            assertTrue(lookup.snapshot().id < missingLookup.snapshot().id)
            assertTrue(listOf(write, lookup, missingLookup).all { it.snapshot().execution == TaskExecution.QUEUED })

            // The old owner was selected last. One worker is now free, the other two stay gated.
            // Before the fix owner round-robin ran the new owner's lookup and returned MISSING first.
            releaseBlockers.first().countDown()
            assertTrue(beforeCommit.await(5, TimeUnit.SECONDS), "prior write must reach the real pre-COMMIT hook")
            assertFalse(committed.get())
            assertEquals(TaskExecution.RUNNING, write.snapshot().execution)
            assertTrue(blockers.drop(1).all { it.snapshot().execution == TaskExecution.RUNNING })
            assertEquals(TaskExecution.QUEUED, lookup.snapshot().execution)
            assertEquals(TaskExecution.QUEUED, missingLookup.snapshot().execution)
            native.drain()
            assertTrue(writes.isEmpty() && lookups.isEmpty() && missing.isEmpty())

            allowCommit.countDown()
            awaitState {
                native.drain()
                writes.isNotEmpty() && lookups.isNotEmpty() && missing.isNotEmpty()
            }
            assertTrue(committed.get())
            assertEquals(StorageWriteState.COMMITTED, writes.single().state)
            assertEquals(CommitState.FOUND, lookups.single().state)
            assertEquals(writes.single().receipt, lookups.single().receipt)
            assertEquals(CommitState.MISSING, missing.single().state)
            assertFalse(callbackBeforeCommit.get(), "neither FOUND nor MISSING may precede the prior physical commit")
        } finally {
            allowCommit.countDown()
            releaseBlockers.forEach { it.countDown() }
            assertTrue(native.finishClose(5_000), "release workers, SQLite connections and the isolated data-root lock")
            assertFalse(gateTimedOut.get(), "a gate watchdog must not establish the tested ordering")
        }
    }

    private fun sharedCatalog(directory: Path): PluginCatalog {
        Files.createDirectories(directory)
        val schema = "CREATE TABLE wallet(id INTEGER PRIMARY KEY, coins INTEGER NOT NULL);"
        val checksum = MessageDigest.getInstance("SHA-256").digest(schema.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        fun metadata(id: String) = "id=$id\nname=Lane test\nversion=1\nauthor=Tests\n" +
            "api-version=${PluginApiLevel.CURRENT}\nmain=example.UnusedLaneFixture\n"
        writeJar(directory.resolve("store.jar"), mapOf(
            "tserver-plugin.properties" to (metadata(STORE) + "lifecycle=application\n" +
                "storage.namespace=$STORE\nstorage.migrations=storage/migrations.properties\n"),
            "storage/migrations.properties" to "version=1\n1.path=storage/001.sql\n1.sha256=$checksum\n",
            "storage/001.sql" to schema,
        ))
        listOf(OLD, NEW).forEach { id ->
            writeJar(directory.resolve("$id.jar"), mapOf("tserver-plugin.properties" to
                (metadata(id) + "lifecycle=room\nstorage.import=$STORE\n")))
        }
        return PluginCatalog.scan(directory, storageImports = mapOf(
            OLD to StorageImportGrant(STORE, PluginLifecycle.ROOM),
            NEW to StorageImportGrant(STORE, PluginLifecycle.ROOM),
        )).also { assertEquals(setOf(STORE, OLD, NEW), it.descriptors.map { descriptor -> descriptor.id }.toSet()) }
    }

    private fun writeJar(path: Path, entries: Map<String, String>) {
        JarOutputStream(Files.newOutputStream(path)).use { jar ->
            entries.forEach { (name, text) ->
                jar.putNextEntry(JarEntry(name))
                jar.write(text.toByteArray(Charsets.UTF_8))
                jar.closeEntry()
            }
        }
    }

    private fun accepted(submission: IoSubmission): TaskTicket = when (submission) {
        is IoSubmission.Accepted -> submission.ticket
        is IoSubmission.Rejected -> throw AssertionError("Unexpected rejection: ${submission.reason}")
    }

    private fun awaitRelease(gate: CountDownLatch, timedOut: AtomicBoolean) {
        if (!gate.await(10, TimeUnit.SECONDS)) {
            timedOut.set(true)
            error("Gate watchdog expired")
        }
    }

    private fun awaitState(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate()) {
            assertTrue(System.nanoTime() - deadline < 0, "SQLite barrier callbacks did not arrive")
            Thread.yield()
        }
    }

    private companion object {
        const val STORE = "lane-test-store"
        const val OLD = "lane-test-old"
        const val NEW = "lane-test-new"
        val OPTIONS = IoOptions(timeoutMillis = 60_000)
    }
}
