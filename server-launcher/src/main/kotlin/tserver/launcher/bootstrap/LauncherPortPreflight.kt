package tserver.launcher.bootstrap

internal enum class LauncherService(val displayName: String) {
    GAME("游戏"),
    WEB("管理面"),
    MOD_SYNC("Mod 同步"),
}

internal data class LauncherPortUse(
    val service: LauncherService,
    val port: Int,
    val bindAddress: String? = null,
)

internal data class LauncherPortConflict(
    val first: LauncherPortUse,
    val second: LauncherPortUse,
)

/**
 * launcher 内部服务的数值端口不能重复。不同 bind 不改变该结论：引擎默认监听
 * 地址可能覆盖具体地址，且跨平台的双栈行为并不一致，因此这里采用保守拒绝。
 */
internal fun findLauncherPortConflicts(
    game: LauncherPortUse,
    web: LauncherPortUse?,
    modSync: LauncherPortUse?,
): List<LauncherPortConflict> {
    val uses = listOfNotNull(game, web, modSync)
    return buildList {
        for (firstIndex in uses.indices) {
            for (secondIndex in firstIndex + 1 until uses.size) {
                val first = uses[firstIndex]
                val second = uses[secondIndex]
                if (first.port == second.port) add(LauncherPortConflict(first, second))
            }
        }
    }
}

internal fun launcherPortConflictMessage(conflicts: List<LauncherPortConflict>): String =
    "启动前端口配置冲突：" + conflicts.joinToString("；") { conflict ->
        val first = describe(conflict.first)
        val second = describe(conflict.second)
        "$first 与 $second 使用相同端口 ${conflict.first.port}（即使 bind 不同也保守拒绝）"
    } + "。请修改 web.port、server.port 或 mods.sync.port。"

private fun describe(use: LauncherPortUse): String =
    if (use.bindAddress == null) {
        "${use.service.displayName}（端口 ${use.port}）"
    } else {
        val endpoint = if (use.bindAddress.contains(':')) "[${use.bindAddress}]:${use.port}"
        else "${use.bindAddress}:${use.port}"
        "${use.service.displayName}（$endpoint）"
    }
