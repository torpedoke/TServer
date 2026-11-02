package tserver.plugins.admin

import tserver.api.Registration
import tserver.api.application.ApplicationPluginContext
import tserver.api.application.ApplicationProblem
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.OperationFailure
import tserver.api.application.OperationId
import tserver.api.application.OperationLookup
import tserver.api.application.OperationSnapshot
import tserver.api.application.OperationState
import tserver.api.application.OperationSubmission
import tserver.api.application.PluginResources
import tserver.api.application.RoomContext
import tserver.api.application.RoomPlayer
import tserver.api.application.RoomSnapshot
import tserver.api.application.RoomState
import tserver.api.application.RoomUnit
import tserver.api.application.RoomUnitSnapshot
import tserver.api.application.ServerAction
import tserver.api.application.ServerRequestAccess
import tserver.api.web.PluginWeb
import tserver.api.web.WebAccess
import tserver.api.web.WebBody
import tserver.api.web.WebCall
import tserver.api.web.WebHandler
import tserver.api.web.WebJson
import tserver.api.web.WebMethod
import tserver.api.web.WebPrincipal
import tserver.api.web.WebRequest
import tserver.api.web.WebRequestBody
import tserver.api.web.WebResponse
import tserver.api.web.WebRoute
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

internal class FakeRegistration(val label: String) : Registration {
    var closes: Int = 0
        private set

    override fun close() {
        closes += 1
    }
}

internal data class RegisteredRoute(
    val route: WebRoute,
    val handler: WebHandler,
    val registration: FakeRegistration,
)

internal data class RegisteredAssets(
    val path: String,
    val resourceRoot: String,
    val access: WebAccess,
    val registration: FakeRegistration,
)

internal class RecordingWeb : PluginWeb {
    val routes: MutableList<RegisteredRoute> = mutableListOf()
    val assets: MutableList<RegisteredAssets> = mutableListOf()
    val registrations: MutableList<FakeRegistration> = mutableListOf()

    /** 注入注册失败，用于验证启用失败时不会留下已注册路由。 */
    var failOnPath: String? = null
    var failAssets: Boolean = false

    override fun register(route: WebRoute, handler: WebHandler): Registration {
        if (route.path == failOnPath) error("注入的注册失败：${route.path}")
        val registration = FakeRegistration("${route.method} ${route.path}")
        routes += RegisteredRoute(route, handler, registration)
        registrations += registration
        return registration
    }

    override fun assets(path: String, resourceRoot: String, access: WebAccess): Registration {
        if (failAssets) error("注入的资产注册失败")
        val registration = FakeRegistration("assets $path -> $resourceRoot")
        assets += RegisteredAssets(path, resourceRoot, access, registration)
        registrations += registration
        return registration
    }

    fun route(method: WebMethod, path: String): RegisteredRoute =
        routes.single { it.route.method == method && it.route.path == path }
}

internal class FakeResources : PluginResources {
    val owned: MutableList<AutoCloseable> = mutableListOf()

    override fun own(resource: AutoCloseable): Registration {
        owned += resource
        return FakeRegistration("owned")
    }
}

internal data class Submitted(val key: String, val action: ServerAction)

internal class FakeServer(
    var snapshotValue: ApplicationSnapshot = sampleSnapshot(),
    var submitResult: OperationSubmission = OperationSubmission.Accepted(OperationId("app-1", 1)),
    var lookup: (OperationId) -> OperationLookup = { OperationLookup.Missing },
) : ServerRequestAccess {
    val submitted: MutableList<Submitted> = mutableListOf()
    val lookedUp: MutableList<OperationId> = mutableListOf()
    var snapshotCalls: Int = 0
    var snapshotFailure: RuntimeException? = null
    var diagnosticsValue = tserver.api.application.RoomDiagnosticsReport.Unsupported
    var diagnosticsFailure: RuntimeException? = null
    var diagnosticsCalls = 0

    override fun roomDiagnostics(): tserver.api.application.RoomDiagnosticsReport {
        diagnosticsCalls++
        diagnosticsFailure?.let { throw it }
        return diagnosticsValue
    }

    override fun snapshot(): ApplicationSnapshot {
        snapshotCalls += 1
        snapshotFailure?.let { throw it }
        return snapshotValue
    }

    override fun submit(requestKey: String, action: ServerAction): OperationSubmission {
        submitted += Submitted(requestKey, action)
        return submitResult
    }

    override fun operation(id: OperationId): OperationLookup {
        lookedUp += id
        return lookup(id)
    }
}

internal class FakeContext(
    override val web: RecordingWeb = RecordingWeb(),
    override val server: FakeServer = FakeServer(),
    override val resources: PluginResources = FakeResources(),
) : ApplicationPluginContext {
    override val pluginId: String = "tserver-admin"
    override val dataDirectory: Path = Path.of("build", "test-tmp", "tserver-admin")
    override val logger: Logger = Logger.getLogger("tserver.test.admin")
}

internal class FakeRequest(
    override val method: WebMethod = WebMethod.GET,
    override val path: String = "/",
    override val pathParameters: Map<String, String> = emptyMap(),
    override val headers: Map<String, List<String>> = emptyMap(),
    private val bodyJson: WebJson = WebJson.Null,
) : WebRequest {
    override val requestId: String = "test-request"
    override val query: Map<String, List<String>> = emptyMap()
    override val body: WebRequestBody = object : WebRequestBody {
        override val size: Long = 0
        override fun bytes(): ByteArray = ByteArray(0)
        override fun text(): String = ""
        override fun json(): WebJson = bodyJson
    }
}

internal class FakeCall(
    override val request: WebRequest,
    override val server: ServerRequestAccess,
    override val access: WebAccess = WebAccess.Public,
    override val principal: WebPrincipal? = null,
) : WebCall

internal fun WebHandler.respond(call: WebCall): WebResponse =
    handle(call).toCompletableFuture().get(5, TimeUnit.SECONDS)

internal fun call(
    server: FakeServer,
    method: WebMethod,
    path: String,
    headers: Map<String, List<String>> = emptyMap(),
    body: WebJson = WebJson.Null,
    pathParameters: Map<String, String> = emptyMap(),
): WebCall = FakeCall(
    request = FakeRequest(method, path, pathParameters, headers, body),
    server = server,
)

internal fun sampleSnapshot(
    room: RoomSnapshot? = sampleRoom(),
    problem: ApplicationProblem? = null,
    state: ApplicationState = ApplicationState.READY,
    rooms: List<tserver.room.RoomDescriptor> = emptyList(),
    roomSpecs: List<String> = emptyList(),
    localServer: tserver.room.ServerRef? = null,
): ApplicationSnapshot = ApplicationSnapshot(
    context = HostContext("app-1", 4),
    state = state,
    room = room,
    problem = problem,
    rooms = rooms,
    roomSpecs = roomSpecs,
    localServer = localServer,
)

internal fun sampleRoom(
    unitSnapshot: RoomUnitSnapshot? = null,
    unitSampleFailure: String? = null,
): RoomSnapshot = RoomSnapshot(
    context = RoomContext("session-1", 2),
    state = RoomState.LOBBY,
    players = listOf(
        RoomPlayer("p-1", 1, "Alice", true, false),
        RoomPlayer("p-2", 2, "Bob <script>alert(1)</script>", false, true),
    ),
    unitSnapshot = unitSnapshot,
    unitSampleFailure = unitSampleFailure,
)

internal fun sampleOperation(
    id: OperationId = OperationId("app-1", 9),
    action: ServerAction = ServerAction.OpenRoom(HostContext("app-1", 4)),
    state: OperationState = OperationState.RUNNING,
    failure: OperationFailure? = null,
    detail: String? = null,
): OperationSnapshot = OperationSnapshot(
    id = id,
    action = action,
    state = state,
    createdAt = Instant.parse("2026-10-25T01:02:03Z"),
    updatedAt = Instant.parse("2026-10-25T01:02:04Z"),
    failure = failure,
    detail = detail,
)

internal fun WebJson.asObject(): WebJson.Object =
    this as? WebJson.Object ?: error("不是 JSON 对象：$this")

internal fun WebJson.asText(): String =
    (this as? WebJson.String)?.value ?: error("不是 JSON 字符串：$this")

internal fun WebJson.asLong(): Long =
    (this as? WebJson.Number)?.value?.longValueExact() ?: error("不是 JSON 整数：$this")

internal fun WebJson.Object.field(name: String): WebJson =
    fields[name] ?: error("缺少字段 $name，实际字段：${fields.keys}")

internal fun WebResponse.jsonObject(): WebJson.Object =
    ((body as? WebBody.Json)?.value ?: error("不是 JSON 响应：$body")).asObject()

internal fun openBody(revision: Long = 4, applicationId: String = "app-1"): WebJson =
    WebJson.Object(
        mapOf(
            "expectedHost" to WebJson.Object(
                mapOf(
                    "applicationId" to WebJson.String(applicationId),
                    "revision" to WebJson.Number(BigDecimal.valueOf(revision)),
                ),
            ),
        ),
    )

internal fun returnBody(delaySeconds: WebJson? = null): WebJson {
    val fields = linkedMapOf<String, WebJson>(
        "expectedHost" to WebJson.Object(
            mapOf(
                "applicationId" to WebJson.String("app-1"),
                "revision" to WebJson.Number(BigDecimal.valueOf(4)),
            ),
        ),
        "expectedRoom" to WebJson.Object(
            mapOf(
                "sessionId" to WebJson.String("session-1"),
                "generation" to WebJson.Number(BigDecimal.valueOf(2)),
            ),
        ),
    )
    if (delaySeconds != null) fields["delaySeconds"] = delaySeconds
    return WebJson.Object(fields)
}
