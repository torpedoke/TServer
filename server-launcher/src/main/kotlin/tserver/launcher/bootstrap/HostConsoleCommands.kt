package tserver.launcher.bootstrap

import tserver.runtime.application.HostedRoom
import tserver.runtime.application.HostState
import tserver.runtime.application.RoomHost

import tserver.game.OperationResult
import tserver.runtime.command.*

/** 应用级命令只接收本机控制台；玩家和插件仍只有各自的房间能力。 */
internal class HostConsoleCommands<R : HostedRoom>(
    private val host: RoomHost<R>,
    private val restartServer: (() -> OperationResult)? = null,
    private val pluginHealth: () -> List<tserver.api.application.PluginHealth> = { emptyList() },
    private val roomConfiguration: () -> String = { "当前房间没有已解析的 RoomSpec。" },
    private val roomRecommendations: () -> String = { "没有可导入的房间推荐。" },
    private val roomDiagnostics: () -> tserver.api.application.RoomDiagnosticsReport = { tserver.api.application.RoomDiagnosticsReport.Unsupported },
    private val currentScope: () -> CommandScope?,
) : AutoCloseable {
    private val registry = CommandRegistry()
    private val definitions: List<CommandDefinition> = listOf(
        hostCommand("room diagnostics") {
            description = "查看本机已发布的房间诊断；远端 F2 未实现"
            permission = "tserver.host.control"
            execute { CommandMessage(CommandStatus.SUCCESS, roomDiagnosticsText(roomDiagnostics())) }
        },
        hostCommand("room recommendations") {
            description = "列出插件提供的推荐及可固定导入的版本摘要"
            permission = "tserver.host.control"
            execute { CommandMessage(CommandStatus.SUCCESS, roomRecommendations()) }
        },
        hostCommand("room config") {
            description = "查看房间有效配置、来源与实际应用版本"
            permission = "tserver.host.control"
            execute { CommandMessage(CommandStatus.SUCCESS, roomConfiguration()) }
        },
        hostCommand("plugins") {
            description = "查看插件启用状态、失败原因和命令冲突"
            permission = "tserver.host.control"
            execute {
                CommandMessage(CommandStatus.SUCCESS, pluginHealth().joinToString("\n", prefix = "插件状态\n") {
                    "${it.id ?: it.file}：${it.state} [${it.code}] ${it.detail}"
                })
            }
        },
        operation("room open", "创建新房", "旧房已关闭时，创建全新引擎与房间", host::open,
            availableWhen = { host.state == HostState.CLOSED }),
        operation("room close", "关闭当前房间", "断开连接并释放引擎，控制台继续运行", host::close),
        operation("room restart", "重建房间", "确认旧房清理成功后创建新房，玩家需要重新连接", host::restart),
        hostCommand("room help") {
            text = "房间命令帮助"
            description = "查看房间命令列表，或查看一个子命令的用途"
            permission = "tserver.host.control"
            examples("room help", "room help close")
            val child = optional("子命令", CommandTypes.choices(
                listOf("open", "close", "restart", "config", "recommendations", "diagnostics", "help").associateWith { it }, ignoreCase = true))
            execute { context -> roomHelp(context[child], context.invocation) }
        },
        operation("shutdown", "关闭服务端", "清理当前房间并退出服务端；清理失败时保留控制台", host::shutdown,
            commandAliases = listOf("server shutdown")),
        hostCommand("server restart") {
            text = "重启服务端"
            description = "清理当前房间后更换服务端进程，由 launcher 启动新进程"
            permission = "tserver.host.control"
            available = { restartServer != null }
            execute {
                val supported = restartServer
                if (supported == null) {
                    return@execute CommandMessage(CommandStatus.FAILED,
                        "当前进程没有 launcher 管理，不能自动重启；请使用正常启动入口。")
                }
                when (val result = supported()) {
                    OperationResult.Accepted -> CommandMessage(CommandStatus.ACCEPTED,
                        "已请求重启服务端；当前房间清理完成，等待新进程启动。")
                    is OperationResult.Rejected -> CommandMessage(CommandStatus.FAILED,
                        "重启服务端未完成（${result.reason}），未启动新进程；可重试清理或关服。")
                }
            }
        },
        hostCommand("host status") {
            text = "宿主状态"
            description = "查看应用状态和房间重建序号"
            permission = "tserver.host.control"
            execute { status() }
        },
    )
    private val topLevelDefinitions: List<CommandDefinition> = listOf(
        hostCommand("help") {
            description = "查看当前可用的控制台命令"
            permission = "tserver.host.control"
            execute { context ->
                CommandMessage(CommandStatus.SUCCESS, buildString {
                    append("控制台命令")
                    visibleCommands(context.invocation).forEach {
                        append('\n').append(it.usage()).append("：").append(it.description)
                    }
                })
            }
        },
        hostCommand("status") {
            description = "无房间时查看宿主状态"
            permission = "tserver.host.control"
            execute { status() }
        },
    )
    private val routedRoots: Set<String> = buildSet {
        definitions.forEach { definition ->
            (listOf(definition.name) + definition.aliases).forEach { path ->
                add(commandRoot(path))
            }
            add("tserver:${commandRoot(definition.name)}")
        }
    }
    val dispatcher = CommandDispatcher(registry,
        CommandPermissionPolicy { invocation, _ -> invocation.source == CommandSource.Console },
        CommandExecutionGuard { invocation ->
            if (invocation.scope == null || invocation.scope != currentScope())
                CommandMessage(CommandStatus.STALE, "房间或对局已改变，请重新输入命令") else null
        }, CommandRateLimit())

    init {
        install(registry)
        topLevelDefinitions.forEach { registry.register("tserver", it) }
    }

    /** 安装到当前房间帮助列表，权限仍限定控制台。 */
    fun install(target: CommandRegistry) { definitions.forEach { target.register("tserver", it) } }

    internal val declaredDefinitions: List<CommandDefinition> get() = definitions + topLevelDefinitions
    internal val routedDefinitions: List<CommandDefinition> get() = definitions

    fun handles(text: String): Boolean = commandRoot(text) in routedRoots

    /** 空白 room 只在完整输入时归一化为帮助；room xxx 仍交给正常诊断。 */
    fun normalize(text: String): String =
        if (text.trim().lowercase(java.util.Locale.ROOT) == "room") "room help" else text

    private fun status() = CommandMessage(CommandStatus.SUCCESS,
        "宿主状态：${host.state.chinese()}；房间序号：${host.revision}。" +
            if (host.state == HostState.CLOSED) "使用 room open 创建新房，shutdown 关服。" else "")

    private fun roomHelp(child: String?, invocation: CommandInvocation): CommandMessage =
        CommandMessage(CommandStatus.SUCCESS, buildString {
        append("房间命令帮助（控制台无需前缀）")
        visibleCommands(invocation)
            .filter { it.name.startsWith("room ") && (child == null || it.name == "room $child") }
            .forEach { append('\n').append(it.usage()).append("：").append(it.description) }
        append('\n').append(status().text)
    })

    private fun operation(name: String, title: String, detail: String, action: () -> OperationResult,
        commandAliases: List<String> = emptyList(), availableWhen: () -> Boolean = { true }) = hostCommand(name) {
        text = title
        description = detail
        permission = "tserver.host.control"
        available = availableWhen
        aliases(*commandAliases.toTypedArray())
        execute {
            val previous = host.state
            if (!availableWhen()) {
                return@execute CommandMessage(CommandStatus.DENIED,
                    if (name == "room open") "当前已有房间或正在清理；不能重复创建新房。"
                    else "此命令当前不可用。")
            }
            when (val result = action()) {
                OperationResult.Accepted -> CommandMessage(CommandStatus.SUCCESS,
                    if (name == "room close" && previous == HostState.CLOSED) "当前没有房间，无需重复关闭；宿主状态：无房间。"
                    else "$title：已完成；宿主状态：${host.state.chinese()}。")
                is OperationResult.Rejected -> CommandMessage(if (host.state == HostState.CLOSING) CommandStatus.ACCEPTED else CommandStatus.FAILED,
                    if (host.state == HostState.CLOSING) "清理已受理，后台任务尚未结束；确认释放前禁止开新房。"
                    else if (name == "room open" && host.state == HostState.OPEN)
                        "当前已有房间；重建请使用 room restart，或先 room close 再 room open。"
                    else "$title：未完成（${result.reason}）；宿主状态：${host.state.chinese()}。" +
                        if (host.state == HostState.CLEANUP_FAILED) "旧房资源尚未确认释放，可显式重试 room close 或 shutdown。" else "")
            }
        }
    }

    private fun hostCommand(name: String, definition: CommandBuilder.() -> Unit): CommandDefinition =
        command(name) {
            definition()
            domain = CommandDomain.HOST
            sources = setOf(CommandSourceKind.CONSOLE)
        }

    private fun commandRoot(path: String): String =
        path.trim().split(Regex("\\s+"), limit = 2).first().lowercase(java.util.Locale.ROOT)

    private fun visibleCommands(invocation: CommandInvocation): List<CommandDefinition> =
        registry.visible(invocation, CommandPermissionPolicy { request, _ ->
            request.source == CommandSource.Console
        })

    override fun close() { dispatcher.close(); registry.unregisterOwner("tserver") }
}

private fun HostState.chinese(): String = when (this) {
    HostState.CLOSED -> "无房间"
    HostState.OPEN -> "房间运行中"
    HostState.CLOSING -> "正在清理，等待后台任务结束"
    HostState.CLEANUP_FAILED -> "清理失败，禁止创建新房"
    HostState.STOPPED -> "已关服"
}

/** Explicit DTO projection: never reflects plugin objects or Throwable values. */
internal fun roomDiagnosticsJson(report: tserver.api.application.RoomDiagnosticsReport): com.google.gson.JsonObject {
    fun room(s: tserver.api.application.RoomDiagnosticsSnapshot): Map<String, Any?> = linkedMapOf(
        "room" to mapOf("cluster" to s.room.server.cluster.value, "server" to s.room.server.server.value, "instance" to s.room.instance.value),
        "state" to s.state, "sampledAt" to s.sampledAt.toString(), "sequence" to s.sequence,
        "startAttempt" to s.startAttempt?.let { mapOf("attemptId" to it.attemptId, "generation" to it.generation,
            "state" to it.state.name, "mapId" to it.mapId, "failureCode" to it.failureCode,
            "failureReason" to it.failureReason, "rebuildRequired" to it.rebuildRequired) },
        "configuration" to s.configuration?.let { mapOf("specId" to it.specId, "desiredRevision" to it.desiredRevision, "appliedRevision" to it.appliedRevision, "digest" to it.digest, "state" to it.state) },
        "writers" to s.writers?.let { mapOf("teams" to it.teams, "settings" to it.settings, "members" to it.members, "moderation" to it.moderation) },
        "automation" to s.automation?.let { mapOf("boundary" to it.boundary, "pending" to it.pending, "unknownScope" to it.unknownScope,
            "rejectedAdmissions" to it.rejectedAdmissions, "rejectedExecutions" to it.rejectedExecutions,
            "droppedReceipts" to it.droppedReceipts, "lastCode" to it.lastCode) },
        "plugins" to s.plugins.map { mapOf("id" to it.id, "enabled" to it.enabled, "active" to it.active, "required" to it.required, "state" to it.state, "consume" to it.consume, "provide" to it.provide, "policyDomains" to it.policyDomains) },
        "providers" to s.providers.map { mapOf("domain" to it.domain, "id" to it.id, "registered" to it.registered, "selected" to it.selected, "authorized" to it.authorized, "active" to it.active) },
        "decisions" to s.decisions.map { mapOf("domain" to it.domain, "provider" to it.provider, "decision" to it.decision, "reason" to it.reason, "configurationRevision" to it.configurationRevision, "observedAt" to it.observedAt.toString()) },
        "protections" to s.protections.map { mapOf("provider" to it.provider, "kind" to it.kind, "scope" to it.scope, "deadline" to it.deadline.toString(), "remainingMillis" to it.remainingMillis) },
        "operations" to s.operations.map { mapOf("id" to it.id, "owner" to it.owner, "state" to it.state, "failure" to it.failure, "blocker" to it.blocker, "action" to it.action, "acceptedAt" to it.acceptedAt?.toString(), "remainingMillis" to it.remainingMillis, "revision" to it.revision) },
        "admission" to s.admission.map { mapOf("state" to it.state, "count" to it.count) },
        "presentations" to s.presentations.map { mapOf("slot" to it.slot, "provider" to it.provider, "registered" to it.registered, "selected" to it.selected, "authorized" to it.authorized, "active" to it.active, "lastOutcome" to it.lastOutcome) },
    )
    fun value(item: Any?): com.google.gson.JsonElement = when (item) {
        null -> com.google.gson.JsonNull.INSTANCE
        is String -> com.google.gson.JsonPrimitive(item)
        is Boolean -> com.google.gson.JsonPrimitive(item)
        is Number -> com.google.gson.JsonPrimitive(item)
        is List<*> -> com.google.gson.JsonArray().apply { item.forEach { add(value(it)) } }
        is Map<*, *> -> com.google.gson.JsonObject().apply { item.forEach { (key, fieldValue) -> add(key as String, value(fieldValue)) } }
        else -> error("INVALID_DIAGNOSTIC_TYPE")
    }
    return value(linkedMapOf(
        "availability" to report.availability.name, "scope" to "LOCAL_ONLY", "remoteAvailability" to "UNSUPPORTED", "isolatedWorkerAvailability" to "UNSUPPORTED",
        "rooms" to report.rooms.map(::room),
    )).asJsonObject
}

internal fun roomDiagnosticsText(report: tserver.api.application.RoomDiagnosticsReport): String =
    "房间诊断 scope=LOCAL_ONLY remote=UNSUPPORTED（远端 F2 未实现）" + System.lineSeparator() + roomDiagnosticsJson(report).toString()
