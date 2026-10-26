package tserver.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import tserver.api.application.ApplicationPluginContext
import tserver.api.application.PluginResources
import tserver.api.application.ServerView
import tserver.api.io.CallbackTargetResult
import tserver.api.io.IoFailure
import tserver.api.io.IoOptions
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue
import tserver.api.io.PluginIo
import tserver.api.storage.DatabaseDialect
import tserver.api.storage.PluginStorage
import tserver.api.storage.StorageFailure
import tserver.api.storage.StorageStatus
import tserver.api.storage.StorageSubmission
import tserver.api.web.PluginWeb
import java.nio.file.Path
import java.util.logging.Logger

/**
 * I0 兼容门禁：旧插件只实现既有成员时，`io` 与 `storage` 必须回落到明确拒绝的
 * `Unsupported`，而不是抛异常或静默接受任务。
 */
class PluginContextDefaultsTest {
    @Test
    fun `room plugin context defaults to unsupported io and storage`() {
        val context = object : PluginContext {
            override val dataDirectory: Path = Path.of(".")
            override val logger: Logger = Logger.getLogger("test")
            override val commands: PluginCommands = object : PluginCommands {
                override fun register(command: PluginCommand, handler: PluginCommandHandler) = Registration {}
            }
        }
        assertSame(PluginIo.Unsupported, context.io)
        assertSame(PluginStorage.Unsupported, context.storage)
        assertUnsupportedIo(context.io)
        assertUnsupportedStorage(context.storage)
    }

    @Test
    fun `application plugin context defaults to unsupported io and storage`() {
        val context = object : ApplicationPluginContext {
            override val pluginId: String = "test"
            override val dataDirectory: Path = Path.of(".")
            override val logger: Logger = Logger.getLogger("test")
            override val web: PluginWeb = object : PluginWeb {
                override fun register(route: tserver.api.web.WebRoute, handler: tserver.api.web.WebHandler) =
                    Registration {}

                override fun assets(path: String, resourceRoot: String, access: tserver.api.web.WebAccess) =
                    Registration {}
            }
            override val server: ServerView = object : ServerView {
                override fun snapshot() = error("unused")
            }
            override val resources: PluginResources = object : PluginResources {
                override fun own(resource: AutoCloseable) = Registration {}
            }
        }
        assertSame(PluginIo.Unsupported, context.io)
        assertSame(PluginStorage.Unsupported, context.storage)
        assertUnsupportedIo(context.io)
        assertUnsupportedStorage(context.storage)
    }

    private fun assertUnsupportedIo(io: PluginIo) {
        val rejected = assertInstanceOf(
            CallbackTargetResult.Rejected::class.java,
            io.callbacks.application(),
        )
        assertEquals(tserver.api.io.CallbackTargetFailure.UNSUPPORTED, rejected.reason)
        val target = object : tserver.api.io.CallbackTarget {}
        val sink = target.sink(tserver.api.io.HostCallback<IoResult> { })
        val submission = io.submit(IoOptions("label", 1_000, 64), sink) { IoValue.Null }
        assertEquals(IoFailure.UNSUPPORTED, assertInstanceOf(IoSubmission.Rejected::class.java, submission).reason)
    }

    private fun assertUnsupportedStorage(storage: PluginStorage) {
        assertEquals(DatabaseDialect.UNSUPPORTED, storage.dialect)
        assertEquals(StorageStatus.UNSUPPORTED, storage.status())
        val write = storage.write(
            tserver.api.storage.MutationKey("key", "a".repeat(64)),
            tserver.api.storage.StorageOptions(1_000, 64),
            object : tserver.api.io.CallbackTarget {}.sink(tserver.api.io.HostCallback<tserver.api.storage.StorageWriteResult> { }),
        ) { error("transaction must not run") }
        assertEquals(
            StorageFailure.UNSUPPORTED,
            assertInstanceOf(StorageSubmission.Rejected::class.java, write).reason,
        )
    }
}
