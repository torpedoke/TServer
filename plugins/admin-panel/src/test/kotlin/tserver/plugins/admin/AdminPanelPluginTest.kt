package tserver.plugins.admin

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.application.ApplicationProblem
import tserver.api.application.ApplicationProblemKind
import tserver.api.application.HostContext
import tserver.api.application.OperationFailure
import tserver.api.application.OperationId
import tserver.api.application.OperationLookup
import tserver.api.application.OperationState
import tserver.api.application.OperationSubmission
import tserver.api.application.RoomContext
import tserver.api.application.RoomUnit
import tserver.api.application.RoomUnitSnapshot
import tserver.api.application.ServerAccessDeniedException
import tserver.api.application.ServerAction
import tserver.api.web.WebAccess
import tserver.api.web.WebInputException
import tserver.api.web.WebInputFailure
import tserver.api.web.WebJson
import tserver.api.web.WebMethod
import tserver.room.AdmissionMode
import tserver.room.ClusterId
import tserver.room.CompatibilityKey
import tserver.room.GamePhase
import tserver.room.GameRoomSpec
import tserver.room.PoolId
import tserver.room.RedirectEndpoint
import tserver.room.RoomCapability
import tserver.room.RoomCapacity
import tserver.room.RoomDescriptor
import tserver.room.RoomInstanceId
import tserver.room.RoomLifecycle
import tserver.room.RoomRef
import tserver.room.RoomSpecId
import tserver.room.ServerId
import tserver.room.ServerRef
import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.ExecutionException

class AdminPanelPluginTest {
    @Test
    fun diagnosticsRouteUsesReadPermissionAndOnlyThePublishedReport() {
        val server = FakeServer()
        server.snapshotFailure = IllegalStateException("token-prompt-answer-player-secret")
        val ref = RoomRef(ServerRef(ClusterId("local"), ServerId("server")), RoomInstanceId("instance-old"))
        server.diagnosticsValue = tserver.api.application.RoomDiagnosticsReport(
            tserver.api.application.DiagnosticsAvailability.AVAILABLE, listOf(tserver.api.application.RoomDiagnosticsSnapshot(
                ref, "OPEN", Instant.EPOCH, 7,
                tserver.api.application.RoomConfigurationDiagnostic("spec", 2, 1, "digest", "RECREATE_REQUIRED"),
                listOf(tserver.api.application.PluginRuntimeDiagnostic("probe", true, true, true, "ACTIVE", listOf("room.view"), emptyList(), listOf("join"))),
                listOf(tserver.api.application.PolicyProviderDiagnostic("join", "probe:join", true, true, true, true)),
                listOf(tserver.api.application.PolicyDecisionDiagnostic("join", "probe:join", "DENY", "POLICY_DENIED", 2, Instant.EPOCH)),
                listOf(tserver.api.application.ProtectionDiagnostic("probe", "MIGRATION", "ROOM", Instant.EPOCH, 100)),
                listOf(tserver.api.application.IntentDiagnostic("op-1", "probe", "PENDING", null, "PROTECTION", "CLOSE", null, 30, 2)),
                listOf(tserver.api.application.AdmissionDiagnostic("DEFERRED", 3)),
                listOf(tserver.api.application.PresentationDiagnostic("question", "probe:question", true, true, true, true, "SENT")),
            )))
        val harness = enable(server)
        val route = harness.web.route(WebMethod.GET, "/room/diagnostics")
        assertEquals(WebAccess.Permission("server.read"), route.route.access)
        val response = route.handler.respond(call(server, WebMethod.GET, "/room/diagnostics"))
        assertEquals(200, response.status)
        val json = response.jsonObject()
        assertEquals(setOf("availability", "scope", "remoteAvailability", "isolatedWorkerAvailability", "rooms"), json.fields.keys)
        assertEquals("LOCAL_ONLY", json.field("scope").asText())
        assertEquals("UNSUPPORTED", json.field("remoteAvailability").asText())
        assertEquals("UNSUPPORTED", json.field("isolatedWorkerAvailability").asText())
        val room = (json.field("rooms") as WebJson.Array).values.single().asObject()
        assertEquals("instance-old", room.field("room").asObject().field("instance").asText())
        assertEquals(7L, room.field("sequence").asLong())
        assertEquals(Instant.EPOCH.toString(), room.field("sampledAt").asText())
        assertEquals("POLICY_DENIED", (room.field("decisions") as WebJson.Array).values.single().asObject().field("reason").asText())
        val forbidden = setOf("token", "prompt", "answer", "playerId", "players", "stackTrace", "message", "detail")
        fun inspect(value: WebJson) {
            when (value) {
                is WebJson.Object -> { assertTrue(value.fields.keys.none { it in forbidden }); value.fields.values.forEach(::inspect) }
                is WebJson.Array -> value.values.forEach(::inspect)
                is WebJson.String -> assertFalse(value.value.contains("token-prompt-answer-player-secret"))
                else -> Unit
            }
        }
        inspect(json)
        assertEquals(0, server.snapshotCalls)
        assertEquals(1, server.diagnosticsCalls)
        assertTrue(server.submitted.isEmpty())
        harness.plugin.onDisable()
    }

    @Test
    fun diagnosticsUnsupportedAndAccessDenialAreNotHiddenAsEmptySuccess() {
        val server = FakeServer()
        val harness = enable(server)
        val handler = harness.web.route(WebMethod.GET, "/room/diagnostics").handler
        val json = handler.respond(call(server, WebMethod.GET, "/room/diagnostics")).jsonObject()
        assertEquals("UNSUPPORTED", json.field("availability").asText())
        server.diagnosticsFailure = ServerAccessDeniedException()
        val failure = assertThrows(ExecutionException::class.java) {
            handler.respond(call(server, WebMethod.GET, "/room/diagnostics"))
        }
        assertTrue(failure.cause is ServerAccessDeniedException)
        harness.plugin.onDisable()
    }

    private class Harness(val plugin: AdminPanelPlugin, val context: FakeContext) {
        val web: RecordingWeb get() = context.web
    }

    private fun enable(server: FakeServer = FakeServer()): Harness {
        val context = FakeContext(server = server)
        val plugin = AdminPanelPlugin()
        plugin.onEnable(context)
        return Harness(plugin, context)
    }

    private fun assertInvalidArgument(block: () -> Unit) {
        val failure = assertThrows(ExecutionException::class.java) { block() }.cause
        assertTrue(failure is WebInputException, "实际异常：$failure")
        assertEquals(WebInputFailure.INVALID_ARGUMENT, (failure as WebInputException).reason)
    }

    @Test
    fun `declares server read and room manage permissions on every route`() {
        val harness = enable()

        assertEquals(
            WebAccess.Permission("server.read"),
            harness.web.route(WebMethod.GET, "/status").route.access,
        )
        assertEquals(
            WebAccess.Permission("server.read"),
            harness.web.route(WebMethod.GET, "/units").route.access,
        )
        assertEquals(
            WebAccess.Permission("server.read"),
            harness.web.route(WebMethod.GET, "/operations/{applicationId}/{sequence}").route.access,
        )
        listOf("/room/open", "/room/close", "/room/restart", "/room/return").forEach { path ->
            assertEquals(
                WebAccess.Permission("room.manage"),
                harness.web.route(WebMethod.POST, path).route.access,
            )
        }

        val assets = harness.web.assets.single()
        assertEquals("/", assets.path)
        assertEquals("panel/", assets.resourceRoot)
        assertEquals(WebAccess.Public, assets.access)
    }

    @Test
    fun `status serializes host room players and problem`() {
        val server = FakeServer(
            snapshotValue = sampleSnapshot(
                problem = ApplicationProblem(ApplicationProblemKind.ROOM_OPEN, "端口被占用"),
            ),
        )
        val harness = enable(server)

        val response = harness.web.route(WebMethod.GET, "/status").handler
            .respond(call(server, WebMethod.GET, "/status"))

        assertEquals(200, response.status)
        val json = response.jsonObject()
        assertEquals(
            setOf("host", "state", "room", "localServer", "rooms", "roomStates", "roomSpecs", "problem", "plugins"),
            json.fields.keys.toSet(),
        )
        assertEquals("app-1", json.field("host").asObject().field("applicationId").asText())
        assertEquals(4L, json.field("host").asObject().field("revision").asLong())
        assertEquals("READY", json.field("state").asText())

        val room = json.field("room").asObject()
        assertEquals("session-1", room.field("context").asObject().field("sessionId").asText())
        assertEquals(2L, room.field("context").asObject().field("generation").asLong())
        assertEquals("LOBBY", room.field("state").asText())
        assertEquals(WebJson.Null, room.field("units"))
        assertEquals(WebJson.Null, room.field("unitSampleFailure"))

        val players = room.field("players") as WebJson.Array
        assertEquals(2, players.values.size)
        val first = players.values[0].asObject()
        assertEquals("p-1", first.field("playerId").asText())
        assertEquals(1L, first.field("joinSequence").asLong())
        assertEquals("Alice", first.field("name").asText())
        assertEquals(WebJson.Boolean(true), first.field("controller"))
        assertEquals(WebJson.Boolean(false), first.field("spectator"))
        val second = players.values[1].asObject()
        assertEquals("Bob <script>alert(1)</script>", second.field("name").asText())

        val problem = json.field("problem").asObject()
        assertEquals("ROOM_OPEN", problem.field("kind").asText())
        assertEquals("端口被占用", problem.field("message").asText())
    }

    @Test
    fun `status summarizes units and units endpoint returns the cached list`() {
        val units = RoomUnitSnapshot(
            tick = 42,
            sampledAt = Instant.parse("2026-10-29T12:00:05Z"),
            units = listOf(
                RoomUnit(12, "tank", ownerSlot = 1, team = 0, hp = 100.0, maxHp = 120.0,
                    x = 10.5, y = 20.25, dead = false),
                RoomUnit(8, "builder", ownerSlot = 0, team = 1, hp = 60.0, maxHp = 60.0,
                    x = 2.0, y = 3.0, dead = false),
            ),
        )
        val server = FakeServer(snapshotValue = sampleSnapshot(room = sampleRoom(unitSnapshot = units)))
        val harness = enable(server)

        val status = harness.web.route(WebMethod.GET, "/status").handler
            .respond(call(server, WebMethod.GET, "/status")).jsonObject()
            .field("room").asObject().field("units").asObject()
        assertEquals(42L, status.field("tick").asLong())
        assertEquals(2L, status.field("count").asLong())
        assertEquals(
            listOf(0L, 1L),
            (status.field("byOwner") as WebJson.Array).values.map { it.asObject().field("ownerSlot").asLong() },
        )

        val response = harness.web.route(WebMethod.GET, "/units").handler
            .respond(call(server, WebMethod.GET, "/units"))
        assertEquals(200, response.status)
        val body = response.jsonObject()
        assertEquals("session-1", body.field("context").asObject().field("sessionId").asText())
        assertEquals(2L, body.field("count").asLong())
        assertEquals(WebJson.Null, body.field("sampleFailure"))
        val list = (body.field("units") as WebJson.Array).values.map(WebJson::asObject)
        assertEquals(listOf(8L, 12L), list.map { it.field("unitId").asLong() })
        assertEquals("builder", list[0].field("typeKey").asText())
    }

    @Test
    fun `units endpoint reports unavailable and empty room states`() {
        val unavailable = FakeServer(snapshotValue = sampleSnapshot(
            room = sampleRoom(unitSampleFailure = "RATE_LIMITED"),
        ))
        val unavailableResponse = enable(unavailable).web.route(WebMethod.GET, "/units").handler
            .respond(call(unavailable, WebMethod.GET, "/units"))
        assertEquals(409, unavailableResponse.status)
        assertEquals("UNIT_SNAPSHOT_UNAVAILABLE", unavailableResponse.jsonObject().field("error").asText())

        val empty = FakeServer(snapshotValue = sampleSnapshot(room = null))
        val emptyResponse = enable(empty).web.route(WebMethod.GET, "/units").handler
            .respond(call(empty, WebMethod.GET, "/units"))
        assertEquals(404, emptyResponse.status)
        assertEquals("NO_ROOM", emptyResponse.jsonObject().field("error").asText())
    }

    @Test
    fun `status serializes missing room and problem as null`() {
        val server = FakeServer(snapshotValue = sampleSnapshot(room = null))
        val harness = enable(server)

        val json = harness.web.route(WebMethod.GET, "/status").handler
            .respond(call(server, WebMethod.GET, "/status")).jsonObject()

        assertEquals(WebJson.Null, json.field("room"))
        assertEquals(WebJson.Null, json.field("problem"))
    }

    @Test
    fun `status serializes deployment room resources`() {
        val descriptor = RoomDescriptor(
            ref = RoomRef(ServerRef(ClusterId("main"), ServerId("worker-b")), RoomInstanceId("game-instance")),
            spec = GameRoomSpec(
                RoomSpecId("games-0"),
                CompatibilityKey("official115", "vanilla-115"),
            ),
            lifecycle = RoomLifecycle.READY,
            gamePhase = GamePhase.LOBBY,
            admission = AdmissionMode.OPEN,
            capacity = RoomCapacity(limit = 10, occupied = 3, pending = 1),
            endpoint = RedirectEndpoint("127.0.0.1", 5130),
            capabilities = setOf(RoomCapability.AUTHORITATIVE_GAME, RoomCapability.REDIRECT),
            pools = setOf(PoolId("standard")),
        )
        val server = FakeServer(snapshotValue = sampleSnapshot(
            room = null,
            rooms = listOf(descriptor),
            roomSpecs = listOf("games-0", "games-1"),
            localServer = ServerRef(ClusterId("main"), ServerId("worker-b")),
        ))
        val harness = enable(server)

        val json = harness.web.route(WebMethod.GET, "/status").handler
            .respond(call(server, WebMethod.GET, "/status")).jsonObject()
        val room = (json.field("rooms") as WebJson.Array).values.single().asObject()

        assertEquals("games-0", room.field("specId").asText())
        assertEquals("worker-b", json.field("localServer").asObject().field("server").asText())
        assertEquals("game-instance", room.field("instance").asText())
        assertEquals("READY", room.field("state").asText())
        assertEquals("LOBBY", room.field("phase").asText())
        assertEquals("OPEN", room.field("admission").asText())
        assertEquals("vanilla-115", room.field("content").asText())
        assertEquals(3L, room.field("occupied").asLong())
        assertEquals(1L, room.field("pending").asLong())
        assertEquals(10L, room.field("capacity").asLong())
        assertEquals(5130L, room.field("endpoint").asObject().field("port").asLong())
        assertEquals("standard", (room.field("pools") as WebJson.Array).values.single().asText())
        assertEquals(
            listOf("games-0", "games-1"),
            (json.field("roomSpecs") as WebJson.Array).values.map(WebJson::asText),
        )
    }

    @Test
    fun `status passes server access denial to the host`() {
        val server = FakeServer().apply { snapshotFailure = ServerAccessDeniedException() }
        val harness = enable(server)

        val failure = assertThrows(ExecutionException::class.java) {
            harness.web.route(WebMethod.GET, "/status").handler
                .respond(call(server, WebMethod.GET, "/status"))
        }.cause

        assertTrue(failure is ServerAccessDeniedException)
    }

    @Test
    fun `rejects missing ambiguous or oversized idempotency keys before submit`() {
        val server = FakeServer()
        val harness = enable(server)
        val handler = harness.web.route(WebMethod.POST, "/room/open").handler
        val body = openBody()

        assertInvalidArgument {
            handler.respond(call(server, WebMethod.POST, "/room/open", body = body))
        }
        assertInvalidArgument {
            handler.respond(
                call(
                    server, WebMethod.POST, "/room/open",
                    headers = mapOf("Idempotency-Key" to listOf("first", "second")),
                    body = body,
                ),
            )
        }
        assertInvalidArgument {
            handler.respond(
                call(
                    server, WebMethod.POST, "/room/open",
                    headers = mapOf("idempotency-key" to listOf("x".repeat(129))),
                    body = body,
                ),
            )
        }
        assertInvalidArgument {
            handler.respond(
                call(
                    server, WebMethod.POST, "/room/open",
                    headers = mapOf("idempotency-key" to listOf("")),
                    body = body,
                ),
            )
        }
        assertInvalidArgument {
            handler.respond(
                call(
                    server, WebMethod.POST, "/room/open",
                    headers = mapOf("idempotency-key" to listOf("   ")),
                    body = body,
                ),
            )
        }

        assertTrue(server.submitted.isEmpty())
    }

    @Test
    fun `rejects malformed bodies and contexts before submit`() {
        val server = FakeServer()
        val harness = enable(server)
        val open = harness.web.route(WebMethod.POST, "/room/open").handler
        val key = mapOf("idempotency-key" to listOf("key-1"))

        assertInvalidArgument {
            open.respond(
                call(server, WebMethod.POST, "/room/open", key, WebJson.Array(emptyList())),
            )
        }
        assertInvalidArgument {
            open.respond(
                call(server, WebMethod.POST, "/room/open", key, WebJson.Object(emptyMap())),
            )
        }
        assertInvalidArgument {
            open.respond(
                call(
                    server, WebMethod.POST, "/room/open", key,
                    WebJson.Object(
                        mapOf(
                            "expectedHost" to WebJson.Object(
                                mapOf(
                                    "applicationId" to WebJson.String("app-1"),
                                    "revision" to WebJson.String("4"),
                                ),
                            ),
                        ),
                    ),
                ),
            )
        }
        assertInvalidArgument {
            open.respond(call(server, WebMethod.POST, "/room/open", key, openBody(revision = -1)))
        }
        assertInvalidArgument {
            open.respond(call(server, WebMethod.POST, "/room/open", key, openBody(applicationId = " ")))
        }

        val ret = harness.web.route(WebMethod.POST, "/room/return").handler
        assertInvalidArgument {
            ret.respond(call(server, WebMethod.POST, "/room/return", key, openBody()))
        }
        assertInvalidArgument {
            ret.respond(
                call(
                    server, WebMethod.POST, "/room/return", key,
                    returnBody(WebJson.Number(BigDecimal("3601"))),
                ),
            )
        }
        assertInvalidArgument {
            ret.respond(
                call(
                    server, WebMethod.POST, "/room/return", key,
                    returnBody(WebJson.Number(BigDecimal("-1"))),
                ),
            )
        }
        assertInvalidArgument {
            ret.respond(
                call(
                    server, WebMethod.POST, "/room/return", key,
                    returnBody(WebJson.Number(BigDecimal("1.5"))),
                ),
            )
        }
        assertInvalidArgument {
            ret.respond(
                call(
                    server, WebMethod.POST, "/room/return", key,
                    returnBody(WebJson.String("5")),
                ),
            )
        }

        assertTrue(server.submitted.isEmpty())
    }

    @Test
    fun `open rejects non string specId without submitting`() {
        assertOptionalFieldTypesRejected("/room/open", "specId", listOf(
            WebJson.Number(BigDecimal.ONE),
            WebJson.Boolean(true),
            WebJson.Array(emptyList()),
            WebJson.Object(emptyMap()),
        ))
    }

    @Test
    fun `close rejects non boolean drain without submitting`() {
        assertOptionalFieldTypesRejected("/room/close", "drain", listOf(
            WebJson.String("true"),
            WebJson.Number(BigDecimal.ONE),
            WebJson.Array(emptyList()),
            WebJson.Object(emptyMap()),
        ))
    }

    @Test
    fun `close rejects non object target without submitting`() {
        assertOptionalFieldTypesRejected("/room/close", "target", listOf(
            WebJson.String("room-2"),
            WebJson.Number(BigDecimal.ONE),
            WebJson.Boolean(true),
            WebJson.Array(emptyList()),
        ))
    }

    @Test
    fun `restart rejects non object target without submitting`() {
        assertOptionalFieldTypesRejected("/room/restart", "target", listOf(
            WebJson.String("room-2"),
            WebJson.Number(BigDecimal.ONE),
            WebJson.Boolean(true),
            WebJson.Array(emptyList()),
        ))
    }

    @Test
    fun `optional action fields preserve omitted and null defaults`() {
        val host = HostContext("app-1", 4)
        val cases = listOf(
            Triple("/room/open", mapOf("specId" to WebJson.Null), ServerAction.OpenRoom(host)),
            Triple("/room/close", mapOf("target" to WebJson.Null, "drain" to WebJson.Null), ServerAction.CloseRoom(host)),
            Triple("/room/restart", mapOf("target" to WebJson.Null), ServerAction.RestartRoom(host)),
        )
        for ((path, nullFields, expected) in cases) {
            assertOptionalActionSubmitted(path, emptyMap(), expected)
            assertOptionalActionSubmitted(path, nullFields, expected)
        }
    }

    @Test
    fun `optional action fields preserve valid values including empty specId`() {
        val host = HostContext("app-1", 4)
        // 空字符串及空白字符串仍交给既有后端判断，不在这次类型校验中重新定义。
        for (specId in listOf("games-0", "", " ")) {
            assertOptionalActionSubmitted("/room/open", mapOf("specId" to WebJson.String(specId)),
                ServerAction.OpenRoom(host, specId))
        }
        val target = RoomRef(ServerRef(ClusterId("test"), ServerId("a")), RoomInstanceId("room-2"))
        val targetJson = WebJson.Object(mapOf(
            "cluster" to WebJson.String("test"),
            "server" to WebJson.String("a"),
            "instance" to WebJson.String("room-2"),
        ))
        for (drain in listOf(false, true)) {
            assertOptionalActionSubmitted("/room/close",
                mapOf("target" to targetJson, "drain" to WebJson.Boolean(drain)),
                ServerAction.CloseRoom(host, target, drain))
        }
        assertOptionalActionSubmitted("/room/restart", mapOf("target" to targetJson),
            ServerAction.RestartRoom(host, target))
    }

    private fun assertOptionalFieldTypesRejected(path: String, field: String, values: List<WebJson>) {
        val server = FakeServer()
        val harness = enable(server)
        try {
            val handler = harness.web.route(WebMethod.POST, path).handler
            for (value in values) {
                val failure = runCatching {
                    handler.respond(call(server, WebMethod.POST, path,
                        mapOf("idempotency-key" to listOf("invalid-optional-field")),
                        WebJson.Object(openBody().asObject().fields + (field to value))))
                }.exceptionOrNull()
                assertTrue(server.submitted.isEmpty(), "$path 的 $field=$value 不得提交任何操作")
                assertTrue(failure is ExecutionException, "错误字段应通过现有输入异常拒绝：$failure")
                val cause = failure?.cause
                assertTrue(cause is WebInputException, "实际异常：$cause")
                assertEquals(WebInputFailure.INVALID_ARGUMENT, (cause as WebInputException).reason)
            }
        } finally {
            harness.plugin.onDisable()
        }
    }

    private fun assertOptionalActionSubmitted(path: String, fields: Map<String, WebJson>, expected: ServerAction) {
        val server = FakeServer()
        val harness = enable(server)
        try {
            val response = harness.web.route(WebMethod.POST, path).handler.respond(
                call(server, WebMethod.POST, path,
                    mapOf("idempotency-key" to listOf("compatible-optional-field")),
                    WebJson.Object(openBody().asObject().fields + fields)))
            assertEquals(202, response.status)
            assertEquals(expected, server.submitted.single().action)
        } finally {
            harness.plugin.onDisable()
        }
    }

    @Test
    fun `accepted submission returns 202 with operation id only`() {
        val server = FakeServer(submitResult = OperationSubmission.Accepted(OperationId("app-1", 7)))
        val harness = enable(server)

        val response = harness.web.route(WebMethod.POST, "/room/open").handler.respond(
            call(
                server, WebMethod.POST, "/room/open",
                headers = mapOf("Idempotency-Key" to listOf("key-1")),
                body = openBody(revision = 4),
            ),
        )

        assertEquals(202, response.status)
        val json = response.jsonObject()
        assertEquals(setOf("operationId"), json.fields.keys.toSet())
        val id = json.field("operationId").asObject()
        assertEquals("app-1", id.field("applicationId").asText())
        assertEquals(7L, id.field("sequence").asLong())
        assertFalse(json.fields.containsKey("state"))
        assertFalse(json.fields.containsKey("completed"))

        val submitted = server.submitted.single()
        assertEquals("key-1", submitted.key)
        val action = submitted.action as ServerAction.OpenRoom
        assertEquals(HostContext("app-1", 4), action.expectedHost)
    }

    @Test
    fun `return submission carries room context and delay`() {
        val server = FakeServer(submitResult = OperationSubmission.Accepted(OperationId("app-1", 8)))
        val harness = enable(server)
        val handler = harness.web.route(WebMethod.POST, "/room/return").handler
        val key = mapOf("idempotency-key" to listOf("key-2"))

        handler.respond(
            call(
                server, WebMethod.POST, "/room/return", key,
                returnBody(WebJson.Number(BigDecimal("10"))),
            ),
        )
        handler.respond(
            call(
                server, WebMethod.POST, "/room/return",
                mapOf("idempotency-key" to listOf("key-3")),
                returnBody(),
            ),
        )

        val withDelay = server.submitted[0].action as ServerAction.ReturnToLobby
        assertEquals(HostContext("app-1", 4), withDelay.expectedHost)
        assertEquals(RoomContext("session-1", 2), withDelay.expectedRoom)
        assertEquals(10, withDelay.delaySeconds)

        val defaultDelay = server.submitted[1].action as ServerAction.ReturnToLobby
        assertEquals(0, defaultDelay.delaySeconds)
    }

    @Test
    fun `rejected submissions map to explicit errors without pretending success`() {
        val expected = mapOf(
            OperationFailure.NOT_AUTHORIZED to 403,
            OperationFailure.STALE_CONTEXT to 409,
            OperationFailure.INVALID_ARGUMENT to 400,
            OperationFailure.UNAVAILABLE to 503,
            OperationFailure.QUEUE_FULL to 429,
            OperationFailure.OWNER_CLOSED to 503,
            OperationFailure.KEY_CONFLICT to 409,
            OperationFailure.TIMED_OUT to 504,
            OperationFailure.EXECUTION_FAILED to 500,
            OperationFailure.OUTCOME_UNKNOWN to 503,
        )

        expected.forEach { (failure, status) ->
            val server = FakeServer(submitResult = OperationSubmission.Rejected(failure))
            val harness = enable(server)
            val response = harness.web.route(WebMethod.POST, "/room/close").handler.respond(
                call(
                    server, WebMethod.POST, "/room/close",
                    headers = mapOf("idempotency-key" to listOf("key-$failure")),
                    body = openBody(),
                ),
            )

            assertEquals(status, response.status, "failure=$failure")
            val json = response.jsonObject()
            assertEquals(failure.name, json.field("error").asText())
            assertFalse(json.fields.containsKey("operationId"))
            assertFalse(json.fields.containsKey("state"))
        }
    }

    @Test
    fun `operation lookup keeps found missing and denied results separate`() {
        val operation = sampleOperation()
        val server = FakeServer(
            lookup = { id ->
                if (id == operation.id) OperationLookup.Found(operation) else OperationLookup.Missing
            },
        )
        val harness = enable(server)
        val handler = harness.web.route(WebMethod.GET, "/operations/{applicationId}/{sequence}").handler

        val found = handler.respond(
            call(
                server, WebMethod.GET, "/operations/app-1/9",
                pathParameters = mapOf("applicationId" to "app-1", "sequence" to "9"),
            ),
        )
        assertEquals(200, found.status)
        val json = found.jsonObject()
        assertEquals("app-1", json.field("id").asObject().field("applicationId").asText())
        assertEquals(9L, json.field("id").asObject().field("sequence").asLong())
        assertEquals("RUNNING", json.field("state").asText())
        assertEquals("2026-10-25T01:02:03Z", json.field("createdAt").asText())
        assertEquals("2026-10-25T01:02:04Z", json.field("updatedAt").asText())
        assertEquals(WebJson.Null, json.field("failure"))
        assertEquals(WebJson.Null, json.field("detail"))
        val action = json.field("action").asObject()
        assertEquals("OPEN_ROOM", action.field("type").asText())
        assertEquals("app-1", action.field("expectedHost").asObject().field("applicationId").asText())

        val missing = handler.respond(
            call(
                server, WebMethod.GET, "/operations/app-1/99",
                pathParameters = mapOf("applicationId" to "app-1", "sequence" to "99"),
            ),
        )
        assertEquals(404, missing.status)
        assertEquals("NOT_FOUND", missing.jsonObject().field("error").asText())

        server.lookup = { OperationLookup.Denied }
        val denied = handler.respond(
            call(
                server, WebMethod.GET, "/operations/app-1/9",
                pathParameters = mapOf("applicationId" to "app-1", "sequence" to "9"),
            ),
        )
        assertEquals(403, denied.status)
        assertEquals("NOT_AUTHORIZED", denied.jsonObject().field("error").asText())

        assertEquals(
            listOf(
                OperationId("app-1", 9),
                OperationId("app-1", 99),
                OperationId("app-1", 9),
            ),
            server.lookedUp,
        )
    }

    @Test
    fun `operation lookup rejects invalid path values without querying`() {
        val server = FakeServer()
        val harness = enable(server)
        val handler = harness.web.route(WebMethod.GET, "/operations/{applicationId}/{sequence}").handler

        assertInvalidArgument {
            handler.respond(
                call(
                    server, WebMethod.GET, "/operations/app-1/not-a-number",
                    pathParameters = mapOf("applicationId" to "app-1", "sequence" to "not-a-number"),
                ),
            )
        }
        assertInvalidArgument {
            handler.respond(
                call(
                    server, WebMethod.GET, "/operations/app-1/-1",
                    pathParameters = mapOf("applicationId" to "app-1", "sequence" to "-1"),
                ),
            )
        }
        assertInvalidArgument {
            handler.respond(
                call(
                    server, WebMethod.GET, "/operations//9",
                    pathParameters = mapOf("applicationId" to " ", "sequence" to "9"),
                ),
            )
        }

        assertTrue(server.lookedUp.isEmpty())
    }

    @Test
    fun `operation snapshot serializes return action context failure and detail`() {
        val operation = sampleOperation(
            action = ServerAction.ReturnToLobby(
                expectedHost = HostContext("app-1", 4),
                expectedRoom = RoomContext("session-1", 2),
                delaySeconds = 12,
            ),
            state = OperationState.FAILED,
            failure = OperationFailure.STALE_CONTEXT,
            detail = "房间代次已变化",
        )
        val server = FakeServer(lookup = { OperationLookup.Found(operation) })
        val harness = enable(server)

        val json = harness.web.route(WebMethod.GET, "/operations/{applicationId}/{sequence}").handler
            .respond(
                call(
                    server, WebMethod.GET, "/operations/app-1/9",
                    pathParameters = mapOf("applicationId" to "app-1", "sequence" to "9"),
                ),
            ).jsonObject()

        val action = json.field("action").asObject()
        assertEquals("RETURN_TO_LOBBY", action.field("type").asText())
        assertEquals("session-1", action.field("expectedRoom").asObject().field("sessionId").asText())
        assertEquals(2L, action.field("expectedRoom").asObject().field("generation").asLong())
        assertEquals(12L, action.field("delaySeconds").asLong())
        assertEquals("FAILED", json.field("state").asText())
        assertEquals("STALE_CONTEXT", json.field("failure").asText())
        assertEquals("房间代次已变化", json.field("detail").asText())
    }

    @Test
    fun `disable closes every registration exactly once`() {
        val harness = enable()
        val registrations = harness.web.registrations

        assertEquals(9, registrations.size)
        assertTrue(registrations.all { it.closes == 0 })

        harness.plugin.onDisable()
        assertTrue(registrations.all { it.closes == 1 })

        harness.plugin.onDisable()
        assertTrue(registrations.all { it.closes == 1 })
    }

    @Test
    fun `enable failure closes registrations made before the failure`() {
        val web = RecordingWeb().apply { failOnPath = "/room/restart" }
        val context = FakeContext(web = web)

        assertThrows(IllegalStateException::class.java) { AdminPanelPlugin().onEnable(context) }

        assertEquals(4, web.registrations.size)
        assertTrue(web.registrations.all { it.closes == 1 })
    }

    @Test
    fun `asset registration failure closes every route`() {
        val web = RecordingWeb().apply { failAssets = true }
        val context = FakeContext(web = web)

        assertThrows(IllegalStateException::class.java) { AdminPanelPlugin().onEnable(context) }

        assertEquals(8, web.registrations.size)
        assertTrue(web.registrations.all { it.closes == 1 })
    }
}
