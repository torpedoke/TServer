package tserver.headless.official115

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * 官方 PC 1.15 在 {@code NetworkEngine.d(float)} 内拼接并广播的返厅通知。
 *
 * 这里只保存可验证的英文原文和判定规则，不包含任何中文业务文案；
 * 中文提示由普通消息插件根据自身的启用状态决定。
 */
internal object Official115ReturnAnnouncementPolicy {
    private const val PREFIX = "Game ended by host. Returning to battleroom in "
    private const val SUFFIX = " seconds..."

    /** 与官方 {@code d(float)} 中 {@code f2i} 之后的文本完全一致。 */
    fun officialText(delaySeconds: Int): String = "$PREFIX$delaySeconds$SUFFIX"

    /**
     * 只有同时满足以下条件才抑制：适配器受控、仍在本适配器调用 d(float) 的同步范围内、
     * 目标引擎是同一个、文本与这次延迟对应的官方原文逐字相同。
     */
    fun shouldSuppress(
        managed: Boolean,
        inOfficialCall: Boolean,
        sameEngine: Boolean,
        expected: String?,
        text: String?,
    ): Boolean = managed && inOfficialCall && sameEngine && expected != null && text == expected
}

/**
 * {@code d(float)} 同步范围与官方 {@code j(String)} 字节码接点之间的桥。
 *
 * 接点只替换 d(float) 内部唯一那次 {@code j(String)} 调用；直接调用 j(String) 的
 * 系统消息、玩家聊天以及其它文本都不经过这里，仍按官方原样广播。
 */
internal object Official115ReturnAnnouncements {
    private data class Scope(
        val engine: Any,
        val managed: Boolean,
        val expected: String,
        val previous: Scope?,
    )

    private val scope = ThreadLocal<Scope?>()

    fun begin(engine: Any, managed: Boolean, expected: String): AutoCloseable {
        val previous = scope.get()
        val current = Scope(engine, managed, expected, previous)
        scope.set(current)
        return AutoCloseable {
            if (scope.get() === current) {
                if (previous == null) scope.remove() else scope.set(previous)
            }
        }
    }

    /** 由改造后的 {@code NetworkEngine.d(float)} 调用；其余调用点没有这个入口。 */
    @JvmStatic
    fun dispatch(engine: Any, text: String) {
        val current = scope.get()
        if (
            Official115ReturnAnnouncementPolicy.shouldSuppress(
                managed = current?.managed == true,
                inOfficialCall = current != null,
                sameEngine = current?.engine === engine,
                expected = current?.expected,
                text = text,
            )
        ) {
            return
        }
        send(engine, text)
    }

    // 不能由宿主静态 Map 强引用官方 Class，否则关房后仍会保留整个隔离类加载器。
    private val sendMethods = object : ClassValue<Method>() {
        override fun computeValue(type: Class<*>): Method = type.getMethod("j", String::class.java)
    }

    /** 透传时仍调用官方 j(String)，保留服务端检查、日志和广播包构建。 */
    private fun send(engine: Any, text: String) {
        val method = sendMethods.get(engine.javaClass)
        try {
            method.invoke(engine, text)
        } catch (error: InvocationTargetException) {
            throw error.cause ?: error
        }
    }
}
