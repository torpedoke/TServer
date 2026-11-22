package tserver.launcher.bootstrap

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Collections
import java.util.Properties
import tserver.web.transport.WebServerConfig

/**
 * 独立的 Web/管理面配置，与官方引擎的 `config/server.properties` 分开。
 *
 * - 默认关闭；开启后必须配置足够长度的 token，`TSERVER_WEB_TOKEN` 覆盖文件值；
 * - token 只在本对象内部保存，`toString`、错误信息和日志都不回显原值；
 * - `web.plugin_grants.<id>` 是宿主显式授权，插件描述中的 `server-access` 只表示请求；
 * - 应用数据根目录缺失时不创建任何文件，Web 保持关闭。
 */
internal class WebConfiguration private constructor(
    val enabled: Boolean,
    val bindAddress: String,
    val port: Int,
    private val token: String,
    grants: Map<String, Set<String>>,
) {
    /** 宿主对每个应用插件授予的核心能力；未列出表示不授予。 */
    val pluginGrants: Map<String, Set<String>> =
        Collections.unmodifiableMap(LinkedHashMap(grants.mapValues { (_, value) ->
            Collections.unmodifiableSet(LinkedHashSet(value))
        }))

    /** 只在组装传输层时读取；调用方不得记录返回值。 */
    fun serverConfig(): WebServerConfig = WebServerConfig(
        bindAddress = bindAddress,
        port = port,
        token = token,
    )

    /** 该插件被宿主显式授予的能力；插件自身声明只表达需求。 */
    fun grantsFor(pluginId: String): Set<String> = pluginGrants[pluginId] ?: emptySet()

    override fun toString(): String = "WebConfiguration(enabled=$enabled, bind=$bindAddress:$port, " +
        "token=${if (token.isEmpty()) "未设置" else "已设置"}, grants=${pluginGrants.keys.sorted()})"

    companion object {
        const val FILE_NAME = "web.properties"
        const val ENV_TOKEN = "TSERVER_WEB_TOKEN"
        const val MIN_TOKEN_LENGTH = 16
        const val MAX_TOKEN_LENGTH = 4096
        const val DEFAULT_BIND = "127.0.0.1"
        const val DEFAULT_PORT = 5124

        /** 首版核心能力；其他业务权限由插件自行命名，不属于宿主授予范围。 */
        val CORE_GRANTS: Set<String> = setOf("server.read", "room.manage")

        /** 管理面板默认获得两项核心能力；可在配置中显式覆盖或清空。 */
        val DEFAULT_GRANTS: Map<String, Set<String>> = mapOf("tserver-admin" to CORE_GRANTS)

        private const val GRANT_PREFIX = "web.plugin_grants."
        private val PLUGIN_ID = Regex("[a-z][a-z0-9_-]{0,63}")

        private val TEMPLATE = """
            # UTF-8；修改后重启生效。
            # web.enabled=true 时必须配置至少 $MIN_TOKEN_LENGTH 个无空白字符的 token；
            # 环境变量 $ENV_TOKEN 覆盖 web.token（不会打印原值）。
            web.enabled=false
            web.bind=$DEFAULT_BIND
            # 0 表示由系统分配空闲端口，仅用于独立实验。
            web.port=$DEFAULT_PORT
            web.token=
            # 宿主显式授予应用插件的核心能力，逗号分隔；插件描述只表达请求。
            web.plugin_grants.tserver-admin=server.read,room.manage
        """.trimIndent() + "\n"

        /**
         * 读取配置。`root == null` 表示没有应用数据目录：不写文件，Web 保持关闭。
         * 非法值直接抛出带键名的 [IllegalArgumentException]，消息中不含 token 原值。
         */
        fun load(root: Path?, environment: Map<String, String> = System.getenv()): WebConfiguration {
            if (root == null) {
                return WebConfiguration(false, DEFAULT_BIND, DEFAULT_PORT, "", DEFAULT_GRANTS)
            }
            val file = root.resolve("config").resolve(FILE_NAME)
            Files.createDirectories(file.parent)
            if (!Files.exists(file)) {
                Files.writeString(file, TEMPLATE, Charsets.UTF_8, StandardOpenOption.CREATE_NEW)
            }
            val properties = Properties().apply { Files.newBufferedReader(file, Charsets.UTF_8).use(::load) }

            val enabled = when (val value = properties.getProperty("web.enabled", "false").trim()) {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("web.enabled 必须是 true 或 false，实际为：$value")
            }
            val bind = properties.getProperty("web.bind", DEFAULT_BIND).trim()
            require(bind.isNotEmpty()) { "web.bind 不能为空" }
            require(bind.none { it.isWhitespace() || Character.isISOControl(it) }) {
                "web.bind 不能包含空白或控制字符"
            }
            val port = parsePort(properties.getProperty("web.port", DEFAULT_PORT.toString()))
            // 环境变量存在即覆盖，空值表示显式清空；原值不进入任何提示信息。
            val token = environment[ENV_TOKEN] ?: properties.getProperty("web.token", "").trim()
            if (enabled) validateToken(token)
            val grants = parseGrants(properties)
            return WebConfiguration(enabled, bind, port, token, grants)
        }

        /** 0 仅用于独立实验；生产端口必须是 1..65535。 */
        private fun parsePort(value: String): Int {
            val text = value.trim()
            require(text.matches(Regex("[0-9]{1,5}"))) { "web.port 必须是 0..65535 的整数，实际为：$text" }
            val port = text.toInt()
            require(port in 0..65535) { "web.port 必须是 0..65535 的整数，实际为：$text" }
            return port
        }

        private fun validateToken(token: String) {
            require(token.length >= MIN_TOKEN_LENGTH) {
                "web.enabled=true 时 token（web.token 或 $ENV_TOKEN）至少 $MIN_TOKEN_LENGTH 个字符"
            }
            require(token.length <= MAX_TOKEN_LENGTH) { "token 长度超过 $MAX_TOKEN_LENGTH" }
            require(token.none { it.isWhitespace() || Character.isISOControl(it) }) {
                "token 不能包含空白或控制字符"
            }
        }

        /** 显式空值表示撤销默认授权；未知权限名直接拒绝整个配置。 */
        private fun parseGrants(properties: Properties): Map<String, Set<String>> {
            val grants = LinkedHashMap<String, Set<String>>(DEFAULT_GRANTS)
            for (name in properties.stringPropertyNames().sorted()) {
                if (!name.startsWith(GRANT_PREFIX)) continue
                val pluginId = name.removePrefix(GRANT_PREFIX)
                require(PLUGIN_ID.matches(pluginId)) { "web.plugin_grants 包含无效插件 ID：$pluginId" }
                val granted = LinkedHashSet<String>()
                properties.getProperty(name).split(',').forEach { token ->
                    val item = token.trim()
                    if (item.isEmpty()) return@forEach
                    require(item in CORE_GRANTS) { "web.plugin_grants.$pluginId 包含未知权限：$item" }
                    granted += item
                }
                grants[pluginId] = Collections.unmodifiableSet(granted)
            }
            return grants
        }
    }
}
