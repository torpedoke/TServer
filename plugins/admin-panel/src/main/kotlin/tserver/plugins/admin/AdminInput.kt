package tserver.plugins.admin

import tserver.api.application.HostContext
import tserver.api.application.OperationFailure
import tserver.api.application.RoomContext
import tserver.api.web.WebInputException
import tserver.api.web.WebInputFailure
import tserver.api.web.WebJson
import tserver.api.web.WebRequest
import java.math.BigDecimal

/** 面板 API 的入参解析：全部失败都以 INVALID_ARGUMENT 交给宿主统一映射 400。 */
internal object AdminInput {
    fun spec(root: WebJson.Object): String? = when (val value = root.fields["specId"]) {
        null, WebJson.Null -> null
        is WebJson.String -> value.value
        else -> fail("specId 必须是字符串")
    }

    fun target(root: WebJson.Object): tserver.room.RoomRef? {
        val o = when (val value = root.fields["target"]) {
            null, WebJson.Null -> return null
            is WebJson.Object -> value
            else -> fail("target 必须是 JSON 对象")
        }
        return try { tserver.room.RoomRef(tserver.room.ServerRef(tserver.room.ClusterId(o.nonBlankString("cluster")),
            tserver.room.ServerId(o.nonBlankString("server"))), tserver.room.RoomInstanceId(o.nonBlankString("instance"))) }
        catch (_: IllegalArgumentException) { fail("房间实例无效") }
    }

    fun drain(root: WebJson.Object): Boolean = when (val value = root.fields["drain"]) {
        null, WebJson.Null -> false
        is WebJson.Boolean -> value.value
        else -> fail("drain 必须是布尔值")
    }

    const val IDEMPOTENCY_HEADER = "idempotency-key"
    const val MAX_KEY_LENGTH = 128
    const val MAX_DELAY_SECONDS = 3600

    fun idempotencyKey(request: WebRequest): String {
        val matches = request.headers.entries.filter { it.key.equals(IDEMPOTENCY_HEADER, ignoreCase = true) }
        if (matches.size != 1) fail("需要且只能提供一个 Idempotency-Key 请求头")
        val values = matches.single().value
        if (values.size != 1) fail("Idempotency-Key 必须是单值")
        val key = values.single()
        if (key.isBlank() || key.length !in 1..MAX_KEY_LENGTH) {
            fail("Idempotency-Key 长度必须为 1..$MAX_KEY_LENGTH")
        }
        return key
    }

    fun bodyObject(body: WebJson): WebJson.Object =
        body as? WebJson.Object ?: fail("请求体必须是 JSON 对象")

    fun expectedHost(root: WebJson.Object): HostContext {
        val host = root.objectField("expectedHost")
        return HostContext(
            applicationId = host.nonBlankString("applicationId"),
            revision = host.nonNegativeLong("revision"),
        )
    }

    fun expectedRoom(root: WebJson.Object): RoomContext {
        val room = root.objectField("expectedRoom")
        return RoomContext(
            sessionId = room.nonBlankString("sessionId"),
            generation = room.nonNegativeLong("generation"),
        )
    }

    /** 缺省 0；只接受 0..3600 的整数。 */
    fun delaySeconds(root: WebJson.Object): Int {
        val value = root.fields["delaySeconds"] ?: return 0
        val number = value as? WebJson.Number ?: fail("delaySeconds 必须是整数")
        val seconds = number.longExact("delaySeconds")
        if (seconds !in 0..MAX_DELAY_SECONDS.toLong()) {
            fail("delaySeconds 必须在 0..$MAX_DELAY_SECONDS 之间")
        }
        return seconds.toInt()
    }

    fun pathLong(call: WebRequest, name: String): Long {
        val raw = call.pathParameters[name] ?: fail("缺少路径参数 $name")
        if (raw.isEmpty() || raw.any { it !in '0'..'9' }) fail("$name 必须是非负整数")
        return raw.toLongOrNull() ?: fail("$name 超出整数范围")
    }

    fun pathString(call: WebRequest, name: String): String {
        val raw = call.pathParameters[name] ?: fail("缺少路径参数 $name")
        if (raw.isBlank()) fail("$name 不能为空")
        return raw
    }

    private fun WebJson.Object.objectField(name: String): WebJson.Object {
        val value = fields[name] ?: fail("缺少 $name")
        return value as? WebJson.Object ?: fail("$name 必须是 JSON 对象")
    }

    private fun WebJson.Object.nonBlankString(name: String): String {
        val value = fields[name] ?: fail("缺少 $name")
        val text = (value as? WebJson.String)?.value ?: fail("$name 必须是字符串")
        if (text.isBlank()) fail("$name 不能为空")
        return text
    }

    private fun WebJson.Object.nonNegativeLong(name: String): Long {
        val value = fields[name] ?: fail("缺少 $name")
        val number = value as? WebJson.Number ?: fail("$name 必须是整数")
        val result = number.longExact(name)
        if (result < 0) fail("$name 不能为负数")
        return result
    }

    private fun WebJson.Number.longExact(name: String): Long {
        val exact: BigDecimal = value
        return try {
            exact.longValueExact()
        } catch (_: ArithmeticException) {
            fail("$name 必须是整数")
        }
    }

    fun failureStatus(failure: OperationFailure): Int = when (failure) {
        OperationFailure.NOT_AUTHORIZED -> 403
        OperationFailure.STALE_CONTEXT -> 409
        OperationFailure.INVALID_ARGUMENT -> 400
        OperationFailure.UNAVAILABLE -> 503
        OperationFailure.QUEUE_FULL -> 429
        OperationFailure.OWNER_CLOSED -> 503
        OperationFailure.KEY_CONFLICT -> 409
        OperationFailure.TIMED_OUT -> 504
        OperationFailure.EXECUTION_FAILED -> 500
        OperationFailure.OUTCOME_UNKNOWN -> 503
    }

    fun failureMessage(failure: OperationFailure): String = when (failure) {
        OperationFailure.NOT_AUTHORIZED -> "没有执行该操作的权限"
        OperationFailure.STALE_CONTEXT -> "宿主或房间上下文已变化，请刷新状态后重试"
        OperationFailure.INVALID_ARGUMENT -> "操作参数无效"
        OperationFailure.UNAVAILABLE -> "服务当前不可用"
        OperationFailure.QUEUE_FULL -> "操作队列已满，请稍后重试"
        OperationFailure.OWNER_CLOSED -> "插件或操作所有者已关闭"
        OperationFailure.KEY_CONFLICT -> "相同 Idempotency-Key 已用于不同参数"
        OperationFailure.TIMED_OUT -> "操作在期限内未能进入队列"
        OperationFailure.EXECUTION_FAILED -> "操作执行失败"
        OperationFailure.OUTCOME_UNKNOWN -> "操作结果未知，请勿自动重试"
    }

    /** WebInputException 的消息固定为枚举名；具体原因挂到 cause 便于宿主日志定位。 */
    fun fail(message: String): Nothing =
        throw WebInputException(WebInputFailure.INVALID_ARGUMENT).initCause(IllegalArgumentException(message))
}
