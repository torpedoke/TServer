package tserver.runtime.command

import tserver.game.*
import tserver.runtime.GameSession

internal fun registerAdminLobbyCommands(registry: CommandRegistry, session: GameSession) {
    registerAdminSettingsCommands(registry, session)
    val member = adminMemberArgument(session)
    val teamType = object : CommandArgumentType<LobbyTeam> {
        override val label = "队伍1..100或auto"
        override val example = "2"
        override fun parse(text: String, invocation: CommandInvocation): ArgumentResult<LobbyTeam> = when {
            text.equals("auto", ignoreCase = true) -> ArgumentResult.Value(LobbyTeam.Auto)
            else -> text.toIntOrNull()?.takeIf { it in 1..100 }?.let { ArgumentResult.Value(LobbyTeam.Fixed(it - 1)) }
                ?: ArgumentResult.Invalid("队伍使用1..100，内部从0计数；或auto，不接受原版特殊负数")
        }
    }
    registry.register("tserver", command("player team") {
        adminLobbyCommand("修改玩家队伍", "按加入编号改队，队伍从1开始；仅控制台/房主；持续模式可能重调和", "tserver.room.player.manage")
        examples("player team #2 1", "player team #2 auto")
        val target = required("编号", member, purpose = "players中的#joinSequence，可省略#；不是槽位", example = "#2")
        val team = required("队伍", teamType, purpose = "1..100转换为内部0..99；auto由引擎按当前规则计算", example = "2")
        execute { context ->
            val observed = adminObservation(session, context.invocation)
            if (observed is AdminObservation.Rejected) return@execute observed.reply
            val selected = context[target]
            if (selected.current((observed as AdminObservation.Ready).snapshot) == null) return@execute staleAdminTarget()
            adminWriteReply(adminWrite(session, context.invocation,
                LobbyAction.SetTeam(selected.ref.player, context[team], expectedSlot = selected.ref.slot,
                    expectedJoinSequence = selected.ref.joinSequence), observed.snapshot),
                "已确认 #" + selected.ref.joinSequence + " 的队伍修改", teamNotice = true)
        }
    })
    registry.register("tserver", command("player move") {
        adminLobbyCommand("移动玩家位置", "按加入编号移动到空槽位；槽位从1开始，已占用位置请用player swap", "tserver.room.player.manage")
        examples("player move #2 4")
        val target = required("编号", member, purpose = "players中的加入编号，不是槽位", example = "#2")
        val slot = required("槽位", CommandTypes.integer(1, ADMIN_MAX_MEMBERS),
            purpose = "用户槽位从1开始；必须小于等于当前实际容量且为空，不进行隐式交换", example = "4")
        execute { context ->
            val observed = adminObservation(session, context.invocation)
            if (observed is AdminObservation.Rejected) return@execute observed.reply
            val snapshot = (observed as AdminObservation.Ready).snapshot
            val selected = context[target]
            if (!validAdminRoster(snapshot) || selected.current(snapshot) == null) return@execute staleAdminTarget()
            val position = context[slot] - 1
            val capacity = snapshot.lobbyRules?.capacity
            if (capacity == null || capacity !in 1..ADMIN_MAX_MEMBERS) return@execute CommandMessage(CommandStatus.FAILED,
                "FACTS_UNAVAILABLE：实际槽位容量未确认，未移动")
            if (position >= capacity) return@execute CommandMessage(CommandStatus.INVALID_ARGUMENT, "槽位超出实际容量：1 到 " + capacity)
            if (snapshot.players.any { it.connected && it.slot == position && it.id != selected.ref.player }) {
                return@execute CommandMessage(CommandStatus.INVALID_ARGUMENT, "目标槽位已占用；未移动，请用 player swap <#编号1> <#编号2> 精确交换")
            }
            adminWriteReply(adminWrite(session, context.invocation,
                LobbyAction.MovePlayer(selected.ref.player, LobbyPosition.Slot(position), expectedSlot = selected.ref.slot,
                    allowSwap = false, expectedJoinSequence = selected.ref.joinSequence), observed.snapshot),
                "已确认 #" + selected.ref.joinSequence + " 移至槽位 " + context[slot], teamNotice = true)
        }
    })
    registry.register("tserver", command("player spectate") {
        adminLobbyCommand("转为观战", "按加入编号转观战；不自动开启观战，不关闭持续编队", "tserver.room.player.manage")
        examples("player spectate #2")
        val target = required("编号", member, purpose = "players中的加入编号，不是槽位", example = "#2")
        execute { context ->
            val observed = adminObservation(session, context.invocation)
            if (observed is AdminObservation.Rejected) return@execute observed.reply
            val selected = context[target]
            if (selected.current((observed as AdminObservation.Ready).snapshot) == null) return@execute staleAdminTarget()
            adminWriteReply(adminWrite(session, context.invocation,
                LobbyAction.MovePlayer(selected.ref.player, LobbyPosition.Spectator, expectedSlot = selected.ref.slot,
                    allowSwap = false, expectedJoinSequence = selected.ref.joinSequence), observed.snapshot),
                "已确认 #" + selected.ref.joinSequence + " 转为观战", teamNotice = true)
        }
    })
    registry.register("tserver", command("player swap") {
        adminLobbyCommand("交换两名玩家位置", "两个目标均按加入化身和原槽位校验；不是按槽位找当前 occupant", "tserver.room.player.manage")
        examples("player swap #2 #3")
        val first = required("编号1", member, purpose = "第一名真人/AI的加入编号，不是槽位", example = "#2")
        val second = required("编号2", member, purpose = "第二名真人/AI的加入编号；两名目标必须不同", example = "#3")
        execute { context ->
            val observed = adminObservation(session, context.invocation)
            if (observed is AdminObservation.Rejected) return@execute observed.reply
            val snapshot = (observed as AdminObservation.Ready).snapshot
            val a = context[first]
            val b = context[second]
            if (!validAdminRoster(snapshot) || a.current(snapshot) == null || b.current(snapshot) == null) return@execute staleAdminTarget()
            if (a.ref.player == b.ref.player || a.ref.slot == b.ref.slot) return@execute CommandMessage(CommandStatus.INVALID_ARGUMENT,
                "交换需要两个不同的加入编号和槽位，未执行")
            adminWriteReply(adminWrite(session, context.invocation, LobbyAction.SwapPlayers(a.ref, b.ref), snapshot),
                "已确认 #" + a.ref.joinSequence + " 与 #" + b.ref.joinSequence + " 交换位置", teamNotice = true)
        }
    })
    registerAdminAiCommands(registry, session)
}

private fun CommandBuilder.adminLobbyCommand(title: String, detail: String, access: String) {
    domain = CommandDomain.ROOM
    sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
    phases = setOf(EnginePhase.LOBBY)
    text = title
    description = detail
    permission = access
}

private enum class AdminAiOperation(val text: String) { ADD("添加 AI"), FILL("填充 AI"), CLEAR("清理 AI") }

private fun registerAdminAiCommands(registry: CommandRegistry, session: GameSession) {
    registry.register("tserver", command("ai add") {
        adminLobbyCommand("添加AI", "仅控制台/房主；每次最多64，失败/UNKNOWN即停；部分成功不是原子事务", "tserver.room.ai.manage")
        examples("ai add", "ai add 3")
        val count = optional("数量", CommandTypes.integer(1, ADMIN_MAX_AI_BATCH), default = 1,
            purpose = "1..64，默认1；受实际容量和准入策略限制，逐项复查，不重试UNKNOWN", example = "3")
        execute { context -> executeAdminAiBatch(session, context.invocation, AdminAiOperation.ADD, context[count]) }
    })
    registry.register("tserver", command("ai fill") {
        adminLobbyCommand("AI填充空槽", "按执行前已确认容量冻结数量，每次最多64；不循环追满、不替换任何成员", "tserver.room.ai.manage")
        examples("ai fill")
        execute { context -> executeAdminAiBatch(session, context.invocation, AdminAiOperation.FILL) }
    })
    registry.register("tserver", command("ai clear") {
        adminLobbyCommand("清理全部已确认AI", "冻结执行前AI化身，每次最多64；不删除真人或类型未知成员；部分失败即停", "tserver.room.ai.manage")
        examples("ai clear")
        execute { context -> executeAdminAiBatch(session, context.invocation, AdminAiOperation.CLEAR) }
    })
}

private fun executeAdminAiBatch(session: GameSession, invocation: CommandInvocation, operation: AdminAiOperation,
                              requested: Int = 0): CommandMessage {
    val initial = adminObservation(session, invocation)
    if (initial is AdminObservation.Rejected) return initial.reply
    val snapshot = (initial as AdminObservation.Ready).snapshot
    if (!validAdminRoster(snapshot)) return CommandMessage(CommandStatus.FAILED, "FACTS_UNAVAILABLE：名册身份/槽位不完整，批量未执行")
    val scope = invocation.scope!!
    val frozenAi = if (operation == AdminAiOperation.CLEAR) snapshot.players.filter {
        it.connected && it.ai == true && !it.remoteHuman
    }.sortedBy { it.joinSequence }.map { it.adminTarget(scope) } else emptyList()
    val skippedUnknown = if (operation == AdminAiOperation.CLEAR) snapshot.players.count {
        it.connected && (it.ai == null || it.remoteHuman && it.ai == true)
    } else 0
    val count = when (operation) {
        AdminAiOperation.ADD -> requested
        AdminAiOperation.CLEAR -> frozenAi.size
        AdminAiOperation.FILL -> {
            val capacity = snapshot.lobbyRules?.capacity
            if (capacity == null || capacity !in 1..ADMIN_MAX_MEMBERS) return CommandMessage(CommandStatus.FAILED,
                "FACTS_UNAVAILABLE：实际槽位容量未知，不能推算填充数量；未执行")
            capacity - snapshot.players.count { it.connected && it.slot in 0 until capacity }
        }
    }
    if (count !in 0..ADMIN_MAX_AI_BATCH) return CommandMessage(CommandStatus.INVALID_ARGUMENT,
        "本次需要处理 " + count + " 项，超过单次上限 " + ADMIN_MAX_AI_BATCH + "；未执行。请使用有界的 ai add [数量] 或 removeai #编号 分批处理")
    // Freeze the invoking player's incarnation as well as each target before the first write.
    val sourceTarget = (invocation.source as? CommandSource.Player)?.let { source ->
        snapshot.players.single { it.id == source.id }.adminTarget(scope)
    }
    var confirmed = 0
    fun summary(stop: CommandMessage? = null, unknown: Int = 0): CommandMessage {
        val unexecuted = count - confirmed - unknown
        val tail = if (skippedUnknown > 0) "；另跳过身份/AI类型未确认成员 " + skippedUnknown else ""
        val status = when {
            stop != null -> stop.status
            skippedUnknown > 0 -> CommandStatus.FAILED
            else -> CommandStatus.SUCCESS
        }
        return CommandMessage(status, operation.text + "：计划 " + count + "；已确认 " + confirmed +
            "；UNKNOWN " + unknown + "；未执行 " + unexecuted + tail +
            (stop?.let { "\n停止原因：" + it.text } ?: "") +
            "\n逐项执行，不是原子事务；已确认项未回滚，UNKNOWN不自动重试。\n" + TEAM_MODE_NOTICE)
    }
    repeat(count) { index ->
        val observed = adminObservation(session, invocation)
        if (observed is AdminObservation.Rejected) return summary(observed.reply)
        val current = (observed as AdminObservation.Ready).snapshot
        if (!validAdminRoster(current)) return summary(CommandMessage(CommandStatus.FAILED, "FACTS_UNAVAILABLE：名册变化后无法确认目标"))
        if (sourceTarget != null && sourceTarget.current(current) == null) return summary(CommandMessage(CommandStatus.STALE,
            "发起房主的加入化身发生变化，不再继续此批操作"))
        val action = if (operation == AdminAiOperation.CLEAR) {
            val target = frozenAi[index]
            if (target.current(current) == null) return summary(staleAdminTarget())
            LobbyAction.RemoveAi(target.ref)
        } else {
            val capacity = current.lobbyRules?.capacity
            if (operation == AdminAiOperation.FILL && capacity != snapshot.lobbyRules?.capacity) return summary(
                CommandMessage(CommandStatus.STALE, "实际槽位容量已变化；本次冻结的填充计划停止"))
            if (capacity != null && capacity in 1..ADMIN_MAX_MEMBERS &&
                current.players.count { it.connected && it.slot in 0 until capacity } >= capacity) return summary(
                CommandMessage(CommandStatus.FAILED, "NO_FREE_SLOTS：当前没有空闲参赛位置"))
            LobbyAction.AddAi
        }
        when (val result = adminWrite(session, invocation, action, current)) {
            AdminWriteResult.Confirmed -> confirmed++
            is AdminWriteResult.Stopped -> return summary(result.reply, if (result.unknown) 1 else 0)
        }
    }
    return summary()
}
