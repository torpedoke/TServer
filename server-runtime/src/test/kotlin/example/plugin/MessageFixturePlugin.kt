package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.PluginMessageSubmission
import tserver.api.RoomMessage

/**
 * 打包进独立测试 jar 的消息/事件插件。跨加载器只能用系统属性把观察结果交回测试。
 * 只依赖 server-api、Kotlin 与平台类，不使用宿主实现或官方对象。
 */
class MessageFixturePlugin : Plugin {
    override fun onEnable(context: PluginContext) {
        System.setProperty(EVENT_COUNT, "0")
        context.events.subscribe { event ->
            val count = System.getProperty(EVENT_COUNT)?.toIntOrNull() ?: 0
            System.setProperty(EVENT_COUNT, (count + 1).toString())
            System.setProperty(LAST_EVENT, event.javaClass.simpleName)
        }
        val submission = context.messages.toRoom(RoomMessage("fixture", null))
        System.setProperty(MESSAGE_RESULT, when (submission) {
            is PluginMessageSubmission.Rejected -> "REJECTED/${submission.reason.name}"
            is PluginMessageSubmission.Accepted -> {
                submission.completion.whenComplete { report, error ->
                    System.setProperty(MESSAGE_REPORT,
                        if (error != null) "ERROR" else "${report?.status}/${report?.failure}")
                }
                "ACCEPTED/${submission.id}"
            }
        })
        if (System.getProperty(FAIL) == "assertion") throw AssertionError("测试插件断言失败")
        check(System.getProperty(FAIL) != "true") { "测试消息插件启用失败" }
    }

    companion object {
        const val EVENT_COUNT = "tserver.test.pluginEvents"
        const val LAST_EVENT = "tserver.test.lastEvent"
        const val MESSAGE_RESULT = "tserver.test.messageResult"
        const val MESSAGE_REPORT = "tserver.test.messageReport"
        const val FAIL = "tserver.test.failMessagePlugin"
    }
}
