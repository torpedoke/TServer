package tserver.launcher

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Properties
import tserver.runtime.RoomHostPolicyMode

internal data class ServerConfiguration(
    val allowControllerReturn: Boolean = true,
    val disabledPlugins: Set<String> = emptySet(),
    /** 官方引擎房主监听端口；TCP 与 UDP 共用同一个值。 */
    val listenPort: Int = DEFAULT_LISTEN_PORT,
    /**
     * 启动时是否自动创建并开放房间。false 时只运行应用/HTTP/控制台，不加载引擎，
     * 由管理面显式开房；旧配置缺少 `room.auto_open` 时保持自动开房。
     */
    val autoOpen: Boolean = true,
    /** 只关闭官方遭遇战图的发现与选择，不影响官方资源加载或自定义地图。 */
    val officialMapsEnabled: Boolean = true,
    val enabledMods: Set<String> = emptySet(),
    val hostPolicy: RoomHostPolicyMode = RoomHostPolicyMode.FIRST_PLAYER,
    /** typeKey/官方真实actionId，默认空集合关闭插件action写入。 */
    val allowedUnitActions: Set<String> = emptySet(),
    val debugAllowRoomController: Boolean = false,
    val modSync: tserver.launcher.modsync.ModSyncConfiguration = tserver.launcher.modsync.ModSyncConfiguration(),
    val requiredPlugins: Set<String> = emptySet(),
    val serverOnlyUnitActions: Set<String> = allowedUnitActions,
    /** 允许宿主生成的 Mod 单位类型；只有显式登记的类型才能由服务器生成。 */
    val allowedSpawnTypes: Set<String> = emptySet(),
) {
    companion object {
        /** 官方 PC 1.15 的默认端口；旧配置缺少 server.port 时沿用它。 */
        const val DEFAULT_LISTEN_PORT: Int = 5123

        fun load(root: Path?): ServerConfiguration {
            if (root == null) return ServerConfiguration()
            val file = root.resolve("config/server.properties")
            Files.createDirectories(file.parent)
            if (!Files.exists(file)) Files.writeString(file,
                "# UTF-8；修改后重启生效\nroom.allow_controller_return=true\nroom.auto_open=true\n" +
                    "plugins.disabled=\nplugins.required=\nserver.port=5123\n" +
                    "maps.official_enabled=true\nmods.enabled=\ngameplay.unit_actions=\ndebug.allow_room_controller=false\n" +
                    "# 房主规则：none / first_player；specified_uid 尚未实现（TODO）\n" +
                    "room.host_policy=first_player\n" +
                    "# TXJS relaymod 兼容服务；HTTP 默认游戏端口+2（+1 保留给管理面）\n" +
                    "mods.sync.enabled=true\nmods.sync.bind=0.0.0.0\n" +
                    "# mods.sync.advertise_host=192.168.1.2\n" +
                    "# mods.sync.port=5125\n" +
                    "# mods.sync.server_id=\nmods.sync.public_list=true\n",
                Charsets.UTF_8, StandardOpenOption.CREATE_NEW)
            val properties = Properties().apply { Files.newBufferedReader(file, Charsets.UTF_8).use(::load) }
            // 非法配置统一以 IllegalArgumentException 明确失败，与 server.port/plugins.disabled 一致。
            val allow = when (val value = properties.getProperty("room.allow_controller_return", "true").trim()) {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("room.allow_controller_return 必须是 true 或 false，实际为：$value")
            }
            // 旧配置没有该键时沿用自动开房，避免升级后管理面静默停摆。
            val autoOpen = when (val value = properties.getProperty("room.auto_open", "true").trim()) {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("room.auto_open 必须是 true 或 false，实际为：$value")
            }
            val officialMaps = when (val value = properties.getProperty("maps.official_enabled", "true").trim()) {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("maps.official_enabled 必须是 true 或 false，实际为：$value")
            }
            val disabled = properties.getProperty("plugins.disabled", "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val required = properties.getProperty("plugins.required", "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            require(required.all { it.matches(Regex("[a-z][a-z0-9_-]{0,63}")) }) { "plugins.required 包含无效插件 ID" }
            require(required.intersect(disabled).isEmpty()) { "必要插件不能同时禁用" }
            val mods = properties.getProperty("mods.enabled", "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            require(mods.all { it.matches(Regex("[a-z][a-z0-9_-]{0,63}")) }) { "mods.enabled 包含无效 Mod ID" }
            val actions = properties.getProperty("gameplay.unit_actions", "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            require(actions.all { it.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.:-]*/c[A-Za-z0-9_.:-]{1,128}")) }) {
                "gameplay.unit_actions 必须为 typeKey/cActionId，以逗号分隔"
            }
            require(actions.isEmpty() || mods.isNotEmpty()) { "action 写入要求显式启用 Mod" }
            val serverOnly = properties.getProperty("gameplay.server_only_actions")?.split(',')?.map { it.trim() }
                ?.filter { it.isNotEmpty() }?.toSet() ?: actions
            require(serverOnly.all { it.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.:-]*/c[A-Za-z0-9_.:-]{1,128}")) }) {
                "gameplay.server_only_actions 必须为 typeKey/cActionId"
            }
            require(serverOnly.isEmpty() || mods.isNotEmpty()) { "服务器专用 action 要求显式启用 Mod" }
            val spawnTypes = properties.getProperty("gameplay.spawn_units", "")
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            require(spawnTypes.all { it.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.:-]{0,127}")) }) {
                "gameplay.spawn_units 必须为 typeKey，以逗号分隔"
            }
            require(spawnTypes.isEmpty() || mods.isNotEmpty()) { "服务器生成单位要求显式启用 Mod" }
            require(disabled.all { it.matches(Regex("[a-z][a-z0-9_-]{0,63}")) }) { "plugins.disabled 包含无效插件 ID" }
            val hostPolicy = when (val value = properties.getProperty("room.host_policy", "first_player").trim()) {
                "none" -> RoomHostPolicyMode.NONE
                "first_player" -> RoomHostPolicyMode.FIRST_PLAYER
                "specified_uid" -> throw IllegalArgumentException("room.host_policy=specified_uid 尚未实现（TODO）")
                else -> throw IllegalArgumentException("room.host_policy 必须是 none 或 first_player，实际为：$value")
            }
            val debug = when (val value = properties.getProperty("debug.allow_room_controller", "false").trim()) {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("debug.allow_room_controller 必须是 true 或 false，实际为：$value")
            }
            val gamePort = listenPort(properties)
            val sync = tserver.launcher.modsync.ModSyncConfiguration.load(properties, gamePort)
            return ServerConfiguration(allow, disabled, gamePort, autoOpen, officialMaps, mods, hostPolicy, actions, debug,
                modSync = sync, requiredPlugins = required, serverOnlyUnitActions = serverOnly, allowedSpawnTypes = spawnTypes)
        }

        /** 缺值沿用 5123；显式值必须是 1..65535 的十进制整数。 */
        private fun listenPort(properties: Properties): Int {
            val text = properties.getProperty("server.port", DEFAULT_LISTEN_PORT.toString()).trim()
            require(text.matches(Regex("[0-9]{1,5}"))) { "server.port 必须是 1..65535 的整数，实际为：$text" }
            val port = text.toInt()
            require(port in 1..65535) { "server.port 必须是 1..65535 的整数，实际为：$text" }
            return port
        }
    }
}
