package tserver.api.io

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import tserver.api.storage.CommitLookup
import tserver.api.storage.DatabaseDialect
import tserver.api.storage.MutationKey
import tserver.api.storage.PluginStorage
import tserver.api.storage.QuerySpec
import tserver.api.storage.SqlRows
import tserver.api.storage.SqlValue
import tserver.api.storage.StorageFailure
import tserver.api.storage.StorageOptions
import tserver.api.storage.StorageReadResult
import tserver.api.storage.StorageStatus
import tserver.api.storage.StorageSubmission
import tserver.api.storage.StorageWriteResult

/**
 * I0 的默认能力必须是“明确拒绝”，不能只是没有实现。
 * I2 之前生产插件拿到的就是这两个对象。
 */
class PluginIoUnsupportedTest {
    private val fakeTarget = object : CallbackTarget {}
    private val options = StorageOptions(responseTimeoutMillis = 1_000, maxResultBytes = 1_024)

    @Test
    fun `unsupported io rejects every target capture`() {
        val io = PluginIo.Unsupported

        assertEquals(
            CallbackTargetFailure.UNSUPPORTED,
            assertInstanceOf(CallbackTargetResult.Rejected::class.java, io.callbacks.application()).reason,
        )
        assertEquals(
            CallbackTargetFailure.UNSUPPORTED,
            assertInstanceOf(CallbackTargetResult.Rejected::class.java, io.callbacks.currentRoom()).reason,
        )
        assertEquals(
            CallbackTargetFailure.UNSUPPORTED,
            assertInstanceOf(CallbackTargetResult.Rejected::class.java, io.callbacks.currentMatch()).reason,
        )
    }

    @Test
    fun `unsupported io rejects submit and post without executing anything`() {
        val io = PluginIo.Unsupported
        val sink = fakeTarget.sink(HostCallback<IoResult> { })

        assertEquals(
            IoFailure.UNSUPPORTED,
            assertInstanceOf(
                IoSubmission.Rejected::class.java,
                io.submit(IoOptions("label", 1_000, 1_024), sink) { IoValue.Null },
            ).reason,
        )
        assertEquals(
            IoFailure.UNSUPPORTED,
            assertInstanceOf(
                CallbackSubmission.Rejected::class.java,
                io.post(fakeTarget, IoValue.Null, HostCallback { }),
            ).reason,
        )
    }

    @Test
    fun `unsupported storage reports its state instead of pretending to be ready`() {
        val storage = PluginStorage.Unsupported
        assertEquals(DatabaseDialect.UNSUPPORTED, storage.dialect)
        assertEquals(StorageStatus.UNSUPPORTED, storage.status())

        val queried = storage.query(
            QuerySpec(template = "select 1", values = emptyList<SqlValue>(), maxRows = 1),
            options,
            fakeTarget.sink(HostCallback<StorageReadResult<SqlRows>> { }),
        )
        assertEquals(
            StorageFailure.UNSUPPORTED,
            assertInstanceOf(StorageSubmission.Rejected::class.java, queried).reason,
        )

        val key = MutationKey(id = "mut-1", payloadDigest = "0".repeat(64))
        val written = storage.write(
            key,
            options,
            fakeTarget.sink(HostCallback<StorageWriteResult> { }),
        ) { }
        assertEquals(
            StorageFailure.UNSUPPORTED,
            assertInstanceOf(StorageSubmission.Rejected::class.java, written).reason,
        )

        val found = storage.findCommit(
            key,
            options,
            fakeTarget.sink(HostCallback<StorageReadResult<CommitLookup>> { }),
        )
        assertEquals(
            StorageFailure.UNSUPPORTED,
            assertInstanceOf(StorageSubmission.Rejected::class.java, found).reason,
        )
    }
}
