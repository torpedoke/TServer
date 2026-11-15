package tserver.api.gameplay

import java.nio.charset.StandardCharsets.UTF_8

/**
 * 从 Mod 资源节名后缀构造原版键，不是 displayName 查找器，也不验证资源已经加载。
 * [global_resource_能量] -> global("能量") -> g_能量。
 * 保留大小写与所有后缀字符，不猜测本地化显示名；读接口仍校验定义、scope 与上下文。
 */
object ResourceKeys {
    @JvmStatic fun global(sectionName: String): String = custom("g_", sectionName)
    @JvmStatic fun local(sectionName: String): String = custom("l_", sectionName)
    private fun custom(prefix: String, name: String): String {
        require(name.isNotBlank() && name.length <= 126 && name.none(Char::isISOControl) && UTF_8.newEncoder().canEncode(name)) {
            "Use a valid resource section suffix, not a display name or full section header"
        }
        return prefix + name
    }
}
