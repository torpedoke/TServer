package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.Registration
import tserver.api.application.ApplicationPluginContext
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.OperationId
import tserver.api.application.OperationLookup
import tserver.api.application.OperationSubmission
import tserver.api.application.PluginResources
import tserver.api.application.ServerAction
import tserver.api.application.ServerRequestAccess
import tserver.api.application.ServerView
import tserver.api.web.PluginWeb
import tserver.api.web.WebAccess
import tserver.api.web.WebBody
import tserver.api.web.WebCall
import tserver.api.web.WebHandler
import tserver.api.web.WebJson
import tserver.api.web.WebMethod
import tserver.api.web.WebRequestBody
import tserver.api.web.WebRequest
import tserver.api.web.WebResponse
import tserver.api.web.WebRoute
import tserver.plugins.extraction.web.ExtractionWebPlugin
import tserver.plugins.extraction.shared.AccountStore
import tserver.plugins.extraction.shared.ExtractionConfig
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.logging.Logger

class ExtractionWebPluginTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `web login accepts both game password length boundaries`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw-web")
        writeConfig(data)
        val store = AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("test")))
        val passwords = listOf("abc123", "x".repeat(256))
        passwords.forEachIndexed { index, password ->
            assertTrue(store.register("uuid-boundary-$index", "boundary$index", password)
                is tserver.plugins.extraction.shared.RegisterResult.Created)
        }
        val web = FakeWeb()
        val plugin = ExtractionWebPlugin()
        plugin.onEnable(context(web))
        try {
            passwords.forEachIndexed { index, password ->
                val response = web.call(WebMethod.POST, "/login", body(
                    "username" to WebJson.String("boundary$index"),
                    "password" to WebJson.String(password),
                ))
                assertEquals(200, response.status, "游戏内合法的 ${password.length} 位密码必须可网页登录")
            }
            for (password in listOf("short", "x".repeat(257))) {
                assertEquals(400, web.call(WebMethod.POST, "/login", body(
                    "username" to WebJson.String("boundary0"),
                    "password" to WebJson.String(password),
                )).status)
            }
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `web login spend binding and logout follow the plugin session contract`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw-web")
        writeConfig(data)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        // 账号只能在游戏内建立：这里模拟玩家已经用 `sw register` 注册过。
        assertTrue(AccountStore(data, config).register("uuid-webplayer", "Webplayer", "password1")
            is tserver.plugins.extraction.shared.RegisterResult.Created)

        val web = FakeWeb()
        val plugin = ExtractionWebPlugin()
        plugin.onEnable(context(web))
        try {
            // 网页注册被明确拒绝，而不是静默 404。
            val rejected = web.call(WebMethod.POST, "/register", body(
                "username" to WebJson.String("webplayer"),
                "password" to WebJson.String("password1"),
            ))
            assertEquals(403, rejected.status)
            assertEquals("REGISTER_IN_GAME", string(json(rejected), "error"))

            val loggedIn = web.call(WebMethod.POST, "/login", body(
                "username" to WebJson.String("webplayer"),
                "password" to WebJson.String("password1"),
            ))
            assertEquals(200, loggedIn.status)
            val loginBody = json(loggedIn)
            val token = string(loginBody, "token")
            assertTrue(token.length > 20)
            val bindingCode = string(loginBody, "bindingCode")
            assertTrue(bindingCode.matches(Regex("[A-Z2-9]{10}")))
            // 设密码只建立凭证；晋级要看胜场，所以新账号仍是游民。
            assertEquals("游民", string(objectField(loginBody, "account"), "rank"))
            assertEquals(10L, number(objectField(loginBody, "account"), "capacity"))
            assertEquals(0L, number(objectField(loginBody, "account"), "pending"))
            // 网页登录即视为凭证验证：游戏侧在有效期内视同已登录。
            assertTrue(number(objectField(loginBody, "account"), "webAuthUntil") > 0L)

            val state = json(web.call(
                WebMethod.GET,
                "/state",
                headers = mapOf("X-Search-Withdraw-Session" to listOf(token)),
            ))
            assertEquals("webplayer", string(objectField(state, "account"), "username"))
            assertEquals(10L, number(objectField(state, "account"), "coins"))

            val spent = json(web.call(
                WebMethod.POST,
                "/spend",
                body("coins" to WebJson.Number(BigDecimal("2"))),
                mapOf("X-Search-Withdraw-Session" to listOf(token)),
            ))
            assertEquals(2L, number(objectField(spent, "account"), "matchSpend"))

            // 投入不能超过余额：账号有 10 金币时设置 11 会被拒绝。
            assertEquals(400, web.call(
                WebMethod.POST,
                "/spend",
                body("coins" to WebJson.Number(BigDecimal("11"))),
                mapOf("X-Search-Withdraw-Session" to listOf(token)),
            ).status)

            val code = json(web.call(
                WebMethod.POST,
                "/binding-code",
                WebJson.Object(emptyMap()),
                mapOf("X-Search-Withdraw-Session" to listOf(token)),
            ))
            assertTrue(string(code, "bindingCode").matches(Regex("[A-Z2-9]{10}")))
            assertEquals(600L, number(code, "expiresInSeconds"))

            val wrong = web.call(WebMethod.POST, "/login", body(
                "username" to WebJson.String("webplayer"),
                "password" to WebJson.String("wrong-password"),
            ))
            assertEquals(401, wrong.status)

            assertEquals(200, web.call(
                WebMethod.POST,
                "/logout",
                WebJson.Object(emptyMap()),
                mapOf("X-Search-Withdraw-Session" to listOf(token)),
            ).status)
            // 登出必须让网页登录态一起失效，否则游戏侧还是「已登录」。
            assertEquals(0L, requireNotNull(AccountStore(data, config).account("webplayer")).webAuthUntil)
            assertEquals(401, web.call(
                WebMethod.GET,
                "/state",
                headers = mapOf("X-Search-Withdraw-Session" to listOf(token)),
            ).status)
            assertEquals(listOf("/" to "panel/"), web.assets)
        } finally {
            plugin.onDisable()
        }
    }

    private fun writeConfig(data: Path) {
        val shared = ExtractionConfig.sharedDirectory(data)
        Files.createDirectories(shared)
        Files.writeString(shared.resolve("search-withdraw.properties"), """
            startingCoins=10
            maxSpend=10
            mineRewardCoins=1
            extractorTypes=extractor,extractorT1
            deployTypeKey=swDeployPad
            actionPrefix=csw
            bindingCodeMinutes=10
            sessionMinutes=60
            maxAccounts=100
            passwordIterations=1000
        """.trimIndent() + "\n", Charsets.UTF_8)
    }

    private fun context(web: FakeWeb): ApplicationPluginContext = object : ApplicationPluginContext {
        override val pluginId = "tserver-search-withdraw-web"
        override val dataDirectory: Path = directory.resolve("plugins").resolve(pluginId)
        override val logger: Logger = Logger.getLogger("test.searchwithdraw.web")
        override val web: PluginWeb = web
        override val server: ServerView = object : ServerView {
            override fun snapshot(): ApplicationSnapshot = error("not used")
        }
        override val resources: PluginResources = object : PluginResources {
            override fun own(resource: AutoCloseable): Registration = Registration { resource.close() }
        }
    }

    private fun body(vararg fields: Pair<String, WebJson>): WebJson.Object =
        WebJson.Object(linkedMapOf(*fields))

    private fun json(response: WebResponse): WebJson.Object =
        (response.body as? WebBody.Json)?.value as? WebJson.Object
            ?: error("expected JSON object response")

    private fun objectField(root: WebJson.Object, name: String): WebJson.Object =
        root.fields[name] as? WebJson.Object ?: error("missing object $name")

    private fun string(root: WebJson.Object, name: String): String =
        (root.fields[name] as? WebJson.String)?.value ?: error("missing string $name")

    private fun number(root: WebJson.Object, name: String): Long =
        (root.fields[name] as? WebJson.Number)?.value?.longValueExact() ?: error("missing number $name")

    private class FakeWeb : PluginWeb {
        private val routes = LinkedHashMap<Pair<WebMethod, String>, WebHandler>()
        val assets = mutableListOf<Pair<String, String>>()

        override fun register(route: WebRoute, handler: WebHandler): Registration {
            val key = route.method to route.path
            check(routes.put(key, handler) == null) { "duplicate route $key" }
            return Registration { routes.remove(key) }
        }

        override fun assets(path: String, resourceRoot: String, access: WebAccess): Registration {
            assets += path to resourceRoot
            return Registration { }
        }

        fun call(
            method: WebMethod,
            path: String,
            body: WebJson? = null,
            headers: Map<String, List<String>> = emptyMap(),
        ): WebResponse {
            val handler = requireNotNull(routes[method to path]) { "no route $method $path" }
            return handler.handle(object : WebCall {
                override val request: WebRequest = object : WebRequest {
                    override val requestId = "request-1"
                    override val method = method
                    override val path = path
                    override val pathParameters: Map<String, String> = emptyMap()
                    override val query: Map<String, List<String>> = emptyMap()
                    override val headers = headers
                    override val body: WebRequestBody = object : WebRequestBody {
                        private val bytes = body?.let(::encodeJson)?.toByteArray(Charsets.UTF_8)
                            ?: ByteArray(0)
                        override val size: Long get() = bytes.size.toLong()
                        override fun bytes(): ByteArray = bytes.copyOf()
                        override fun text(): String = String(bytes, Charsets.UTF_8)
                        override fun json(): WebJson = body ?: error("empty body")
                    }
                }
                override val principal = null
                override val access: WebAccess = WebAccess.Public
                override val server: ServerRequestAccess = object : ServerRequestAccess {
                    override fun snapshot(): ApplicationSnapshot = error("not used")
                    override fun submit(requestKey: String, action: ServerAction): OperationSubmission =
                        error("not used")
                    override fun operation(id: OperationId): OperationLookup = OperationLookup.Denied
                }
            }).toCompletableFuture().get()
        }

        private fun encodeJson(value: WebJson): String = when (value) {
            is WebJson.Object -> value.fields.entries.joinToString(",", "{", "}") {
                "\"${it.key}\":${encodeJson(it.value)}"
            }
            is WebJson.Array -> value.values.joinToString(",", "[", "]", transform = ::encodeJson)
            is WebJson.String -> "\"${value.value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
            is WebJson.Number -> value.value.toPlainString()
            is WebJson.Boolean -> value.value.toString()
            WebJson.Null -> "null"
        }
    }
}
