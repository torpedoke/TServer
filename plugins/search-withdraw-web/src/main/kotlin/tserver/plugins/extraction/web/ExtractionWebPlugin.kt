package tserver.plugins.extraction.web

import tserver.api.Registration
import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.web.WebAccess
import tserver.api.web.WebCall
import tserver.api.web.WebInputException
import tserver.api.web.WebJson
import tserver.api.web.WebResponse
import tserver.api.web.get
import tserver.api.web.post
import tserver.plugins.extraction.shared.AccountStore
import tserver.plugins.extraction.shared.AccountView
import tserver.plugins.extraction.shared.ExtractionConfig
import tserver.plugins.extraction.shared.LoginResult
import tserver.plugins.extraction.shared.RegisterResult
import java.math.BigDecimal
import java.time.Duration
import java.util.logging.Level

/**
 * 搜打撤账号 Web 入口。只负责账号与投入配置；开局扣款、MOD 触发和结算由
 * `tserver-search-withdraw-room.jar` 完成，两边通过带锁账号文件共享状态。
 */
class ExtractionWebPlugin : ApplicationPlugin {
    private val lock = Any()
    private var registrations: List<Registration> = emptyList()
    private var store: AccountStore? = null
    private var config: ExtractionConfig? = null
    private var sessions: WebSessions? = null
    private var throttle: LoginThrottle? = null
    private var logger: java.util.logging.Logger? = null

    override fun onEnable(context: ApplicationPluginContext) {
        synchronized(lock) {
            check(registrations.isEmpty()) { "搜打撤 Web 插件已经启用" }
            val loaded = ExtractionConfig.load(context.dataDirectory, context.logger)
            val accountStore = AccountStore(context.dataDirectory, loaded)
            val sessionStore = WebSessions(Duration.ofMinutes(loaded.sessionMinutes.toLong()))
            val loginThrottle = LoginThrottle()
            store = accountStore
            config = loaded
            sessions = sessionStore
            throttle = loginThrottle
            logger = context.logger
            val registered = ArrayList<Registration>()
            try {
                registered += context.web.post("/register", WebAccess.Public) { call ->
                    register(call, accountStore, sessionStore, loaded)
                }
                registered += context.web.post("/login", WebAccess.Public) { call ->
                    login(call, accountStore, sessionStore, loginThrottle, loaded)
                }
                registered += context.web.post("/logout", WebAccess.Public) { call ->
                    logout(call, sessionStore)
                }
                registered += context.web.get("/state", WebAccess.Public) { call ->
                    state(call, accountStore, sessionStore, loaded)
                }
                registered += context.web.post("/spend", WebAccess.Public) { call ->
                    spend(call, accountStore, sessionStore, loaded)
                }
                registered += context.web.post("/binding-code", WebAccess.Public) { call ->
                    bindingCode(call, accountStore, sessionStore, loaded)
                }
                registered += context.web.assets("/", "panel/", WebAccess.Public)
                registrations = registered.toList()
            } catch (error: Throwable) {
                registered.asReversed().forEach {
                    try {
                        it.close()
                    } catch (cleanup: Exception) {
                        error.addSuppressed(cleanup)
                    }
                }
                throw error
            }
        }
    }

    override fun onDisable() {
        synchronized(lock) {
            registrations.asReversed().forEach {
                try {
                    it.close()
                } catch (error: Exception) {
                    logger?.log(Level.WARNING, "搜打撤 Web 路由关闭失败", error)
                }
            }
            registrations = emptyList()
            store = null
            config = null
            sessions = null
            throttle = null
            logger = null
        }
    }

    private fun register(
        call: WebCall,
        store: AccountStore,
        sessions: WebSessions,
        config: ExtractionConfig,
    ): WebResponse = guarded("REGISTER_FAILED") {
        val (username, password) = try {
            credentials(call)
        } catch (error: IllegalArgumentException) {
            return@guarded error("INVALID_ARGUMENT", error.message ?: "注册信息无效。", 400)
        }
        when (val result = store.register(username, password)) {
            is RegisterResult.Created -> authenticated(call, store, sessions, config, result.account, status = 201)
            RegisterResult.AlreadyExists -> error("ACCOUNT_EXISTS", "用户名已存在。", 409)
            RegisterResult.Full -> error("ACCOUNT_CAPACITY", "账号数量已达测试服上限。", 503)
            is RegisterResult.Invalid -> error("INVALID_ARGUMENT", result.message, 400)
        }
    }

    private fun login(
        call: WebCall,
        store: AccountStore,
        sessions: WebSessions,
        throttle: LoginThrottle,
        config: ExtractionConfig,
    ): WebResponse = guarded("LOGIN_FAILED") {
        val (username, password) = try {
            credentials(call)
        } catch (error: IllegalArgumentException) {
            return@guarded error("INVALID_ARGUMENT", error.message ?: "登录信息无效。", 400)
        }
        val key = username.trim().lowercase()
        if (!throttle.allowed(key)) {
            return@guarded error("RATE_LIMITED", "登录失败次数过多，请稍后再试。", 429)
        }
        when (val result = store.login(username, password)) {
            is LoginResult.Success -> {
                throttle.succeeded(key)
                authenticated(call, store, sessions, config, result.account)
            }
            LoginResult.Invalid -> {
                throttle.failed(key)
                error("INVALID_CREDENTIALS", "用户名或密码错误。", 401)
            }
        }
    }

    private fun authenticated(
        call: WebCall,
        store: AccountStore,
        sessions: WebSessions,
        config: ExtractionConfig,
        account: AccountView,
        status: Int = 200,
    ): WebResponse {
        val token = sessions.issue(account.username)
        val bindingCode = store.issueBindingCode(account.username)
            ?: return error("ACCOUNT_MISSING", "账号已不存在。", 401)
        return WebResponse.json(SearchWithdrawJson.obj(
            "ok" to WebJson.Boolean(true),
            "token" to WebJson.String(token),
            "bindingCode" to WebJson.String(bindingCode),
            "maxSpend" to SearchWithdrawJson.number(config.maxSpend.toLong()),
            "account" to SearchWithdrawJson.account(account),
        ), status = status)
    }

    private fun logout(call: WebCall, sessions: WebSessions): WebResponse {
        sessions.revoke(sessionToken(call))
        return WebResponse.json(SearchWithdrawJson.obj("ok" to WebJson.Boolean(true)))
    }

    private fun state(
        call: WebCall,
        store: AccountStore,
        sessions: WebSessions,
        config: ExtractionConfig,
    ): WebResponse = authorized(call, store, sessions) { account ->
        WebResponse.json(SearchWithdrawJson.obj(
            "ok" to WebJson.Boolean(true),
            "maxSpend" to SearchWithdrawJson.number(config.maxSpend.toLong()),
            "mineRewardCoins" to SearchWithdrawJson.number(config.mineRewardCoins),
            "account" to SearchWithdrawJson.account(account),
        ))
    }

    private fun spend(
        call: WebCall,
        store: AccountStore,
        sessions: WebSessions,
        config: ExtractionConfig,
    ): WebResponse = guarded("SPEND_FAILED") {
        val username = sessions.username(sessionToken(call))
            ?: return@guarded error("UNAUTHENTICATED", "请先登录。", 401)
        val body = call.request.body.json() as? WebJson.Object
            ?: return@guarded error("INVALID_BODY", "请求正文必须是 JSON 对象。", 400)
        val coins = SearchWithdrawJson.int(body.fields["coins"])
            ?: return@guarded error("INVALID_SPEND", "coins 必须是整数。", 400)
        if (coins !in 0..config.maxSpend) {
            return@guarded error("INVALID_SPEND", "投入金币必须在 0..${config.maxSpend}。", 400)
        }
        val updated = store.setSpend(username, coins)
            ?: return@guarded error("ACCOUNT_MISSING", "账号已不存在。", 401)
        WebResponse.json(SearchWithdrawJson.obj(
            "ok" to WebJson.Boolean(true),
            "account" to SearchWithdrawJson.account(updated),
        ))
    }

    private fun bindingCode(
        call: WebCall,
        store: AccountStore,
        sessions: WebSessions,
        config: ExtractionConfig,
    ): WebResponse = authorized(call, store, sessions) { account ->
        val code = store.issueBindingCode(account.username)
            ?: return@authorized error("ACCOUNT_MISSING", "账号已不存在。", 401)
        WebResponse.json(SearchWithdrawJson.obj(
            "ok" to WebJson.Boolean(true),
            "bindingCode" to WebJson.String(code),
            "expiresInSeconds" to SearchWithdrawJson.number(config.bindingCodeMinutes.toLong() * 60),
        ))
    }

    private fun authorized(
        call: WebCall,
        store: AccountStore,
        sessions: WebSessions,
        block: (AccountView) -> WebResponse,
    ): WebResponse = guarded("STATE_FAILED") {
        val username = sessions.username(sessionToken(call))
            ?: return@guarded error("UNAUTHENTICATED", "请先登录。", 401)
        val account = store.account(username)
            ?: return@guarded error("ACCOUNT_MISSING", "账号已不存在。", 401)
        block(account)
    }

    private fun credentials(call: WebCall): Pair<String, String> {
        val root = call.request.body.json() as? WebJson.Object
            ?: throw IllegalArgumentException("请求正文必须是 JSON 对象")
        val username = (root.fields["username"] as? WebJson.String)?.value
            ?: throw IllegalArgumentException("username 必须是字符串")
        val password = (root.fields["password"] as? WebJson.String)?.value
            ?: throw IllegalArgumentException("password 必须是字符串")
        if (username.length !in 3..24 || password.length !in 8..128) {
            throw IllegalArgumentException("用户名需 3..24 字符，密码需 8..128 字符")
        }
        return username to password
    }

    private fun sessionToken(call: WebCall): String? =
        call.request.headers.entries.firstOrNull { it.key.equals(SESSION_HEADER, ignoreCase = true) }
            ?.value?.firstOrNull()

    private fun <T> guarded(label: String, block: () -> T): T = try {
        block()
    } catch (error: WebInputException) {
        throw error
    } catch (error: IllegalArgumentException) {
        logger?.info("搜打撤 Web 请求无效：$label：${error.message}")
        throw error
    } catch (error: Exception) {
        logger?.log(Level.WARNING, "搜打撤 Web 请求失败：$label", error)
        throw error
    }

    private fun error(code: String, message: String, status: Int): WebResponse =
        WebResponse.json(SearchWithdrawJson.error(code, message), status)

    private companion object {
        const val SESSION_HEADER = "X-Search-Withdraw-Session"
    }
}

internal object SearchWithdrawJson {
    fun account(account: AccountView): WebJson.Object = obj(
        "username" to WebJson.String(account.username),
        "coins" to number(account.coins),
        "matchSpend" to number(account.matchSpend.toLong()),
        "bound" to (account.boundPlayer?.let {
            obj(
                "name" to WebJson.String(it.name),
                "slot" to number(it.slot.toLong() + 1),
            )
        } ?: WebJson.Null),
    )

    fun error(code: String, message: String): WebJson.Object = obj(
        "ok" to WebJson.Boolean(false),
        "error" to WebJson.String(code),
        "message" to WebJson.String(message),
    )

    fun obj(vararg fields: Pair<String, WebJson>): WebJson.Object =
        WebJson.Object(linkedMapOf(*fields))

    fun number(value: Long): WebJson.Number = WebJson.Number(BigDecimal.valueOf(value))

    fun int(value: WebJson?): Int? = when (value) {
        is WebJson.Number -> try {
            value.value.intValueExact()
        } catch (_: ArithmeticException) {
            null
        }
        else -> null
    }
}
