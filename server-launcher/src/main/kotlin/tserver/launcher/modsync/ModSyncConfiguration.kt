package tserver.launcher.modsync

import java.util.Properties

/**
 * TXJS 现有 relaymod 协议的服务器端配置。
 *
 * 该服务只读提供服务端已经加载的 Mod 副本；房间清单、Presence 与文件接口
 * 均使用客户端现有 `/api/v1` 协议，不要求客户端增加能力请求头。
 */
internal data class ModSyncConfiguration(
    val enabled: Boolean = true,
    val bindAddress: String = "0.0.0.0",
    val port: Int = 5125,
    /** 列表与玩家直连使用的外部地址；留空时启动时自动选择本机非回环 IPv4。 */
    val advertiseHost: String = "",
    /** 对外发布的房间名。 */
    val roomName: String = "TServer",
    /** 稳定 server_id；留空时每次进程启动生成新的 UUID。 */
    val serverId: String = "",
    /** 同时提供最小 RWList 列表接口，便于原版 TXJS 从列表进房并推导 `sid:`。 */
    val publicList: Boolean = true,
    val maxModBytes: Long = 128L * 1024 * 1024,
    val maxTotalBytes: Long = 256L * 1024 * 1024,
    /** Direct 使用游戏 TCP 端口；关闭本项只关闭旧 relaymod HTTP/列表端口。 */
    val httpEnabled: Boolean = true,
    /** Public player connection port (Entry). Null keeps the actual game port; Direct remains on gamePort. */
    val connectPort: Int? = null,
) {
    companion object {
        fun defaultPort(gamePort: Int): Int = when {
            gamePort <= 65_533 -> gamePort + 2
            gamePort > 2 -> gamePort - 2
            else -> 65_535
        }

        fun load(p: Properties, gamePort: Int): ModSyncConfiguration {
            fun bool(key: String, default: Boolean): Boolean =
                when (val raw = p.getProperty(key, default.toString()).trim()) {
                    "true" -> true
                    "false" -> false
                    else -> throw IllegalArgumentException("$key 必须为 true 或 false，实际为：$raw")
                }

            val enabled = bool("mods.sync.enabled", true)
            val httpEnabled = bool("mods.sync.http.enabled", true)
            val bind = p.getProperty("mods.sync.bind", "0.0.0.0").trim()
            require(bind.isNotEmpty() && bind.length <= 253 && bind.none { it.isWhitespace() || it in "/?#@" }) {
                "mods.sync.bind 必须是监听 IP 或主机名"
            }
            fun number(key: String, default: Long, maximum: Long): Long {
                val text = p.getProperty(key, default.toString()).trim()
                require(text.matches(Regex("[0-9]{1,12}"))) { "$key 必须是十进制正整数" }
                return text.toLong().also { require(it in 1..maximum) { "$key 超出允许范围" } }
            }

            val port = number("mods.sync.port", defaultPort(gamePort).toLong(), 65_535).toInt()
            require(!enabled || !httpEnabled || port != gamePort) { "Mod 同步 HTTP 端口不能与游戏端口相同" }
            val advertise = p.getProperty("mods.sync.advertise_host", "").trim()
            require(advertise.length <= 253 && advertise.none { it.isWhitespace() || it in "/?#@" }) {
                "mods.sync.advertise_host 必须是 host 或 IP，不能包含协议、端口或路径"
            }
            val roomName = p.getProperty("mods.sync.room_name", "TServer").trim()
            require(roomName.length in 1..64 && roomName.none(Char::isISOControl)) {
                "mods.sync.room_name 长度必须为 1..64 且不能包含控制字符"
            }
            val serverId = p.getProperty("mods.sync.server_id", "").trim()
            require(serverId.isEmpty() || serverId.matches(Regex("[A-Za-z0-9._:-]{1,128}"))) {
                "mods.sync.server_id 只能包含字母、数字、点、下划线、冒号和连字符，长度 1..128"
            }
            val publicList = bool("mods.sync.public_list", true)
            val connectPort = if (p.containsKey("mods.sync.connect_port"))
                number("mods.sync.connect_port", gamePort.toLong(), 65_535).toInt() else null
            val maxMod = number("mods.sync.max_mod_bytes", 128L * 1024 * 1024, 512L * 1024 * 1024)
            val maxTotal = number("mods.sync.max_total_bytes", 256L * 1024 * 1024, 1024L * 1024 * 1024)
            require(maxTotal >= maxMod) { "mods.sync.max_total_bytes 不能小于 max_mod_bytes" }
            return ModSyncConfiguration(
                enabled, bind, port, advertise, roomName, serverId, publicList, maxMod, maxTotal, httpEnabled, connectPort,
            )
        }
    }
}
