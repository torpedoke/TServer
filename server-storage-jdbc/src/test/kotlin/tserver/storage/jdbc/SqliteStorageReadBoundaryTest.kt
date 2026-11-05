package tserver.storage.jdbc

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.storage.CommitState
import tserver.api.storage.MutationKey
import tserver.api.storage.QuerySpec
import tserver.api.storage.StorageFailure
import tserver.api.storage.StorageReadResult
import tserver.api.storage.StorageWriteState
import tserver.storage.jdbc.SqliteStorageBackendTest.Companion.fixture
import tserver.storage.jdbc.SqliteStorageBackendTest.Companion.insert
import tserver.storage.jdbc.SqliteStorageBackendTest.Companion.signal
import java.nio.file.Path

class SqliteStorageReadBoundaryTest {
    @Test
    fun s1ReadAfterRollbackFailureReturnsStructuredFailureAndReopensCleanly(@TempDir root: Path) {
        val descriptor = fixture(root)
        val data = root.resolve("data")
        val key = MutationKey("read-after-rollback-failure")
        SqliteStorageBackend(data, rollbackBoundary = { error("injected rollback failure") }).use { backend ->
            val database = requireNotNull(backend.prepare(descriptor))
            val write = database.write(key, listOf(insert(1, 3), insert(1, 4)), signal)
            assertEquals(StorageWriteState.UNKNOWN_COMMIT, write.state)
            assertEquals(StorageFailure.OUTCOME_UNKNOWN, write.failure)
            assertEquals(CommitState.UNKNOWN, database.findCommit(key, signal).state)

            val read = assertDoesNotThrow<StorageReadResult> {
                database.read(QuerySpec("SELECT id FROM wallet"), signal)
            }
            assertEquals(StorageFailure.EXECUTION_FAILED, read.failure)
            assertNull(read.rows)
        }

        SqliteStorageBackend(data).use { backend ->
            val database = requireNotNull(backend.prepare(descriptor))
            val commit = database.findCommit(key, signal)
            assertEquals(CommitState.MISSING, commit.state)
            assertNull(commit.receipt)
            val read = database.read(QuerySpec("SELECT id FROM wallet"), signal)
            assertNull(read.failure)
            assertNotNull(read.rows)
            assertTrue(requireNotNull(read.rows).rows.isEmpty())
        }
    }

    @Test
    fun s2EmptyAsciiColumnsRejectOneByteBudget(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val database = requireNotNull(backend.prepare(fixture(root)))
            val read = database.read(QuerySpec("SELECT id FROM wallet", maxBytes = 1), signal)

            assertEquals(StorageFailure.LIMIT_EXCEEDED, read.failure)
            assertNull(read.rows)
        }
    }

    @Test
    fun s2EmptyAsciiColumnsFitExactTwoByteBudget(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val database = requireNotNull(backend.prepare(fixture(root)))
            val read = database.read(QuerySpec("SELECT id FROM wallet", maxBytes = 2), signal)

            assertNull(read.failure)
            val rows = requireNotNull(read.rows)
            assertEquals(listOf("id"), rows.columns)
            assertTrue(rows.rows.isEmpty())
        }
    }

    @Test
    fun s2EmptyUtf8ColumnsRejectBudgetBelowEncodedLength(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val database = requireNotNull(backend.prepare(fixture(root)))
            val read = database.read(QuerySpec("SELECT id AS 编号 FROM wallet", maxBytes = 5), signal)

            assertEquals(StorageFailure.LIMIT_EXCEEDED, read.failure)
            assertNull(read.rows)
        }
    }

    @Test
    fun s2EmptyUtf8ColumnsFitExactEncodedLength(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val database = requireNotNull(backend.prepare(fixture(root)))
            val read = database.read(QuerySpec("SELECT id AS 编号 FROM wallet", maxBytes = 6), signal)

            assertNull(read.failure)
            val rows = requireNotNull(read.rows)
            assertEquals(listOf("编号"), rows.columns)
            assertTrue(rows.rows.isEmpty())
        }
    }
}
