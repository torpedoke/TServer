package tserver.headless.official115

/**
 * 官方 PC 1.15 房主监听端口。
 *
 * 字段证据（本地反编译 source_pc 与 javap game-lib.jar 一致）：
 * - `com.corrodinggames.rts.gameFramework.j.ad` 有 `public int m;`，即网络端口字段。
 * - `ad.b(boolean)` 字节码先执行 `ad.m = l.B().bQ.networkPort`，随后 `ao.a(false)` 绑定 TCP、
 *   `ao.a(true)` 绑定 UDP，两者都读取 `ad.m`，所以 TCP 与 UDP 必然是同一端口。
 * - `SettingsEngine` 有 `public int networkPort;`。无头环境把 `l.aU` 打开后 `getIntPref` 直接返回默认值，
 *   写 Preferences 不生效，只有写该字段才能改端口。
 */
internal object Official115ListenPorts {
    /** 官方 PC 1.15 的默认端口。 */
    const val DEFAULT: Int = 5123

    fun requireValid(port: Int) {
        require(port in 1..65535) { "监听端口必须是 1..65535：$port" }
    }

    /** 回读校验：TCP 与 UDP 必须同时等于配置端口，只改日志不算绑定成功。 */
    fun allMatch(port: Int, tcpPort: Int, udpPort: Int): Boolean =
        tcpPort == port && udpPort == port
}
