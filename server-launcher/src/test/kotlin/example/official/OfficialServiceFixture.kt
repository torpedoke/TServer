package example.official

import example.official.OfficialServiceFixture.SERVICE_ID
import tserver.api.Registration
import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetResult
import tserver.api.io.IoFailure
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue
import tserver.api.service.PluginServiceId
import tserver.api.storage.MutationKey
import tserver.api.storage.PluginStorage
import tserver.api.storage.SqlCommand
import tserver.api.storage.SqlValue
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionResult
import tserver.api.storage.TransactionStep
import tserver.api.web.WebAccess
import tserver.api.web.WebResponse
import tserver.api.web.WebRoute
import tserver.api.web.WebMethod
import tserver.runtime.plugin.PluginLifecycle
import tserver.runtime.plugin.StorageImportGrant
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/**
 * Three independently loaded plugin entry points for the official service/storage E2E test.
 * All classes are copied into each jar so every plugin loader owns its own fixture classes.
 */
class OfficialServiceFixtureCorePlugin : ApplicationPlugin {
    private var storage: PluginStorage? = null
    private var target: CallbackTarget? = null
    private var registration: Registration? = null

    override fun onEnable(context: ApplicationPluginContext) {
        storage = context.storage
        target = captured(context.io.targets.application())
        registration = context.services.publish(SERVICE_ID) { call, completion ->
            System.setProperty(OfficialServiceFixture.KEY_PROVIDER_THREAD, Thread.currentThread().name)
            val value = (call.payload as? IoValue.Text)?.value
            if (value == null) {
                completion.fail(IoFailure.INVALID_ARGUMENT)
                return@publish
            }
            val request = TransactionRequest(
                MutationKey("fixture-${call.method}-$value"),
                listOf(TransactionStep(SqlCommand(
                    "INSERT INTO fixture_probe(value) VALUES (?)",
                    listOf(SqlValue.Text(value)),
                ))),
            )
            val submission = requireNotNull(storage).transact(
                request,
                requireNotNull(target).sink { result ->
                    System.setProperty(OfficialServiceFixture.KEY_PROVIDER_CALLBACK_THREAD, Thread.currentThread().name)
                    completion.complete(IoValue.Text(summary(result)))
                },
            )
            when (submission) {
                is IoSubmission.Accepted ->
                    System.setProperty(OfficialServiceFixture.KEY_STORAGE_SUBMISSION, "ACCEPTED")
                is IoSubmission.Rejected -> {
                    System.setProperty(OfficialServiceFixture.KEY_STORAGE_SUBMISSION, submission.reason.name)
                    completion.fail(submission.reason)
                }
            }
        }
    }

    override fun onDisable() {
        registration?.close()
        registration = null
    }

    private fun summary(result: TransactionResult): String = when (result) {
        is TransactionResult.Committed -> "COMMITTED:${result.receipt.changedRows}"
        is TransactionResult.AlreadyCommitted -> "ALREADY_COMMITTED:${result.receipt.changedRows}"
        is TransactionResult.KeyConflict -> "KEY_CONFLICT"
        is TransactionResult.PreconditionFailed -> "PRECONDITION_FAILED:${result.stepIndex}:${result.actualRows}"
        is TransactionResult.Failed -> "FAILED:${result.reason}"
        TransactionResult.OutcomeUnknown -> "OUTCOME_UNKNOWN"
    }
}

class OfficialServiceFixtureRoomPlugin : tserver.api.Plugin {
    private var service: tserver.api.service.PluginService? = null
    private var target: CallbackTarget? = null
    private var storage: PluginStorage? = null

    override fun onEnable(context: tserver.api.PluginContext) {
        storage = context.storage
        target = captured(context.io.targets.currentRoom())
        service = context.services.find(SERVICE_ID)
        val submission = requireNotNull(service).request(
            tserver.api.service.PluginServiceCall(SERVICE_ID, "room", IoValue.Text("room")),
            requireNotNull(target).sink { result ->
                System.setProperty(OfficialServiceFixture.KEY_ROOM_RESULT, result.summary())
            },
        )
        System.setProperty(
            OfficialServiceFixture.KEY_ROOM_SUBMISSION,
            if (submission is IoSubmission.Accepted) "ACCEPTED" else (submission as IoSubmission.Rejected).reason.name,
        )
    }

    override fun onDisable() {
        val lateTarget = requireNotNull(target)
        val serviceSubmission = requireNotNull(service).request(
            tserver.api.service.PluginServiceCall(SERVICE_ID, "after-close", IoValue.Text("room-close")),
            lateTarget.sink<IoResult> { },
        )
        System.setProperty(
            OfficialServiceFixture.KEY_ROOM_DISABLE_SERVICE,
            if (serviceSubmission is IoSubmission.Accepted) "ACCEPTED" else (serviceSubmission as IoSubmission.Rejected).reason.name,
        )
        val storageSubmission = requireNotNull(storage).transact(
            TransactionRequest(
                MutationKey("fixture-room-after-close"),
                listOf(TransactionStep(SqlCommand(
                    "INSERT INTO fixture_probe(value) VALUES (?)",
                    listOf(SqlValue.Text("room-close")),
                ))),
            ),
            lateTarget.sink { },
        )
        System.setProperty(
            OfficialServiceFixture.KEY_ROOM_DISABLE_STORAGE,
            if (storageSubmission is IoSubmission.Accepted) "ACCEPTED" else
                (storageSubmission as IoSubmission.Rejected).reason.name,
        )
    }
}

class OfficialServiceFixtureWebPlugin : ApplicationPlugin {
    private var service: tserver.api.service.PluginService? = null
    private var target: CallbackTarget? = null
    private var storage: PluginStorage? = null
    private var registration: Registration? = null

    override fun onEnable(context: ApplicationPluginContext) {
        storage = context.storage
        target = captured(context.io.targets.application())
        service = context.services.find(SERVICE_ID)
        registration = context.web.register(WebRoute(WebMethod.GET, "/transact", WebAccess.Public)) { _ ->
            System.setProperty(OfficialServiceFixture.KEY_WEB_REQUEST_THREAD, Thread.currentThread().name)
            val result = CompletableFuture<WebResponse>()
            val submission = requireNotNull(service).request(
                tserver.api.service.PluginServiceCall(SERVICE_ID, "web", IoValue.Text("web")),
                requireNotNull(target).sink { response ->
                    System.setProperty(OfficialServiceFixture.KEY_WEB_CALLBACK_THREAD, Thread.currentThread().name)
                    result.complete(WebResponse.text(response.summary()))
                },
            )
            if (submission is IoSubmission.Rejected) {
                result.completeExceptionally(IllegalStateException(submission.reason.name))
            }
            result
        }
    }

    override fun onDisable() {
        registration?.close()
        registration = null
        val lateTarget = requireNotNull(target)
        val serviceSubmission = requireNotNull(service).request(
            tserver.api.service.PluginServiceCall(SERVICE_ID, "after-close", IoValue.Text("web-close")),
            lateTarget.sink<IoResult> { },
        )
        System.setProperty(
            OfficialServiceFixture.KEY_WEB_DISABLE_SERVICE,
            if (serviceSubmission is IoSubmission.Accepted) "ACCEPTED" else (serviceSubmission as IoSubmission.Rejected).reason.name,
        )
        val storageSubmission = requireNotNull(storage).transact(
            TransactionRequest(
                MutationKey("fixture-web-after-close"),
                listOf(TransactionStep(SqlCommand(
                    "INSERT INTO fixture_probe(value) VALUES (?)",
                    listOf(SqlValue.Text("web-close")),
                ))),
            ),
            lateTarget.sink { },
        )
        System.setProperty(
            OfficialServiceFixture.KEY_WEB_DISABLE_STORAGE,
            if (storageSubmission is IoSubmission.Accepted) "ACCEPTED" else
                (storageSubmission as IoSubmission.Rejected).reason.name,
        )
    }
}

internal object OfficialServiceFixture {
    const val CORE = "tserver-search-withdraw-core"
    const val ROOM = "tserver-search-withdraw"
    const val WEB = "tserver-search-withdraw-web"
    val SERVICE_ID = PluginServiceId(CORE, apiVersion = 1)

    fun storageImports() = mapOf(
        ROOM to StorageImportGrant(CORE, PluginLifecycle.ROOM),
        WEB to StorageImportGrant(CORE, PluginLifecycle.APPLICATION),
    )

    const val KEY_PROVIDER_THREAD = "tserver.fixture.provider.thread"
    const val KEY_PROVIDER_CALLBACK_THREAD = "tserver.fixture.provider.callback.thread"
    const val KEY_STORAGE_SUBMISSION = "tserver.fixture.storage.submission"
    const val KEY_DB_COMMIT_THREAD = "tserver.fixture.db.commit.thread"
    const val KEY_WEB_REQUEST_THREAD = "tserver.fixture.web.request.thread"
    const val KEY_WEB_CALLBACK_THREAD = "tserver.fixture.web.callback.thread"
    const val KEY_ROOM_SUBMISSION = "tserver.fixture.room.submission"
    const val KEY_ROOM_RESULT = "tserver.fixture.room.result"
    const val KEY_ROOM_DISABLE_SERVICE = "tserver.fixture.room.disable.service"
    const val KEY_ROOM_DISABLE_STORAGE = "tserver.fixture.room.disable.storage"
    const val KEY_WEB_DISABLE_SERVICE = "tserver.fixture.web.disable.service"
    const val KEY_WEB_DISABLE_STORAGE = "tserver.fixture.web.disable.storage"

    fun writeJars(directory: Path) {
        Files.createDirectories(directory)
        val schema = "CREATE TABLE fixture_probe(value TEXT NOT NULL);".toByteArray(Charsets.UTF_8)
        val checksum = MessageDigest.getInstance("SHA-256")
            .digest(schema)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val migrations = """
            version=1
            1.path=storage/001.sql
            1.sha256=$checksum
        """.trimIndent().toByteArray(Charsets.UTF_8)

        writeJar(
            directory.resolve("core.jar"),
            OfficialServiceFixtureCorePlugin::class.java,
            """
                id=$CORE
                name=Official Core Fixture
                version=1
                author=Tests
                api-version=${tserver.api.PluginApiLevel.CURRENT}
                main=${OfficialServiceFixtureCorePlugin::class.java.name}
                lifecycle=application
                storage.namespace=$CORE
                storage.migrations=storage/migrations.properties
            """.trimIndent().toByteArray(Charsets.UTF_8),
            mapOf(
                "storage/migrations.properties" to migrations,
                "storage/001.sql" to schema,
            ),
        )
        writeJar(
            directory.resolve("room.jar"),
            OfficialServiceFixtureRoomPlugin::class.java,
            """
                id=$ROOM
                name=Official Room Fixture
                version=1
                author=Tests
                api-version=${tserver.api.PluginApiLevel.CURRENT}
                main=${OfficialServiceFixtureRoomPlugin::class.java.name}
                storage.import=$CORE
            """.trimIndent().toByteArray(Charsets.UTF_8),
        )
        writeJar(
            directory.resolve("web.jar"),
            OfficialServiceFixtureWebPlugin::class.java,
            """
                id=$WEB
                name=Official Web Fixture
                version=1
                author=Tests
                api-version=${tserver.api.PluginApiLevel.CURRENT}
                main=${OfficialServiceFixtureWebPlugin::class.java.name}
                lifecycle=application
                storage.import=$CORE
            """.trimIndent().toByteArray(Charsets.UTF_8),
        )
    }

    fun clearProperties() {
        listOf(
            KEY_PROVIDER_THREAD,
            KEY_PROVIDER_CALLBACK_THREAD,
            KEY_STORAGE_SUBMISSION,
            KEY_DB_COMMIT_THREAD,
            KEY_WEB_REQUEST_THREAD,
            KEY_WEB_CALLBACK_THREAD,
            KEY_ROOM_SUBMISSION,
            KEY_ROOM_RESULT,
            KEY_ROOM_DISABLE_SERVICE,
            KEY_ROOM_DISABLE_STORAGE,
            KEY_WEB_DISABLE_SERVICE,
            KEY_WEB_DISABLE_STORAGE,
        ).forEach(System::clearProperty)
    }

    private fun writeJar(
        file: Path,
        main: Class<*>,
        descriptor: ByteArray,
        resources: Map<String, ByteArray> = emptyMap(),
    ) {
        JarOutputStream(Files.newOutputStream(file)).use { jar ->
            jar.writeEntry("tserver-plugin.properties", descriptor)
            val packagePath = main.name.substringBeforeLast('.').replace('.', '/')
            classFiles(main).forEach { classFile ->
                jar.putNextEntry(JarEntry("$packagePath/${classFile.fileName}"))
                Files.copy(classFile, jar)
                jar.closeEntry()
            }
            resources.forEach { (name, bytes) -> jar.writeEntry(name, bytes) }
        }
    }

    private fun JarOutputStream.writeEntry(name: String, bytes: ByteArray) {
        putNextEntry(JarEntry(name))
        write(bytes)
        closeEntry()
    }

    private fun classFiles(main: Class<*>): List<Path> {
        val resource = requireNotNull(main.classLoader.getResource(main.name.replace('.', '/') + ".class"))
        val file = Path.of(resource.toURI())
        val directory = file.parent
        if (!Files.isDirectory(directory)) return listOf(file)
        return Files.list(directory).use { files ->
            files.filter {
                it.fileName.toString().startsWith("OfficialServiceFixture") &&
                    it.fileName.toString().endsWith(".class")
            }.toList()
        }
    }
}

private fun captured(result: CallbackTargetResult): CallbackTarget =
    (result as CallbackTargetResult.Captured).target

private fun IoResult.summary(): String = when (this) {
    is IoResult.Completed -> (value as? IoValue.Text)?.value ?: value.toString()
    is IoResult.Failed -> "FAILED:${reason.name}"
    IoResult.CancelledBeforeStart -> "CANCELLED_BEFORE_START"
    is IoResult.OutcomeUnknown -> "OUTCOME_UNKNOWN:$ticketId"
}
