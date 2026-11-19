package tserver.launcher.bootstrap

import tserver.launcher.modsync.PreparedContent
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Properties
import tserver.runtime.RoomHostPolicyMode
import tserver.runtime.application.ResultReturnPolicy
import tserver.runtime.application.RoomAutoReturnPolicy
import java.time.Duration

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
    /** null 关闭类型过滤；非 null 时只允许集合内的类型，空集合拒绝全部。 */
    val allowedSpawnTypes: Set<String>? = null,
    val autoReturnPolicy: RoomAutoReturnPolicy = RoomAutoReturnPolicy(
        resultPolicy = if (enabledMods.isEmpty()) ResultReturnPolicy.STANDARD_ELIMINATION else ResultReturnPolicy.OFFICIAL_ONLY,
    ),
    val policySelection: tserver.api.policy.PolicySelection = tserver.api.policy.PolicySelection(),
    val connectionAdmissionSelection: tserver.api.policy.ConnectionAdmissionSelection = tserver.api.policy.ConnectionAdmissionSelection(),
    /** 独立单房模式下向官方引擎申请扩容的普通玩家槽位上限；null 表示沿用引擎默认。 */
    val capacity: Int? = null,
    val roomSpecInput: RoomSpecInput = RoomSpecInput.EMPTY,
    val preparedContent: PreparedContent? = null,
) {
    /** Call before backend/socket creation. A room-wide boolean gate is not this capability. */
    fun validateConnectionAdmissionBackend(backend: String, deferredBackendSupported: Boolean = false) {
        require(connectionAdmissionSelection.policies.isEmpty() ||
            (backend != "PROTOCOL" && deferredBackendSupported)) {
            "Connection admission policies are UNSUPPORTED by backend $backend (deferred registration required)"
        }
    }
    companion object {
        /** 官方 PC 1.15 的默认端口；旧配置缺少 server.port 时沿用它。 */
        const val DEFAULT_LISTEN_PORT: Int = 5123

        fun load(root: Path?, environment: Map<String, String> = System.getenv(),
                 allowPreparedContent: Boolean = PreparedContent.supports(environment)): ServerConfiguration {
            val preparedOverride = environment["TSERVER_PREPARED_CONTENT"]?.takeIf { it.isNotBlank() }
            if (root == null) {
                require(preparedOverride == null) { "Prepared content requires a server home" }
                return ServerConfiguration()
            }
            val file = root.resolve("config/server.properties")
            Files.createDirectories(file.parent)
            if (!Files.exists(file)) Files.writeString(file,
                "# UTF-8；修改后重启生效\nroom.allow_controller_return=true\nroom.auto_open=true\n" +
                    "plugins.disabled=\nplugins.required=\nserver.port=5123\n" +
                    "# 内置编队 setteams/teammode：写者必须显式选择；严格人数还需开局 gate\n" +
                    "# room.spec.writers.teams=tserver-fixed-teams\n" +
                    "# room.spec.policies.start_gates=tserver-fixed-teams:fixed-teams\n" +
                    "maps.official_enabled=true\nmods.enabled=\ngameplay.unit_actions=\ndebug.allow_room_controller=false\n" +
                    "# 刷兵类型白名单：true 仅允许列出的单位，空名单拒绝全部；false 允许当前启用的自定义类型\n" +
                    "# gameplay.spawn_whitelist_enabled=true\n# gameplay.spawn_units=exampleUnit,anotherUnit\n" +
                    "# 房主规则：none / first_player；specified_uid 尚未实现（TODO）\n" +
                    "room.host_policy=first_player\n" +
                    "# 自动返厅：auto=无 Mod 时标准淘汰，有 Mod 时仅官方结果；也可 official/standard_elimination/disabled\n" +
                    "room.return.result_policy=auto\nroom.return.delay_seconds=30\n" +
                    "# 连续无在线真人（含观战者）的宽限，0 关闭空房返厅\nroom.return.empty_grace_seconds=120\n" +
                    "# 自动结束模式：内置 return_to_lobby/close_room/restart_room；插件策略通过 room.policies.automatic_end 显式选择\n" +
                    "room.end.mode=return_to_lobby\n" +
                    "# 房间策略：controller/automatic_end 只接受一个指定提供者，gates 为逗号分隔集合，空值表示不启用\n" +
                    "room.policies.controller=\nroom.policies.automatic_end=\n" +
                    "room.policies.start_gates=\nroom.policies.admission_gates=\n" +
                    "# 请求级策略仅支持已安装异步注册桥接的后端；不是房间总门\n" +
                    "room.policies.connection_admission=\n" +
                    "# TXJS relaymod 兼容服务；HTTP 默认游戏端口+2（+1 保留给管理面）\n" +
                    "mods.sync.enabled=true\nmods.sync.http.enabled=true\nmods.sync.bind=0.0.0.0\n" +
                    "# mods.sync.advertise_host=192.168.1.2\n" +
                    "# mods.sync.port=5125\n" +
                    "# mods.sync.connect_port=5123  # Optional public Entry port; Direct uses server.port\n" +
                    "# mods.sync.server_id=\nmods.sync.public_list=true\n",
                Charsets.UTF_8, StandardOpenOption.CREATE_NEW)
            val properties = Properties().apply { Files.newBufferedReader(file, Charsets.UTF_8).use(::load) }
            val preparedPath = preparedOverride
                ?: properties.getProperty("content.prepared_spec", "").trim().takeIf { it.isNotEmpty() }
            val prepared = preparedPath?.let {
                require(allowPreparedContent) { "Prepared content requires an independent direct server" }
                require(properties.getProperty("mods.sync.enabled", "true").trim() == "true") {
                    "Prepared content requires Direct content transport"
                }
                PreparedContent.load(root.resolve(it).normalize())
            }
            if (prepared != null) {
                properties.setProperty("mods.enabled", prepared.enabledMods.sorted().joinToString(","))
            }
            unknownServerConfigurationKeys(properties).forEach { key ->
                System.err.println("[WARN] 未识别的 server.properties 配置键：$key（不会生效）")
            }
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
            require(actions.all(tserver.game.UnitActionSelector::validQualified)) {
                "gameplay.unit_actions 必须为 typeKey/原生ID 或 typeKey/action:行动名称，以逗号分隔"
            }
            require(actions.isEmpty() || mods.isNotEmpty()) { "action 写入要求显式启用 Mod" }
            val serverOnly = properties.getProperty("gameplay.server_only_actions")?.split(',')?.map { it.trim() }
                ?.filter { it.isNotEmpty() }?.toSet() ?: actions
            require(serverOnly.all(tserver.game.UnitActionSelector::validQualified)) {
                "gameplay.server_only_actions 必须为 typeKey/原生ID 或 typeKey/action:行动名称"
            }
            require(serverOnly.isEmpty() || mods.isNotEmpty()) { "服务器专用 action 要求显式启用 Mod" }
            // Compile once here for bounded/conflict validation before any worker/socket is created.
            tserver.game.UnitActionRuleTable.compile(actions, serverOnly)
            val configuredSpawnTypes = properties.getProperty("gameplay.spawn_units")
            val spawnWhitelistEnabled = when (properties.getProperty("gameplay.spawn_whitelist_enabled")?.trim()) {
                null -> configuredSpawnTypes != null // 旧配置显式设置的名单（含空名单）继续生效。
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("gameplay.spawn_whitelist_enabled 必须是 true 或 false")
            }
            val spawnTypes = if (spawnWhitelistEnabled) {
                val types = configuredSpawnTypes.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                require(types.all { it.matches(Regex("[\\p{L}\\p{N}_][\\p{L}\\p{N}_.:<>():-]{0,127}")) }) {
                    "gameplay.spawn_units 必须为 typeKey，以逗号分隔"
                }
                require(types.isEmpty() || mods.isNotEmpty()) { "配置刷兵白名单要求显式启用 Mod" }
                types
            } else {
                null
            }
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
            val capacity = properties.getProperty("server.capacity")?.trim()?.let { text ->
                require(text.matches(Regex("[0-9]{1,3}"))) { "server.capacity 必须是 1..100 的整数，实际为：$text" }
                text.toInt().also { require(it in 1..100) { "server.capacity 必须是 1..100 的整数，实际为：$text" } }
            }
            val sync = tserver.launcher.modsync.ModSyncConfiguration.load(properties, gamePort)
            val resultPolicy = when (val value = properties.getProperty("room.return.result_policy", "auto").trim()) {
                "auto" -> if (mods.isEmpty()) ResultReturnPolicy.STANDARD_ELIMINATION else ResultReturnPolicy.OFFICIAL_ONLY
                "official" -> ResultReturnPolicy.OFFICIAL_ONLY
                "standard_elimination" -> ResultReturnPolicy.STANDARD_ELIMINATION
                "disabled" -> ResultReturnPolicy.DISABLED
                else -> throw IllegalArgumentException("room.return.result_policy 无效：$value")
            }
            val endMode = properties.getProperty("room.end.mode", "return_to_lobby").trim()
            require(endMode == "return_to_lobby" || endMode == "close_room" || endMode == "restart_room") {
                "room.end.mode 必须是 return_to_lobby、close_room、restart_room，实际为：$endMode"
            }
            fun seconds(key: String, default: Int, maximum: Int): Int {
                val value = properties.getProperty(key, default.toString()).trim().toIntOrNull()
                require(value != null && value in 0..maximum) { "$key 必须是 0..$maximum 的整数" }
                return value
            }
            val autoReturn = RoomAutoReturnPolicy(resultPolicy,
                seconds("room.return.delay_seconds", 30, 3600),
                Duration.ofSeconds(seconds("room.return.empty_grace_seconds", 120, 86400).toLong()),
                endMode)
            return ServerConfiguration(allow, disabled, gamePort, autoOpen, officialMaps, mods, hostPolicy, actions, debug,
                modSync = sync, requiredPlugins = required, serverOnlyUnitActions = serverOnly,
                allowedSpawnTypes = spawnTypes,
                autoReturnPolicy = autoReturn, policySelection = policySelection(properties),
                connectionAdmissionSelection = connectionAdmissionSelection(properties),
                capacity = capacity,
                roomSpecInput = RoomSpecConfiguration.parse(properties), preparedContent = prepared)
        }

        private fun connectionAdmissionSelection(properties: Properties): tserver.api.policy.ConnectionAdmissionSelection {
            val key = "room.policies.connection_admission"
            val text = properties.getProperty(key)?.trim().orEmpty()
            val values = if (text.isEmpty()) emptyList() else text.split(',').map { value ->
                val parts = value.trim().split(':')
                require(parts.size == 2) { "$key 必须为 plugin-id:name" }
                tserver.api.policy.PolicyId(parts[0], parts[1])
            }
            require(values.distinct().size == values.size) { "$key 包含重复策略" }
            return tserver.api.policy.ConnectionAdmissionSelection(values.toSet())
        }

        private fun policySelection(properties: Properties): tserver.api.policy.PolicySelection {
            fun id(value: String, key: String): tserver.api.policy.PolicyId {
                val parts = value.split(':')
                require(parts.size == 2) { "$key 必须为 plugin-id:name" }
                return tserver.api.policy.PolicyId(parts[0], parts[1])
            }
            fun single(key: String) = properties.getProperty(key)?.trim()?.takeIf(String::isNotEmpty)?.let { id(it, key) }
            fun multiple(key: String): Set<tserver.api.policy.PolicyId> {
                val text = properties.getProperty(key)?.trim().orEmpty()
                if (text.isEmpty()) return emptySet()
                val values = text.split(',').map { id(it.trim(), key) }
                require(values.distinct().size == values.size) { "$key 包含重复策略" }
                return values.toSet()
            }
            return tserver.api.policy.PolicySelection(
                controller = single("room.policies.controller"),
                automaticEnd = single("room.policies.automatic_end"),
                startGates = multiple("room.policies.start_gates"),
                admissionGates = multiple("room.policies.admission_gates"),
            )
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
