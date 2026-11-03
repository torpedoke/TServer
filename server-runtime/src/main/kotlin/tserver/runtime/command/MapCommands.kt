package tserver.runtime.command

import tserver.game.*
import tserver.runtime.GameSession

internal fun registerMapCommands(registry: CommandRegistry, session: GameSession) {
    val types = CommandTypes.choices(
        mapOf("skirmish" to LobbyMapType.SKIRMISH, "custom" to LobbyMapType.CUSTOM), ignoreCase = true)
    registry.register("tserver", command("map list") {
        domain = CommandDomain.ROOM
        sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
        phases = setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH)
        text = "服务端地图目录"
        description = "按类型列出服务端地图，每页 5 项"
        permission = "tserver.room.map.list"
        examples("map list custom 2", "map list skirmish", "map list")
        val type = optional("类型", types, default = LobbyMapType.CUSTOM,
            purpose = "地图类型：skirmish 为官方地图，custom 为服务端自定义地图",
            example = "custom")
        val page = optional("页码", CommandTypes.integer(1), default = 1,
            purpose = "目录页码，从 1 开始，每页 5 项",
            example = "2")
        execute { context ->
            val catalog = session.lobbyCatalog()
            val scope = context.invocation.scope
            val selectedType = context[type]
            when {
                catalog == null -> CommandMessage(CommandStatus.FAILED, "地图目录暂不可用")
                catalog.generation != scope?.generation -> CommandMessage(CommandStatus.STALE, "地图目录代次已过期")
                selectedType in catalog.disabledMapTypes -> CommandMessage(CommandStatus.FAILED,
                    "官方地图已禁用（maps.official_enabled=false）；请使用 map list custom")
                else -> {
                    val maps = catalog.maps.filter { it.selection.type == selectedType }.sortedBy { it.selection.id.value }
                    val pages = maxOf(1, (maps.size + 4) / 5)
                    val number = context[page]
                    if (number > pages) CommandMessage(CommandStatus.INVALID_ARGUMENT, "页码超出范围：1 到 $pages")
                    else CommandMessage(CommandStatus.SUCCESS, buildString {
                        append("地图目录 $selectedType $number/$pages（${maps.size} 项）")
                        maps.drop((number - 1) * 5).take(5).forEach { append('\n').append(it.selection.id.value) }
                        if (maps.isEmpty()) append("；此类型没有地图，请将 .tmx 放入服务端 maps 目录后重启")
                    })
                }
            }
        }
    })
    registry.register("tserver", command("map set") {
        domain = CommandDomain.ROOM
        sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
        phases = setOf(EnginePhase.LOBBY)
        text = "选择服务端地图"
        description = "明确指定类型与目录内相对路径或完整标题"
        permission = "tserver.room.map.set"
        examples("map set custom \"目录内相对路径.tmx\"", "map set skirmish \"官方地图标题\"")
        val type = required("类型", types,
            purpose = "地图类型：skirmish 为官方地图，custom 为服务端自定义地图",
            example = "custom")
        val map = required("地图", CommandTypes.text, remaining = true,
            purpose = "目录内相对路径或完整标题，含空格时用引号包住",
            example = "\"目录内相对路径.tmx\"")
        execute { context ->
            val catalog = session.lobbyCatalog()
            val scope = context.invocation.scope
            val selectedType = context[type]
            if (catalog == null) CommandMessage(CommandStatus.FAILED, "地图目录暂不可用")
            else if (scope == null || catalog.generation != scope.generation) {
                CommandMessage(CommandStatus.STALE, "地图目录代次已过期")
            } else if (selectedType in catalog.disabledMapTypes) {
                CommandMessage(CommandStatus.FAILED,
                    "官方地图已禁用（maps.official_enabled=false）；请使用 map set custom")
            } else {
                val query = context[map]
                val maps = catalog.maps.filter { it.selection.type == selectedType }
                val exact = maps.filter { it.selection.id.value == query }
                val candidates = exact.ifEmpty { maps.filter { it.title == query } }
                when (candidates.size) {
                    0 -> CommandMessage(CommandStatus.INVALID_ARGUMENT, "目录中没有这张地图，请使用 map list 查看")
                    1 -> {
                        val selected = candidates.single()
                        val actor = when (val source = context.invocation.source) {
                            CommandSource.Console -> RoomActor.Server
                            is CommandSource.Player -> RoomActor.Player(source.id)
                        }
                        when (val result = session.applyLobbyAction(LobbyRequest(actor, scope.generation,
                            LobbyAction.UpdateSettings(LobbySettingsPatch(map = selected.selection))))) {
                            OperationResult.Accepted -> CommandMessage(CommandStatus.SUCCESS, "已选择地图：${selected.selection.id.value}")
                            is OperationResult.Rejected -> CommandMessage(CommandStatus.FAILED, when (result.reason) {
                                RejectReason.NOT_AUTHORIZED -> "选图失败：房间控制权已失效"
                                RejectReason.STALE_GENERATION -> "选图失败：对局代次已过期"
                                RejectReason.INVALID_STATE -> "选图失败：${tserver.runtime.operationRejectionText(result)}"
                                RejectReason.INVALID_ARGUMENT -> "选图失败：地图目录或参数已失效"
                                else -> "选图失败：操作被拒绝（${result.reason}）"
                            })
                        }
                    }
                    else -> CommandMessage(CommandStatus.INVALID_ARGUMENT,
                        "地图标题重名，请改用目录相对路径：\n" + candidates.take(5).joinToString("\n") { it.selection.id.value })
                }
            }
        }
    })
}
