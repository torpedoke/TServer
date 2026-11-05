package tserver.plugins.admin

import tserver.api.application.ApplicationProblem
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.HostContext
import tserver.api.application.OperationId
import tserver.api.application.OperationSnapshot
import tserver.api.application.RoomContext
import tserver.api.application.RoomPlayer
import tserver.api.application.RoomSnapshot
import tserver.api.application.RoomUnit
import tserver.api.application.RoomUnitSnapshot
import tserver.api.application.ServerAction
import tserver.api.web.WebJson
import java.math.BigDecimal

/**
 * 把宿主发布的只读状态与操作快照写成 [WebJson] 树。
 *
 * 这里不反射插件 DTO，也不引入 Gson/Ktor；字段名是面板页面的稳定契约。
 */
internal object AdminJson {
    /** Whitelisted projection of the same owner-published public DTO. */
    fun diagnostics(report: tserver.api.application.RoomDiagnosticsReport): WebJson.Object {
        fun room(s: tserver.api.application.RoomDiagnosticsSnapshot): Map<String, Any?> = linkedMapOf(
            "room" to mapOf("cluster" to s.room.server.cluster.value, "server" to s.room.server.server.value, "instance" to s.room.instance.value),
            "state" to s.state, "sampledAt" to s.sampledAt.toString(), "sequence" to s.sequence,
            "configuration" to s.configuration?.let { mapOf("specId" to it.specId, "desiredRevision" to it.desiredRevision, "appliedRevision" to it.appliedRevision, "digest" to it.digest, "state" to it.state) },
            "plugins" to s.plugins.map { mapOf("id" to it.id, "enabled" to it.enabled, "active" to it.active, "required" to it.required, "state" to it.state, "consume" to it.consume, "provide" to it.provide, "policyDomains" to it.policyDomains) },
            "providers" to s.providers.map { mapOf("domain" to it.domain, "id" to it.id, "registered" to it.registered, "selected" to it.selected, "authorized" to it.authorized, "active" to it.active) },
            "decisions" to s.decisions.map { mapOf("domain" to it.domain, "provider" to it.provider, "decision" to it.decision, "reason" to it.reason, "configurationRevision" to it.configurationRevision, "observedAt" to it.observedAt.toString()) },
            "protections" to s.protections.map { mapOf("provider" to it.provider, "kind" to it.kind, "scope" to it.scope, "deadline" to it.deadline.toString(), "remainingMillis" to it.remainingMillis) },
            "operations" to s.operations.map { mapOf("id" to it.id, "owner" to it.owner, "state" to it.state, "failure" to it.failure, "blocker" to it.blocker, "action" to it.action, "acceptedAt" to it.acceptedAt?.toString(), "remainingMillis" to it.remainingMillis, "revision" to it.revision) },
            "admission" to s.admission.map { mapOf("state" to it.state, "count" to it.count) },
            "presentations" to s.presentations.map { mapOf("slot" to it.slot, "provider" to it.provider, "registered" to it.registered, "selected" to it.selected, "authorized" to it.authorized, "active" to it.active, "lastOutcome" to it.lastOutcome) },
        )
        return diagnosticValue(linkedMapOf(
            "availability" to report.availability.name, "scope" to "LOCAL_ONLY", "remoteAvailability" to "UNSUPPORTED", "isolatedWorkerAvailability" to "UNSUPPORTED",
            "rooms" to report.rooms.map(::room),
        )) as WebJson.Object
    }

    private fun diagnosticValue(value: Any?): WebJson = when (value) {
        null -> WebJson.Null
        is String -> WebJson.String(value)
        is Boolean -> WebJson.Boolean(value)
        is Long -> number(value)
        is Int -> number(value.toLong())
        is List<*> -> WebJson.Array(value.map(::diagnosticValue))
        is Map<*, *> -> WebJson.Object(value.entries.associate { (key, item) -> (key as String) to diagnosticValue(item) })
        else -> error("INVALID_DIAGNOSTIC_TYPE")
    }

    fun snapshot(snapshot: ApplicationSnapshot): WebJson.Object = obj(
        "host" to host(snapshot.context),
        "state" to WebJson.String(snapshot.state.name),
        "room" to (snapshot.room?.let { room(it) } ?: WebJson.Null),
        "localServer" to (snapshot.localServer?.let { server(it) } ?: WebJson.Null),
        "roomSpecs" to WebJson.Array(snapshot.roomSpecs.map(WebJson::String)),
        "rooms" to WebJson.Array(snapshot.rooms.map { d -> obj(
            "specId" to WebJson.String(d.spec.id.value), "instance" to WebJson.String(d.ref.instance.value),
            "cluster" to WebJson.String(d.ref.server.cluster.value), "server" to WebJson.String(d.ref.server.server.value),
            "role" to WebJson.String(d.spec.role.name), "state" to WebJson.String(d.lifecycle.name),
            "phase" to (d.gamePhase?.name?.let(WebJson::String) ?: WebJson.Null),
            "admission" to WebJson.String(d.admission.name),
            "protocol" to WebJson.String(d.spec.compatibility.protocol),
            "content" to WebJson.String(d.spec.compatibility.content),
            "mode" to ((d.spec as? tserver.room.EntryRoomSpec)?.mode?.name?.let(WebJson::String) ?: WebJson.Null),
            "pools" to WebJson.Array(d.pools.map { WebJson.String(it.value) }),
            "endpoint" to (d.endpoint?.let {
                obj("host" to WebJson.String(it.host), "port" to number(it.port.toLong()),
                    "query" to (it.query?.let(WebJson::String) ?: WebJson.Null))
            } ?: WebJson.Null),
            "occupied" to number(d.capacity.occupied.toLong()), "pending" to number(d.capacity.pending.toLong()),
            "capacity" to number(d.capacity.limit.toLong())) }),
        "roomStates" to WebJson.Array(snapshot.roomStates.map { s -> obj(
            "cluster" to WebJson.String(s.ref.server.cluster.value), "server" to WebJson.String(s.ref.server.server.value),
            "instance" to WebJson.String(s.ref.instance.value), "specId" to WebJson.String(s.specId.value),
            "role" to WebJson.String(s.role.name), "process" to WebJson.String(s.process.name),
            "quality" to WebJson.String(s.quality.name), "reason" to (s.reason?.let(WebJson::String) ?: WebJson.Null),
            "sampleSequence" to (s.sampleSequence?.let(::number) ?: WebJson.Null),
            "sampleAgeMillis" to (s.sampleAgeMillis?.let(::number) ?: WebJson.Null)) }),
        "problem" to (snapshot.problem?.let { problem(it) } ?: WebJson.Null),
        "plugins" to WebJson.Array(snapshot.plugins.map {
            obj("id" to (it.id?.let(WebJson::String) ?: WebJson.Null),
                "file" to WebJson.String(it.file), "lifecycle" to (it.lifecycle?.let(WebJson::String) ?: WebJson.Null),
                "state" to WebJson.String(it.state.name), "code" to WebJson.String(it.code), "detail" to WebJson.String(it.detail))
        }),
    )

    fun host(context: HostContext): WebJson.Object = obj(
        "applicationId" to WebJson.String(context.applicationId),
        "revision" to number(context.revision),
    )

    fun server(ref: tserver.room.ServerRef): WebJson.Object = obj(
        "cluster" to WebJson.String(ref.cluster.value),
        "server" to WebJson.String(ref.server.value),
    )

    fun roomContext(context: RoomContext): WebJson.Object = obj(
        "sessionId" to WebJson.String(context.sessionId),
        "generation" to number(context.generation),
    )

    fun room(room: RoomSnapshot): WebJson.Object = obj(
        "context" to roomContext(room.context),
        "state" to WebJson.String(room.state.name),
        "sampleQuality" to WebJson.String(room.sampleQuality.name),
        "players" to WebJson.Array(room.players.map { player(it) }),
        "units" to (room.unitSnapshot?.let { unitSummary(it) } ?: WebJson.Null),
        "unitSampleFailure" to (room.unitSampleFailure?.let(WebJson::String) ?: WebJson.Null),
    )

    fun player(player: RoomPlayer): WebJson.Object = obj(
        "playerId" to WebJson.String(player.playerId),
        "joinSequence" to number(player.joinSequence),
        "name" to WebJson.String(player.name),
        "controller" to WebJson.Boolean(player.controller),
        "spectator" to WebJson.Boolean(player.spectator),
    )

    fun unitSnapshot(
        context: RoomContext,
        snapshot: RoomUnitSnapshot,
        sampleFailure: String?,
    ): WebJson.Object = obj(
        "context" to roomContext(context),
        "tick" to number(snapshot.tick),
        "sampledAt" to WebJson.String(snapshot.sampledAt.toString()),
        "sampleFailure" to (sampleFailure?.let(WebJson::String) ?: WebJson.Null),
        "count" to number(snapshot.units.size.toLong()),
        "byOwner" to WebJson.Array(snapshot.units.groupingBy { it.ownerSlot }.eachCount()
            .toSortedMap(compareBy(nullsLast()) { it })
            .map { (owner, count) -> obj(
                "ownerSlot" to (owner?.let { number(it.toLong()) } ?: WebJson.Null),
                "count" to number(count.toLong()),
            ) }),
        "byType" to WebJson.Array(snapshot.units.groupingBy { it.typeKey }.eachCount()
            .toSortedMap()
            .map { (type, count) -> obj(
                "typeKey" to WebJson.String(type),
                "count" to number(count.toLong()),
            ) }),
        "units" to WebJson.Array(snapshot.units.sortedBy { it.unitId }.map(::unit)),
    )

    private fun unitSummary(snapshot: RoomUnitSnapshot): WebJson.Object = obj(
        "tick" to number(snapshot.tick),
        "sampledAt" to WebJson.String(snapshot.sampledAt.toString()),
        "count" to number(snapshot.units.size.toLong()),
        "byOwner" to WebJson.Array(snapshot.units.groupingBy { it.ownerSlot }.eachCount()
            .toSortedMap(compareBy(nullsLast()) { it })
            .map { (owner, count) -> obj(
                "ownerSlot" to (owner?.let { number(it.toLong()) } ?: WebJson.Null),
                "count" to number(count.toLong()),
            ) }),
        "byType" to WebJson.Array(snapshot.units.groupingBy { it.typeKey }.eachCount()
            .toSortedMap()
            .map { (type, count) -> obj(
                "typeKey" to WebJson.String(type),
                "count" to number(count.toLong()),
            ) }),
    )

    private fun unit(unit: RoomUnit): WebJson.Object = obj(
        "unitId" to number(unit.unitId),
        "typeKey" to WebJson.String(unit.typeKey),
        "ownerSlot" to (unit.ownerSlot?.let { number(it.toLong()) } ?: WebJson.Null),
        "team" to (unit.team?.let { number(it.toLong()) } ?: WebJson.Null),
        "hp" to WebJson.Number(BigDecimal.valueOf(unit.hp)),
        "maxHp" to WebJson.Number(BigDecimal.valueOf(unit.maxHp)),
        "x" to WebJson.Number(BigDecimal.valueOf(unit.x)),
        "y" to WebJson.Number(BigDecimal.valueOf(unit.y)),
        "dead" to WebJson.Boolean(unit.dead),
    )

    fun problem(problem: ApplicationProblem): WebJson.Object = obj(
        "kind" to WebJson.String(problem.kind.name),
        "message" to WebJson.String(problem.message),
    )

    fun operationId(id: OperationId): WebJson.Object = obj(
        "applicationId" to WebJson.String(id.applicationId),
        "sequence" to number(id.sequence),
    )

    fun operation(operation: OperationSnapshot): WebJson.Object = obj(
        "id" to operationId(operation.id),
        "action" to action(operation.action),
        "state" to WebJson.String(operation.state.name),
        "createdAt" to WebJson.String(operation.createdAt.toString()),
        "updatedAt" to WebJson.String(operation.updatedAt.toString()),
        "failure" to (operation.failure?.let { WebJson.String(it.name) } ?: WebJson.Null),
        "detail" to (operation.detail?.let { WebJson.String(it) } ?: WebJson.Null),
    )

    fun action(action: ServerAction): WebJson.Object = when (action) {
        is ServerAction.OpenRoom -> obj(
            "type" to WebJson.String("OPEN_ROOM"),
            "specId" to (action.specId?.let(WebJson::String) ?: WebJson.Null),
            "expectedHost" to host(action.expectedHost),
        )

        is ServerAction.CloseRoom -> obj(
            "type" to WebJson.String("CLOSE_ROOM"),
            "target" to (action.target?.let(::target) ?: WebJson.Null), "drain" to WebJson.Boolean(action.drain),
            "expectedHost" to host(action.expectedHost),
        )

        is ServerAction.RestartRoom -> obj(
            "type" to WebJson.String("RESTART_ROOM"),
            "target" to (action.target?.let(::target) ?: WebJson.Null),
            "expectedHost" to host(action.expectedHost),
        )

        is ServerAction.ReturnToLobby -> obj(
            "type" to WebJson.String("RETURN_TO_LOBBY"),
            "expectedHost" to host(action.expectedHost),
            "expectedRoom" to roomContext(action.expectedRoom),
            "delaySeconds" to number(action.delaySeconds.toLong()),
        )
    }
    private fun target(ref: tserver.room.RoomRef) = obj("cluster" to WebJson.String(ref.server.cluster.value),
        "server" to WebJson.String(ref.server.server.value), "instance" to WebJson.String(ref.instance.value))

    /** 错误只暴露稳定的枚举名和脱敏文案，不冒充已完成结果。 */
    fun error(code: String, message: String): WebJson.Object = obj(
        "error" to WebJson.String(code),
        "message" to WebJson.String(message),
    )

    fun obj(vararg fields: Pair<String, WebJson>): WebJson.Object =
        WebJson.Object(linkedMapOf(*fields))

    fun number(value: Long): WebJson.Number = WebJson.Number(BigDecimal.valueOf(value))
}
