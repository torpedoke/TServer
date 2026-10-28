package tserver.headless.official115

/** 只回答“这名正在注册的客户端是否处于带外同步中”，不授予任何账号或管理权限。 */
fun interface Official115ChecksumAdmissionPolicy {
    fun allows(connection: Any, name: String?, ip: String?): Boolean

    /** 以官方连接对象身份释放临时放行；名字不能用于推断连接是否关闭。 */
    fun connectionClosed(connection: Any) {}
}

/**
 * 包 110 校验和比较的窄接点。
 *
 * 原版只允许客户端 checksum 与 `NetworkEngine.z()` 相等；这里仅当
 * 已登记的加入者 Presence 命中同名、同 IP 且尚未 synced 时临时放行。
 * 任何异常都回落到原版拒绝。
 */
internal object Official115ChecksumAdmission {
    private data class Binding(
        val owner: Any,
        val policy: Official115ChecksumAdmissionPolicy,
    )

    @Volatile private var binding: Binding? = null

    fun install(owner: Any, policy: Official115ChecksumAdmissionPolicy) {
        binding = Binding(owner, policy)
    }

    fun clear(owner: Any) {
        val current = binding
        if (current?.owner === owner) binding = null
    }

    @JvmStatic
    fun allow(owner: Any, connection: Any, name: String?, ip: String?, clientChecksum: Int, serverChecksum: Int): Boolean {
        if (clientChecksum == serverChecksum) return true
        val current = binding ?: return false
        if (current.owner !== owner) return false
        return runCatching { current.policy.allows(connection, name, ip) }.getOrDefault(false)
    }
}
