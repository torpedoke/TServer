package tserver.headless.official115

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 官方 1.15 的定向踢人窄绑定，只在游戏线程调用。
 *
 * `ad.a(c, String)` 只发送 150 KICK；`c.a(String)` 发送 111 并请求连接断开。
 * 后者不是 `c.a(boolean, boolean, String)` 的 sendPacket 重载。
 */
internal class Official115PlayerModeration(
    private val networkType: Class<*>,
    private val connectionType: Class<*>,
) {
    private val sendKick150: Method = networkType.getMethod("a", connectionType, String::class.java)
    private val requestDisconnect111: Method = connectionType.getMethod("a", String::class.java)

    init {
        requirePublicVoid(sendKick150, connectionType, String::class.java)
        requirePublicVoid(requestDisconnect111, String::class.java)
    }

    fun kick(network: Any, connection: Any, reason: String) {
        require(networkType.isInstance(network)) { "官方网络对象类型不匹配：${network.javaClass.name}" }
        require(connectionType.isInstance(connection)) { "官方连接对象类型不匹配：${connection.javaClass.name}" }
        sendKick150.invoke(network, connection, reason)
        requestDisconnect111.invoke(connection, reason)
    }

    private fun requirePublicVoid(method: Method, vararg parameters: Class<*>) {
        require(Modifier.isPublic(method.modifiers)) { "官方踢人方法不可见：$method" }
        require(method.returnType == Void.TYPE) { "官方踢人方法返回类型不匹配：$method" }
        require(method.parameterTypes.contentEquals(parameters)) { "官方踢人方法参数不匹配：$method" }
    }
}
